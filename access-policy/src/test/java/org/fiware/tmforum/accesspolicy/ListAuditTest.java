package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord.ListSummary;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests the counting, the policy cap, the per-entity detail and the once-only summary of {@link ListAudit}. */
class ListAuditTest {

	private static final String TYPE = "product-offering";
	private static final String TYPES = "ProductOffering";
	private static final String PATH = "/productOffering";
	private static final String REQUEST_ID = "list-request";
	private static final URI ID = URI.create("urn:ngsi-ld:" + TYPE + ":1");
	private static final String UID = "urn:policy:1";
	private static final Subject CONSUMER = Subject.of("did:web:consumer", Map.of(), Instant.EPOCH,
			TestTokens.UNVALIDATED_TOKEN);
	private static final AccessDecision PERMIT = AccessDecision.policy(true, "ok", UID);
	private static final AccessDecision DENY = AccessDecision.policy(false, "no", UID);
	private static final int THREADS = 8;
	private static final int RECORDS_PER_THREAD = 1000;
	private static final long AWAIT_SECONDS = 10;

	private AccessPolicyProperties properties;
	private RecordingAuditPublisher publisher;
	private ListAudit listAudit;

	@BeforeEach
	void setUp() {
		properties = new AccessPolicyProperties();
		properties.getAudit().setEnabled(true);
		publisher = new RecordingAuditPublisher(properties);
		HttpRequest<?> request = HttpRequest.GET(PATH).header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID);
		listAudit = new ListAudit(publisher, properties, request, CONSUMER, TYPES);
	}

	private ListSummary summary() {
		List<ListSummary> summaries = publisher.records.stream().filter(ListSummary.class::isInstance)
				.map(ListSummary.class::cast).toList();
		assertEquals(1, summaries.size(), "Exactly one summary per list.");
		return summaries.getFirst();
	}

	@Test
	void concurrentRecordsSumCorrectly() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(THREADS);
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<?>> futures = IntStream.range(0, THREADS).<Future<?>>mapToObj(thread -> executor.submit(() -> {
				start.await();
				for (int index = 0; index < RECORDS_PER_THREAD; index++) {
					listAudit.record(index % 2 == 0 ? PERMIT : DENY, TYPE, ID);
				}
				return null;
			})).toList();
			start.countDown();
			for (Future<?> future : futures) {
				future.get(AWAIT_SECONDS, TimeUnit.SECONDS);
			}
		} finally {
			executor.shutdownNow();
		}

		listAudit.publishSummary(ListSummary.Outcome.COMPLETED);

		long total = (long) THREADS * RECORDS_PER_THREAD;
		ListSummary summary = summary();
		assertEquals(total, summary.decided());
		assertEquals(total / 2, summary.permitted());
		assertEquals(total / 2, summary.denied());
		assertEquals(Map.of(AccessAuditReason.POLICY, total / 2), summary.deniedByReason());
		assertEquals(Map.of(UID, total / 2), summary.deniedByPolicy());
		assertFalse(summary.policiesTruncated());
	}

	@Test
	void summaryNamesTheListAndCountsEveryReason() {
		listAudit.record(PERMIT, TYPE, ID);
		listAudit.record(AccessDecision.failure(UID, "timeout", false), TYPE, ID);
		listAudit.record(AccessDecision.entityUnrenderable("no id"), TYPES, null);
		listAudit.undecided(3);

		listAudit.publishSummary(ListSummary.Outcome.FAILED);

		ListSummary summary = summary();
		assertEquals(new ListSummary(summary.timestamp(), PolicyScope.CATALOG.value(), TYPES, CONSUMER.identity(),
				HttpMethod.GET.name(), PATH, REQUEST_ID, 3, 1, 2, 3,
				Map.of(AccessAuditReason.PDP_UNAVAILABLE, 1L, AccessAuditReason.ENTITY_UNRENDERABLE, 1L),
				Map.of(UID, 1L), false, ListSummary.Outcome.FAILED), summary);
	}

	@Test
	void thePolicyCapSetsPoliciesTruncated() {
		int distinct = ListSummary.MAX_SUMMARY_POLICIES + 2;
		IntStream.range(0, distinct).forEach(index -> listAudit.record(
				AccessDecision.policy(false, "no", "urn:policy:" + index), TYPE, ID));

		listAudit.publishSummary(ListSummary.Outcome.COMPLETED);

		ListSummary summary = summary();
		assertEquals(distinct, summary.denied());
		assertEquals(ListSummary.MAX_SUMMARY_POLICIES, summary.deniedByPolicy().size());
		assertTrue(summary.policiesTruncated());
	}

	@Test
	void theSummaryIsPublishedOnceWhenErrorAndCancelBothFire() {
		listAudit.publishSummary(ListSummary.Outcome.FAILED);
		listAudit.publishSummary(ListSummary.Outcome.CANCELLED);
		listAudit.publishSummary(ListSummary.Outcome.COMPLETED);

		assertEquals(ListSummary.Outcome.FAILED, summary().outcome());
	}

	static Stream<Arguments> details() {
		// list-detail, the decision, whether it gets its own record
		return Stream.of(
				Arguments.of(ListDetail.SUMMARY, PERMIT, false),
				Arguments.of(ListDetail.SUMMARY, DENY, false),
				Arguments.of(ListDetail.DENIED, PERMIT, false),
				Arguments.of(ListDetail.DENIED, DENY, true),
				Arguments.of(ListDetail.ALL, PERMIT, true),
				Arguments.of(ListDetail.ALL, DENY, true));
	}

	@ParameterizedTest(name = "{0}, permitted {1} -> own record {2}")
	@MethodSource("details")
	void perEntityRecordsFollowTheListDetail(ListDetail detail, AccessDecision decision, boolean published) {
		properties.getAudit().setListDetail(detail);

		assertEquals(published, listAudit.record(decision, TYPE, ID));

		assertEquals(published ? 1 : 0, publisher.records.size());
		if (published) {
			AccessAuditRecord.Decision record = publisher.single();
			assertEquals(decision.permitted(), record.permitted());
			assertEquals(ID.toString(), record.resourceId());
			assertEquals(REQUEST_ID, record.requestId());
			assertEquals(PolicyScope.CATALOG.value(), record.scope());
		}
	}

	@Test
	void disabledAuditsNothing() {
		properties.getAudit().setListDetail(ListDetail.ALL);

		assertFalse(ListAudit.DISABLED.record(DENY, TYPE, ID));
		ListAudit.DISABLED.undecided(1);
		ListAudit.DISABLED.publishSummary(ListSummary.Outcome.COMPLETED);

		assertEquals(List.of(), publisher.records);
	}
}
