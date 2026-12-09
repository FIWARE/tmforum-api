package org.fiware.tmforum.accesspolicy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Named.named;

class AccessAuditPublisherTest {

	private static final int RECORDS = 50;
	private static final int DEFAULT_CAPACITY = 1000;
	private static final Duration PUBLISH_BOUND = Duration.ofSeconds(2);
	private static final long SINK_WAIT_SECONDS = 5;

	private final List<AccessAuditRecord> written = new CopyOnWriteArrayList<>();
	private AccessAuditPublisher publisher;

	@AfterEach
	void closePublisher() {
		if (publisher != null) {
			publisher.close();
		}
	}

	private static AccessPolicyProperties properties(boolean enabled, int capacity) {
		AccessPolicyProperties properties = new AccessPolicyProperties();
		properties.getAudit().setEnabled(enabled);
		properties.getAudit().setQueueCapacity(capacity);
		return properties;
	}

	private static AccessAuditRecord record(int index) {
		return AccessAuditRecord.decision(AccessDecision.defaultDecision(true), PolicyScope.CATALOG,
				"ProductOffering", URI.create("urn:ngsi-ld:product-offering:" + index), Subject.ANONYMOUS, null);
	}

	private static List<AccessAuditRecord> records(int count) {
		return IntStream.range(0, count).mapToObj(AccessAuditPublisherTest::record).toList();
	}

	@DisplayName("While the audit is disabled, nothing reaches the sink and no worker is started.")
	@Test
	void disabledPublishesNothing() {
		publisher = new AccessAuditPublisher(properties(false, DEFAULT_CAPACITY), written::add, null);
		records(RECORDS).forEach(publisher::publish);
		publisher.close();
		assertTrue(written.isEmpty(), "A disabled audit must not write.");
		assertFalse(publisher.workerStarted(), "A disabled audit must not start a thread.");
		assertFalse(publisher.isEnabled(), "The audit is disabled.");
	}

	@DisplayName("The audit is switched per call, so toggling the properties takes effect at once.")
	@Test
	void enabledIsReadPerCall() {
		AccessPolicyProperties properties = properties(false, DEFAULT_CAPACITY);
		publisher = new AccessAuditPublisher(properties, written::add, null);
		publisher.publish(record(0));
		properties.getAudit().setEnabled(true);
		AccessAuditRecord enabled = record(1);
		publisher.publish(enabled);
		publisher.close();
		assertEquals(List.of(enabled), written, "Only the record published while enabled is written.");
	}

	@DisplayName("Records reach the sink in the order they were published.")
	@Test
	void recordsArriveInOrder() {
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), written::add, null);
		List<AccessAuditRecord> published = records(RECORDS);
		published.forEach(publisher::publish);
		publisher.close();
		assertEquals(published, written, "Every record should be written, in order.");
	}

	@DisplayName("A blocked sink never blocks publishing: a full queue drops and counts.")
	@ParameterizedTest(name = "{0} publishes")
	@ValueSource(ints = {1, 2, 10, 1000})
	void blockedSinkDrops(int publishes) throws InterruptedException {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		MeterRegistry registry = new SimpleMeterRegistry();
		publisher = new AccessAuditPublisher(properties(true, 1), record -> {
			entered.countDown();
			awaitQuietly(release);
			written.add(record);
		}, registry);
		publisher.publish(record(-1));
		assertTrue(entered.await(SINK_WAIT_SECONDS, TimeUnit.SECONDS), "The worker should take the first record.");

		assertTimeoutPreemptively(PUBLISH_BOUND, () -> records(publishes).forEach(publisher::publish),
				"Publishing must never wait for the sink.");
		assertEquals(publishes - 1, publisher.droppedCount(), "All but the one queued record must be dropped.");
		assertEquals(publisher.droppedCount(), counted(registry, AccessAuditPublisher.OUTCOME_DROPPED),
				"Every drop must be counted in the metric.");
		release.countDown();
	}

	@DisplayName("A throwing sink loses only its own records, and the failures are counted.")
	@Test
	void throwingSinkIsIsolated() {
		MeterRegistry registry = new SimpleMeterRegistry();
		AtomicInteger calls = new AtomicInteger();
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), record -> {
			written.add(record);
			if (calls.getAndIncrement() % 2 == 0) {
				throw new IllegalStateException("sink down");
			}
		}, registry);
		records(RECORDS).forEach(publisher::publish);
		publisher.close();
		assertEquals(RECORDS, written.size(), "Every record must still be handed to the sink.");
		assertEquals(RECORDS / 2, publisher.failedCount(), "Every failure must be counted.");
		assertEquals(publisher.failedCount(), counted(registry, AccessAuditPublisher.OUTCOME_FAILED),
				"Every failure must be counted in the metric.");
	}

	private static Stream<Named<Supplier<Error>>> sinkErrors() {
		return Stream.of(
				named("AssertionError", () -> new AssertionError("sink broken")),
				named("StackOverflowError", StackOverflowError::new),
				named("NoClassDefFoundError", () -> new NoClassDefFoundError("missing sink dependency")));
	}

	@DisplayName("A sink throwing an Error ends its worker, a new one delivers the later records.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("sinkErrors")
	void sinkErrorReplacesWorker(Supplier<Error> error) throws InterruptedException {
		MeterRegistry registry = new SimpleMeterRegistry();
		AtomicInteger calls = new AtomicInteger();
		CountDownLatch delivered = new CountDownLatch(RECORDS - 1);
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), record -> {
			if (calls.getAndIncrement() == 0) {
				throw error.get();
			}
			written.add(record);
			delivered.countDown();
		}, registry);
		List<AccessAuditRecord> published = records(RECORDS);
		published.forEach(publisher::publish);
		assertTrue(delivered.await(SINK_WAIT_SECONDS, TimeUnit.SECONDS),
				"The records after the Error must still be delivered.");
		publisher.close();
		assertEquals(published.subList(1, RECORDS), written, "Only the record that threw is lost, the rest in order.");
		assertEquals(1, publisher.failedCount(), "The Error must be counted as a failure.");
		assertEquals(0, publisher.droppedCount(), "Nothing may be dropped because of the Error.");
		assertEquals(1, counted(registry, AccessAuditPublisher.OUTCOME_FAILED), "The Error must reach the metric.");
	}

	@DisplayName("Without a meter registry, drops and failures are still counted internally.")
	@Test
	void worksWithoutRegistry() {
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), record -> {
			throw new IllegalStateException("sink down");
		}, null);
		records(RECORDS).forEach(publisher::publish);
		publisher.close();
		assertEquals(RECORDS, publisher.failedCount(), "Failures are counted without a registry.");
	}

	@DisplayName("Closing drains the queue, and nothing is accepted afterwards.")
	@Test
	void closeDrains() {
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), record -> {
			sleepQuietly();
			written.add(record);
		}, null);
		records(RECORDS).forEach(publisher::publish);
		publisher.close();
		assertEquals(RECORDS, written.size(), "Closing must write what was queued.");
		publisher.publish(record(RECORDS));
		assertEquals(RECORDS, written.size(), "A closed publisher must not accept records.");
	}

	@DisplayName("A record published after closing is counted as dropped, whether or not a worker ever ran.")
	@ParameterizedTest(name = "worker started: {0}")
	@ValueSource(booleans = {true, false})
	void publishAfterCloseCountsDrop(boolean workerStarted) {
		MeterRegistry registry = new SimpleMeterRegistry();
		publisher = new AccessAuditPublisher(properties(true, DEFAULT_CAPACITY), written::add, registry);
		if (workerStarted) {
			publisher.publish(record(-1));
		}
		publisher.close();
		records(RECORDS).forEach(publisher::publish);
		assertEquals(RECORDS, publisher.droppedCount(), "Every record refused at shutdown must be counted.");
		assertEquals(publisher.droppedCount(), counted(registry, AccessAuditPublisher.OUTCOME_DROPPED),
				"Every shutdown drop must be counted in the metric.");
		assertEquals(workerStarted ? 1 : 0, written.size(), "Only the record published before closing is written.");
	}

	private static double counted(MeterRegistry registry, String outcome) {
		return registry.get(AccessAuditPublisher.AUDIT_RECORDS_METRIC)
				.tag(AccessAuditPublisher.OUTCOME_TAG, outcome).counter().count();
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await(SINK_WAIT_SECONDS, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void sleepQuietly() {
		try {
			Thread.sleep(1);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
