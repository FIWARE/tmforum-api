package org.fiware.tmforum.productcatalog;

import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord;
import org.fiware.tmforum.accesspolicy.AccessAuditSink;
import org.fiware.tmforum.accesspolicy.LoggingAccessAuditSink;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Collects the access audit records of an IT and can turn slow or failing. Only active under {@link #ENABLED_PROPERTY},
 * outside the {@code access-policy.*} prefix, so every other IT keeps the logging sink.
 */
@Singleton
@Replaces(LoggingAccessAuditSink.class)
@Requires(property = RecordingAccessAuditSink.ENABLED_PROPERTY, value = "true")
public class RecordingAccessAuditSink implements AccessAuditSink {

	static final String ENABLED_PROPERTY = "test.access-audit.recording-sink";
	/** How long {@link Behaviour#SLOW} holds each record, unless {@link #behave} releases it earlier. */
	static final Duration SLOW_DELAY = Duration.ofSeconds(5);
	static final String FAILURE_MESSAGE = "recording sink told to fail";

	private static final Duration POLL_INTERVAL = Duration.ofMillis(20);

	/** What {@link #write} does with a record. */
	enum Behaviour {
		RECORD, SLOW, FAIL
	}

	private final List<AccessAuditRecord> records = new CopyOnWriteArrayList<>();
	private volatile Behaviour behaviour = Behaviour.RECORD;
	private volatile CountDownLatch slowRelease = new CountDownLatch(1);

	@Override
	public void write(AccessAuditRecord record) {
		// the latch before the behaviour, the reverse of behave(), so a switch away from SLOW always releases this record
		CountDownLatch release = slowRelease;
		switch (behaviour) {
			case RECORD -> records.add(record);
			case SLOW -> {
				awaitRelease(release);
				records.add(record);
			}
			case FAIL -> throw new IllegalStateException(FAILURE_MESSAGE);
		}
	}

	/** Switches the behaviour and releases a record {@link Behaviour#SLOW} still holds, so no backlog outlives a test. */
	void behave(Behaviour next) {
		behaviour = next;
		CountDownLatch released = slowRelease;
		slowRelease = new CountDownLatch(1);
		released.countDown();
	}

	void clear() {
		records.clear();
	}

	/** The records written so far that match {@code filter}. */
	List<AccessAuditRecord> records(Predicate<AccessAuditRecord> filter) {
		return records.stream().filter(filter).toList();
	}

	/**
	 * Polls until at least {@code count} records match {@code filter}, since the publisher writes asynchronously, and
	 * returns all matching ones; fails after {@code timeout}.
	 */
	List<AccessAuditRecord> await(Predicate<AccessAuditRecord> filter, int count, Duration timeout) {
		Instant deadline = Instant.now().plus(timeout);
		List<AccessAuditRecord> matching = records(filter);
		while (matching.size() < count) {
			if (Instant.now().isAfter(deadline)) {
				throw new AssertionError(String.format("Expected %d audit records within %s, got %d: %s", count,
						timeout, matching.size(), matching));
			}
			sleep(POLL_INTERVAL);
			matching = records(filter);
		}
		return matching;
	}

	private static void awaitRelease(CountDownLatch release) {
		try {
			release.await(SLOW_DELAY.toMillis(), TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void sleep(Duration duration) {
		try {
			Thread.sleep(duration);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
