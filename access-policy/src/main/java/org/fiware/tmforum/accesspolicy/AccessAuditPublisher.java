package org.fiware.tmforum.accesspolicy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * Hands audit records to the {@link AccessAuditSink} on one daemon worker, so a decision never waits on the audit.
 * {@link #publish} never blocks: a full queue, or a shutdown, drops the record. Drops and sink failures are counted in
 * {@value #AUDIT_RECORDS_METRIC} and warned about at most once per {@link #DROP_WARN_INTERVAL}. A sink that throws
 * an {@link Error} ends its worker, which is replaced at once.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class AccessAuditPublisher {

	/** Counts audit records that never reached the sink, so an operator can alert when the audit must be complete. */
	public static final String AUDIT_RECORDS_METRIC = "tmforum.access-policy.audit.records";
	public static final String OUTCOME_TAG = "outcome";
	public static final String OUTCOME_DROPPED = "dropped";
	public static final String OUTCOME_FAILED = "failed";
	static final String WORKER_NAME = "access-audit";
	static final Duration DROP_WARN_INTERVAL = Duration.ofSeconds(60);
	static final Duration SHUTDOWN_DRAIN_TIMEOUT = Duration.ofSeconds(5);
	// bounds how long the idle worker takes to notice a shutdown
	private static final Duration WORKER_POLL_INTERVAL = Duration.ofMillis(100);
	private static final String DROPPED_LOG = "{} access audit records were dropped since the last warning, because "
			+ "the queue of access-policy.audit.queue-capacity was full or the publisher was shutting down; the audit "
			+ "log misses them";
	private static final String FAILED_LOG = "{} access audit records failed in the sink since the last warning, the "
			+ "audit log misses them; last failure: {}";
	private static final String WORKER_ERROR_LOG = "{} access audit records ended the audit worker with an Error "
			+ "since the last warning, a new worker takes over; last error:";
	private static final String UNDRAINED_LOG = "{} access audit records were still queued at shutdown (drain timeout "
			+ "{}), the audit log misses them";

	private final AccessPolicyProperties properties;
	private final AccessAuditSink sink;
	private final BlockingQueue<AccessAuditRecord> queue;
	private final AtomicLong dropped = new AtomicLong();
	private final AtomicLong failed = new AtomicLong();
	private final RateLimitedWarning dropWarning = new RateLimitedWarning();
	private final RateLimitedWarning failWarning = new RateLimitedWarning();
	private final RateLimitedWarning errorWarning = new RateLimitedWarning();
	@Nullable
	private final Counter droppedCounter;
	@Nullable
	private final Counter failedCounter;
	private volatile Thread worker;
	private volatile boolean stopping;
	// set once close() no longer waits for the worker; a record queued after this is discarded by its publisher
	private volatile boolean closed;

	/** Takes the guard first, so an invalid queue capacity fails on its message. */
	@Inject
	public AccessAuditPublisher(AccessPolicyConfigurationGuard guard, AccessPolicyProperties properties,
			AccessAuditSink sink, @Nullable MeterRegistry meterRegistry) {
		this(properties, sink, meterRegistry);
	}

	AccessAuditPublisher(AccessPolicyProperties properties, AccessAuditSink sink,
			@Nullable MeterRegistry meterRegistry) {
		this.properties = properties;
		this.sink = sink;
		this.queue = new ArrayBlockingQueue<>(properties.getAudit().getQueueCapacity());
		this.droppedCounter = counter(meterRegistry, OUTCOME_DROPPED);
		this.failedCounter = counter(meterRegistry, OUTCOME_FAILED);
	}

	/** Whether records are published; read per call, so check it before building a record. */
	public boolean isEnabled() {
		return properties.getAudit().isEnabled();
	}

	/** Queues {@code record} for the sink and returns at once; does nothing while the audit is disabled. */
	public void publish(AccessAuditRecord record) {
		if (!isEnabled()) {
			return;
		}
		if (stopping) {
			drop(1);
			return;
		}
		startWorker();
		if (!queue.offer(record)) {
			drop(1);
		} else if (closed) {
			// raced with close(): no worker will take the record any more
			drop(discardQueued());
		}
	}

	/** Stops the worker once the queue is drained, or after {@link #SHUTDOWN_DRAIN_TIMEOUT}. */
	@PreDestroy
	public void close() {
		stopping = true;
		Thread running;
		synchronized (this) {
			running = worker;
		}
		if (running != null) {
			try {
				running.join(SHUTDOWN_DRAIN_TIMEOUT.toMillis());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (running.isAlive()) {
				running.interrupt();
			}
		}
		closed = true;
		int undrained = discardQueued();
		if (undrained > 0) {
			log.warn(UNDRAINED_LOG, undrained, SHUTDOWN_DRAIN_TIMEOUT);
			drop(undrained);
		}
	}

	long droppedCount() {
		return dropped.get();
	}

	long failedCount() {
		return failed.get();
	}

	boolean workerStarted() {
		return worker != null;
	}

	// also replaces a worker that died, so a killed worker cannot silence the audit until restart
	private void startWorker() {
		Thread current = worker;
		if (current != null && current.isAlive()) {
			return;
		}
		synchronized (this) {
			if ((worker == null || !worker.isAlive()) && !stopping) {
				newWorker();
			}
		}
	}

	private synchronized void replaceWorker() {
		if (worker == Thread.currentThread() && !stopping) {
			newWorker();
		}
	}

	private void newWorker() {
		Thread started = new Thread(this::work, WORKER_NAME);
		started.setDaemon(true);
		started.start();
		worker = started;
	}

	private void work() {
		while (true) {
			AccessAuditRecord record;
			try {
				record = stopping ? queue.poll()
						: queue.poll(WORKER_POLL_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				return;
			}
			if (record != null) {
				if (!deliver(record)) {
					// a fresh thread, because an Error may leave this one's state unusable
					replaceWorker();
					return;
				}
			} else if (stopping) {
				return;
			}
		}
	}

	private int discardQueued() {
		return queue.drainTo(new ArrayList<>());
	}

	private void drop(int count) {
		if (count == 0) {
			return;
		}
		dropped.addAndGet(count);
		if (droppedCounter != null) {
			droppedCounter.increment(count);
		}
		dropWarning.record(count, total -> log.warn(DROPPED_LOG, total));
	}

	// false when the sink threw an Error, so this worker must end
	private boolean deliver(AccessAuditRecord record) {
		try {
			sink.write(record);
			return true;
		} catch (RuntimeException e) {
			fail();
			failWarning.record(1, count -> log.warn(FAILED_LOG, count, e.toString()));
			return true;
		} catch (Error e) {
			fail();
			errorWarning.record(1, count -> log.error(WORKER_ERROR_LOG, count, e));
			return false;
		}
	}

	private void fail() {
		failed.incrementAndGet();
		increment(failedCounter);
	}

	private static Counter counter(@Nullable MeterRegistry meterRegistry, String outcome) {
		return meterRegistry == null ? null
				: Counter.builder(AUDIT_RECORDS_METRIC).tag(OUTCOME_TAG, outcome).register(meterRegistry);
	}

	private static void increment(@Nullable Counter counter) {
		if (counter != null) {
			counter.increment();
		}
	}

	/** Counts events and hands the count since the last warning to at most one warning per interval. */
	private static final class RateLimitedWarning {

		private final AtomicLong sinceLastWarning = new AtomicLong();
		// so the first event warns at once
		private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - DROP_WARN_INTERVAL.toNanos());

		void record(long events, LongConsumer warn) {
			sinceLastWarning.addAndGet(events);
			long last = lastWarning.get();
			long now = System.nanoTime();
			if (now - last >= DROP_WARN_INTERVAL.toNanos() && lastWarning.compareAndSet(last, now)) {
				warn.accept(sinceLastWarning.getAndSet(0));
			}
		}
	}
}
