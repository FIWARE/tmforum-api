package org.fiware.tmforum.productcatalog;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessAuditPublisher;
import org.fiware.tmforum.accesspolicy.AccessAuditReason;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord.Decision;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord.ListSummary;
import org.fiware.tmforum.accesspolicy.AccessAuditRequestId;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.PolicyScope;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.productcatalog.RecordingAccessAuditSink.Behaviour;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-18, UC-11: every access decision leaves one audit record, the same in {@code observe} as in {@code enforce}, a
 * list one summary plus the per-entity records {@code audit.list-detail} asks for, and neither a slow nor a failing sink
 * changes a response. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = AccessPolicyAuditIT.AUDIT_ENABLED_PROPERTY, value = "true")
@Property(name = RecordingAccessAuditSink.ENABLED_PROPERTY, value = "true")
// the module's test config turns metrics off, which leaves the publisher without a registry
@Property(name = "micronaut.metrics.enabled", value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyAuditIT extends AbstractApiIT implements TestPropertyProvider {

	static final String AUDIT_ENABLED_PROPERTY = AccessPolicyProperties.PREFIX + ".audit.enabled";

	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);

	/** Prefixes every request id this IT sends, so a generated one stands out. */
	private static final String REQUEST_ID_PREFIX = "audit-it-";
	private static final String SENTINEL = "audit-it-sentinel";
	private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(15);
	/** A get must answer well within the delay a slow sink holds its record for. */
	private static final Duration MAX_GET_UNDER_SLOW_SINK = RecordingAccessAuditSink.SLOW_DELAY.dividedBy(2);
	private static final Duration POLL_INTERVAL = Duration.ofMillis(50);

	private static final String OFFERING_NAME = "AP-18 offering";
	private static final String SPECIFICATION_NAME = "AP-18 specification";
	/** Listed with {@link #PAGE_LIMIT}, every other one denied to B, so a page needs a refill under enforce. */
	private static final int LIST_SIZE = 12;
	private static final int PAGE_LIMIT = 5;
	private static final int PERMITTED_EVERY = 2;
	// a target makes the policy resource-side, so the decision cache keys each listed offering on its own
	private static final String POLICY_TARGET = "target";
	private static final String LIST_TARGET = "urn:ngsi-ld:product-offering:ap-18-list";
	private static final String LIST_QUERY = "?offset=0&limit=" + PAGE_LIMIT;
	/** A page is 206 when the backend reports a total above it, 200 otherwise. */
	private static final Set<HttpStatus> LIST_STATUSES = Set.of(HttpStatus.OK, HttpStatus.PARTIAL_CONTENT);
	/** Not part of any record: the path is audited without its query. */
	private static final String GET_QUERY = "?fields=name";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String PRODUCT_SPECIFICATION_FIELD = "productSpecification";
	private static final String JWT_SEPARATOR = "\\.";
	private static final int JWT_PAYLOAD = 1;
	private static final String CLEANED_TYPES = String.join(",", ProductOffering.TYPE_PRODUCT_OFFERING,
			ProductSpecification.TYPE_PRODUCT_SPECIFICATION);

	/** A caller of the UC-1 offering, who the stub PDP permits or denies. */
	enum Caller {
		PERMITTED(TOKEN_A, IDENTITY_A, true),
		DENIED(TOKEN_B, IDENTITY_B, false);

		private final String token;
		private final String identity;
		private final boolean permitted;

		Caller(String token, String identity, boolean permitted) {
			this.token = token;
			this.identity = identity;
			this.permitted = permitted;
		}
	}

	/** A decision reason other than the policy's own, and how to provoke it. */
	enum ReasonCase {
		DEFAULT_DECISION(false, true, AccessAuditReason.DEFAULT_DECISION, null),
		PDP_UNAVAILABLE(true, false, AccessAuditReason.PDP_UNAVAILABLE, UC1_ACCESS_POLICY_UID);

		private final boolean withPolicy;
		private final boolean permitted;
		private final AccessAuditReason reason;
		private final String policyUid;

		ReasonCase(boolean withPolicy, boolean permitted, AccessAuditReason reason, String policyUid) {
			this.withPolicy = withPolicy;
			this.permitted = permitted;
			this.reason = reason;
			this.policyUid = policyUid;
		}
	}

	/** The offerings of a list fixture, and those the stub PDP permits to B. */
	private record ListFixture(Set<String> all, Set<String> permittedToB) {
	}

	private AccessPolicyTestSupport support;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private AccessPolicyProperties properties;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	@StorageAdapter
	private EntityRepository entityRepository;
	@Inject
	private RecordingAccessAuditSink sink;
	@Inject
	private AccessAuditPublisher publisher;
	@Inject
	private MeterRegistry meterRegistry;

	public AccessPolicyAuditIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return CLEANED_TYPES;
	}

	@Override
	public Map<String, String> getProperties() {
		support = AccessPolicyTestSupport.start();
		return support.properties();
	}

	@AfterAll
	public void stopSupport() {
		support.close();
	}

	@BeforeEach
	public void resetAudit() {
		properties.setMode(Mode.ENFORCE);
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(ListDetail.SUMMARY);
		sink.behave(Behaviour.RECORD);
		drain();
		sink.clear();
		resetDecisions();
	}

	@AfterEach
	public void restoreDefaults() {
		properties.setMode(Mode.ENFORCE);
		properties.getAudit().setEnabled(true);
		properties.getAudit().setListDetail(ListDetail.SUMMARY);
		// releases a record a slow sink still holds
		sink.behave(Behaviour.RECORD);
	}

	static Stream<Arguments> modesAndCallers() {
		return Arrays.stream(Mode.values())
				.flatMap(mode -> Arrays.stream(Caller.values()).map(caller -> Arguments.of(mode, caller)));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("modesAndCallers")
	public void getLeavesOneRecordOfTheDecisionAndNoSecret(Mode mode, Caller caller) throws Exception {
		String id = storeUc1Offering(OFFERING_NAME);
		String requestId = requestId();
		properties.setMode(mode);

		HttpResponse<String> response = get(id, caller.token, requestId);

		boolean served = caller.permitted || mode == Mode.OBSERVE;
		assertEquals(served ? HttpStatus.OK : HttpStatus.NOT_FOUND, response.getStatus(), response.body());
		Decision decision = singleDecision(requestId);
		assertEquals(caller.permitted, decision.permitted(), "The record must hold the PDP's decision, not the mode's.");
		assertEquals(AccessAuditReason.POLICY, decision.reason());
		assertNull(decision.detail(), "A PDP's reason may echo claims and must not be recorded.");
		assertEquals(UC1_ACCESS_POLICY_UID, decision.policyUid());
		assertEquals(PolicyScope.CATALOG.value(), decision.scope());
		assertEquals(ProductOffering.TYPE_PRODUCT_OFFERING, decision.resourceType());
		assertEquals(id, decision.resourceId());
		assertEquals(caller.identity, decision.subject());
		assertEquals(HttpMethod.GET.name(), decision.method());
		assertEquals(PRODUCT_OFFERING_PATH + "/" + id, decision.path(), "The path must be recorded without its query.");
		assertEquals(requestId, decision.requestId());
		assertNull(decision.writtenType());
		assertNull(decision.writtenId());
		assertNoSecretOf(caller, decision);
	}

	/** UC-11: a denied caller gets the permitted caller's answer in observe, and the same record as in enforce. */
	@ParameterizedTest
	@EnumSource(Caller.class)
	public void observeRecordsWhatEnforceRecords(Caller caller) throws Exception {
		String id = storeUc1Offering(OFFERING_NAME);
		String requestId = requestId();

		HttpResponse<String> enforced = get(id, caller.token, requestId);
		Decision enforcedRecord = singleDecision(requestId);
		sink.clear();
		resetDecisions();
		properties.setMode(Mode.OBSERVE);
		HttpResponse<String> observed = get(id, caller.token, requestId);
		Decision observedRecord = singleDecision(requestId);
		properties.setMode(Mode.ENFORCE);
		HttpResponse<String> permitted = get(id, TOKEN_A, requestId());

		assertEquals(caller.permitted ? HttpStatus.OK : HttpStatus.NOT_FOUND, enforced.getStatus());
		assertEquals(HttpStatus.OK, observed.getStatus(), "Observe must filter nothing.");
		assertEquals(body(permitted), body(observed), "Observe must answer a denied caller the permitted body.");
		assertEquals(withoutTimestamp(enforcedRecord), withoutTimestamp(observedRecord),
				"Observe must record the decision as enforce does.");
	}

	@ParameterizedTest
	@EnumSource(ReasonCase.class)
	public void recordNamesWhyTheDecisionWasMade(ReasonCase reasonCase) throws Exception {
		String id = reasonCase.withPolicy ? storeUc1Offering(OFFERING_NAME)
				: AccessPolicyTestSupport.storeOffering(entityRepository, OFFERING_NAME, UnaryOperator.identity());
		if (reasonCase == ReasonCase.PDP_UNAVAILABLE) {
			pdp().failWith(HttpStatus.INTERNAL_SERVER_ERROR.getCode());
		}
		String requestId = requestId();

		get(id, TOKEN_A, requestId);

		Decision decision = singleDecision(requestId);
		assertEquals(reasonCase.reason, decision.reason());
		assertEquals(reasonCase.permitted, decision.permitted());
		assertEquals(reasonCase.policyUid, decision.policyUid());
		assertEquals(reasonCase == ReasonCase.PDP_UNAVAILABLE, decision.detail() != null,
				"Only a reason this module writes itself may be recorded as detail.");
	}

	static Stream<Arguments> listDetailsAndModes() {
		return Arrays.stream(ListDetail.values())
				.flatMap(detail -> Arrays.stream(Mode.values()).map(mode -> Arguments.of(detail, mode)));
	}

	/**
	 * A list writes one summary of the entities it decided: under enforce the refilled scan, under observe the one page
	 * the storage returned. The stub PDP sees each decision once, so its requests name the scanned set.
	 */
	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("listDetailsAndModes")
	public void listWritesOneSummaryAndTheRequestedDetail(ListDetail listDetail, Mode mode) throws Exception {
		ListFixture fixture = storeListFixture();
		properties.setMode(mode);
		properties.getAudit().setListDetail(listDetail);
		String requestId = requestId();

		HttpResponse<String> response = list(TOKEN_B, requestId);

		assertTrue(LIST_STATUSES.contains(response.getStatus()), response.body());
		Set<String> scanned = scannedFor(IDENTITY_B);
		Set<String> permitted = intersection(scanned, fixture.permittedToB());
		Set<String> denied = new HashSet<>(scanned);
		denied.removeAll(fixture.permittedToB());
		if (mode == Mode.OBSERVE) {
			assertEquals(Set.copyOf(ids(response)), scanned, "Observe must decide exactly the returned page.");
		} else {
			assertEquals(PAGE_LIMIT, ids(response).size(), "Enforce must refill the page.");
			assertFalse(denied.isEmpty(), "The refilled scan must have met a denial.");
		}
		List<AccessAuditRecord> records = recordsOf(requestId);
		List<ListSummary> summaries = records.stream().filter(ListSummary.class::isInstance)
				.map(ListSummary.class::cast).toList();
		assertEquals(1, summaries.size(), "A list must write exactly one summary: " + summaries);
		ListSummary summary = summaries.getFirst();
		assertEquals(scanned.size(), summary.decided());
		assertEquals(permitted.size(), summary.permitted());
		assertEquals(denied.size(), summary.denied());
		assertEquals(0, summary.undecided());
		assertEquals(denied.isEmpty() ? Map.of() : Map.of(AccessAuditReason.POLICY, (long) denied.size()),
				summary.deniedByReason());
		assertEquals(denied.isEmpty() ? Map.of() : Map.of(UC1_ACCESS_POLICY_UID, (long) denied.size()),
				summary.deniedByPolicy());
		assertEquals(ListSummary.Outcome.COMPLETED, summary.outcome());
		assertEquals(IDENTITY_B, summary.subject());
		assertEquals(PRODUCT_OFFERING_PATH, summary.path());
		List<String> recordedIds = decisions(records).stream().map(Decision::resourceId).toList();
		Set<String> expectedIds = switch (listDetail) {
			case SUMMARY -> Set.of();
			case DENIED -> denied;
			case ALL -> scanned;
		};
		assertEquals(expectedIds.size(), recordedIds.size(), "Each decision may be recorded once: " + recordedIds);
		assertEquals(expectedIds, Set.copyOf(recordedIds));
	}

	/** The decisions observe makes on a first page are a subset of enforce's, each recorded alike. */
	@Test
	public void listRecordsAgreePerEntityAcrossModes() throws Exception {
		ListFixture fixture = storeListFixture();
		properties.getAudit().setListDetail(ListDetail.ALL);
		String enforceRequestId = requestId();
		list(TOKEN_B, enforceRequestId);
		Map<String, Decision> enforced = byResourceId(decisions(recordsOf(enforceRequestId)));
		resetDecisions();
		permitToB(fixture.permittedToB());

		properties.setMode(Mode.OBSERVE);
		String observeRequestId = requestId();
		list(TOKEN_B, observeRequestId);
		Map<String, Decision> observed = byResourceId(decisions(recordsOf(observeRequestId)));

		assertEquals(PAGE_LIMIT, observed.size(), "Observe must decide the one page: " + observed.keySet());
		assertTrue(enforced.keySet().containsAll(observed.keySet()),
				"Every entity observe decides at offset 0 must be decided by enforce too.");
		observed.forEach((id, decision) -> assertEquals(withoutTimestampAndRequestId(enforced.get(id)),
				withoutTimestampAndRequestId(decision), "The records of " + id + " must agree across modes."));
	}

	/** A sink that blocks or throws changes neither status nor body, and never delays the answer. */
	@ParameterizedTest
	@EnumSource(value = Behaviour.class, names = {"SLOW", "FAIL"})
	public void badSinkChangesNoResponse(Behaviour behaviour) throws Exception {
		ListFixture fixture = storeListFixture();
		String deniedId = fixture.all().stream().filter(id -> !fixture.permittedToB().contains(id)).findFirst()
				.orElseThrow();
		String permittedId = fixture.permittedToB().iterator().next();
		List<HttpResponse<String>> healthy = List.of(get(permittedId, TOKEN_B, requestId()),
				get(deniedId, TOKEN_B, requestId()), list(TOKEN_B, requestId()));
		resetDecisions();
		permitToB(fixture.permittedToB());
		// the healthy records must not reach the degraded sink
		drain();
		double failedBefore = failedRecords();
		List<String> degradedIds = List.of(requestId(), requestId(), requestId());

		sink.behave(behaviour);
		Instant start = Instant.now();
		HttpResponse<String> permittedGet = get(permittedId, TOKEN_B, degradedIds.get(0));
		Duration getDuration = Duration.between(start, Instant.now());
		List<HttpResponse<String>> degraded = List.of(permittedGet, get(deniedId, TOKEN_B, degradedIds.get(1)),
				list(TOKEN_B, degradedIds.get(2)));
		// two gets and one list summary: one record per degraded request
		if (behaviour == Behaviour.FAIL) {
			awaitFailedRecords(failedBefore + degradedIds.size());
		}
		sink.behave(Behaviour.RECORD);
		for (String degradedId : degradedIds) {
			int expected = behaviour == Behaviour.SLOW ? 1 : 0;
			assertEquals(expected, recordsOf(degradedId).size(),
					"The degraded sink must have been handed the request's record: " + degradedId);
		}
		assertEquals(failedBefore + (behaviour == Behaviour.FAIL ? degradedIds.size() : 0), failedRecords(),
				"Every record the failing sink threw on must be counted as failed.");

		for (int i = 0; i < healthy.size(); i++) {
			assertEquals(healthy.get(i).getStatus(), degraded.get(i).getStatus(), "The sink must not change a status.");
			assertEquals(healthy.get(i).body(), degraded.get(i).body(), "The sink must not change a body.");
		}
		assertTrue(getDuration.compareTo(MAX_GET_UNDER_SLOW_SINK) < 0,
				"A get must not wait for the sink, took " + getDuration);
	}

	/** Without an {@code X-Request-ID}, one request's records still share one generated id. */
	@Test
	public void recordsOfOneRequestShareAGeneratedId() throws Exception {
		storeListFixture();
		properties.getAudit().setListDetail(ListDetail.ALL);

		assertTrue(LIST_STATUSES.contains(list(TOKEN_B, null).getStatus()));

		drain();
		List<AccessAuditRecord> generated = sink.records(record -> record.requestId() != null
				&& !record.requestId().startsWith(REQUEST_ID_PREFIX));
		assertTrue(generated.size() > 1, "The list must leave a summary and its decisions: " + generated);
		Set<String> requestIds = generated.stream().map(AccessAuditRecord::requestId).collect(Collectors.toSet());
		assertEquals(1, requestIds.size(), "All records of one request must share its id: " + requestIds);
		assertNotNull(UUID.fromString(requestIds.iterator().next()), "Without any header the id must be a UUID.");
	}

	@Test
	public void auditOffWritesNoRecord() throws Exception {
		String id = storeUc1Offering(OFFERING_NAME);
		storeListFixture();
		properties.getAudit().setListDetail(ListDetail.ALL);
		properties.getAudit().setEnabled(false);
		String getRequestId = requestId();
		String listRequestId = requestId();

		get(id, TOKEN_B, getRequestId);
		list(TOKEN_B, listRequestId);
		properties.getAudit().setEnabled(true);

		assertEquals(List.of(), recordsOf(getRequestId), "A disabled audit must write no record of a get.");
		assertEquals(List.of(), recordsOf(listRequestId), "A disabled audit must write no record of a list.");
	}

	/** The reference gate records the hidden target of a write as a {@code catalog} denial. */
	@Test
	public void hiddenReferenceLeavesADenyRecord() throws Exception {
		String specification = AccessPolicyTestSupport.createSpecification(entityRepository, SPECIFICATION_NAME,
				uc1Policy(), List.of(), List.of());
		ObjectNode offering = JsonNodeFactory.instance.objectNode().put(NAME, OFFERING_NAME);
		offering.putObject(PRODUCT_SPECIFICATION_FIELD).put(ID, specification);
		String requestId = requestId();

		HttpResponse<String> response = callAndCatch(() -> httpClient.toBlocking().exchange(
				withRequestId(HttpRequest.POST(PRODUCT_OFFERING_PATH, offering.toString()).bearerAuth(TOKEN_B),
						requestId), String.class));

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), response.body());
		List<Decision> specificationDecisions = decisions(recordsOf(requestId)).stream()
				.filter(decision -> ProductSpecification.TYPE_PRODUCT_SPECIFICATION.equals(decision.resourceType()))
				.toList();
		assertEquals(1, specificationDecisions.size(), "The reference must be recorded once: " + specificationDecisions);
		Decision decision = specificationDecisions.getFirst();
		assertFalse(decision.permitted());
		assertEquals(specification, decision.resourceId());
		assertEquals(PolicyScope.CATALOG.value(), decision.scope());
		assertEquals(HttpMethod.POST.name(), decision.method());
		assertEquals(IDENTITY_B, decision.subject());
	}

	/** A cold decision cache, and a stub permitting the UC-1 policy to A only. */
	private void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
		pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A);
	}

	/**
	 * Waits until the sink wrote everything queued so far: the publisher's single worker writes in order, so a
	 * sentinel written last follows every record of a finished request.
	 */
	private void drain() {
		String sentinelId = SENTINEL + UUID.randomUUID();
		publisher.publish(new ListSummary(Instant.now(), SENTINEL, SENTINEL, SENTINEL, null, null, sentinelId, 0, 0,
				0, 0, Map.of(), Map.of(), false, ListSummary.Outcome.COMPLETED));
		sink.await(record -> sentinelId.equals(record.requestId()), 1, AWAIT_TIMEOUT);
	}

	private double failedRecords() {
		Counter counter = meterRegistry.find(AccessAuditPublisher.AUDIT_RECORDS_METRIC)
				.tags(AccessAuditPublisher.OUTCOME_TAG, AccessAuditPublisher.OUTCOME_FAILED).counter();
		return counter == null ? 0.0 : counter.count();
	}

	/** Polls the failed-records metric, because the sink fails on the publisher's worker thread. */
	private void awaitFailedRecords(double expected) throws InterruptedException {
		Instant deadline = Instant.now().plus(AWAIT_TIMEOUT);
		while (failedRecords() < expected) {
			if (Instant.now().isAfter(deadline)) {
				throw new AssertionError(String.format("Expected %s failed audit records within %s, got %s",
						expected, AWAIT_TIMEOUT, failedRecords()));
			}
			Thread.sleep(POLL_INTERVAL);
		}
	}

	/** All records of {@code requestId}, once everything published before is written. */
	private List<AccessAuditRecord> recordsOf(String requestId) {
		drain();
		return sink.records(record -> requestId.equals(record.requestId()));
	}

	private Decision singleDecision(String requestId) {
		List<AccessAuditRecord> records = recordsOf(requestId);
		assertEquals(1, records.size(), "A get must leave exactly one record: " + records);
		assertTrue(records.getFirst() instanceof Decision, "A get must leave a decision: " + records);
		return (Decision) records.getFirst();
	}

	private static List<Decision> decisions(List<AccessAuditRecord> records) {
		return records.stream().filter(Decision.class::isInstance).map(Decision.class::cast).toList();
	}

	private static Map<String, Decision> byResourceId(List<Decision> decisions) {
		return decisions.stream().collect(Collectors.toMap(Decision::resourceId, Function.identity()));
	}

	private static Decision withoutTimestamp(Decision decision) {
		return copy(decision, decision.requestId());
	}

	private static Decision withoutTimestampAndRequestId(Decision decision) {
		return copy(decision, null);
	}

	private static Decision copy(Decision decision, String requestId) {
		return new Decision(Instant.EPOCH, decision.permitted(), decision.reason(), decision.detail(),
				decision.policyUid(), decision.scope(), decision.resourceType(), decision.resourceId(),
				decision.subject(), decision.method(), decision.path(), requestId, decision.writtenType(),
				decision.writtenId());
	}

	/** Neither the token nor any claim value but the identity may show up in the record. */
	private void assertNoSecretOf(Caller caller, AccessAuditRecord record) {
		String rendered = record.toString();
		assertFalse(rendered.contains(caller.token), "The record must not hold the token.");
		JsonNode claims = jsonMapper.readTree(new String(Base64.getUrlDecoder()
				.decode(caller.token.split(JWT_SEPARATOR)[JWT_PAYLOAD]), StandardCharsets.UTF_8));
		List<String> values = new ArrayList<>();
		collectTexts(claims, values);
		values.stream().filter(value -> !value.equals(caller.identity))
				.forEach(value -> assertFalse(rendered.contains(value), "The record must not hold the claim " + value));
	}

	private static void collectTexts(JsonNode node, List<String> texts) {
		if (node.isString()) {
			texts.add(node.asString());
		}
		node.forEach(child -> collectTexts(child, texts));
	}

	/** Stores {@link #LIST_SIZE} UC-1 offerings, every {@link #PERMITTED_EVERY}th permitted to B. */
	private ListFixture storeListFixture() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < LIST_SIZE; i++) {
			ids.add(storeListOffering(OFFERING_NAME + " " + i));
		}
		Set<String> permitted = new HashSet<>();
		for (int i = 0; i < ids.size(); i += PERMITTED_EVERY) {
			permitted.add(ids.get(i));
		}
		permitToB(permitted);
		return new ListFixture(Set.copyOf(ids), permitted);
	}

	private void permitToB(Set<String> ids) {
		ids.forEach(id -> pdp().permitEntity(UC1_ACCESS_POLICY_UID, id, IDENTITY_B));
	}

	private String storeUc1Offering(String name) {
		return AccessPolicyTestSupport.storeOffering(entityRepository, name, offering -> {
			offering.setProductOfferingTerm(List.of(AccessPolicyTestSupport.uc1DomainTerm(jsonMapper)));
			return offering;
		});
	}

	@SuppressWarnings("unchecked")
	private String storeListOffering(String name) {
		return AccessPolicyTestSupport.storeOffering(entityRepository, name, offering -> {
			ProductOfferingTerm term = AccessPolicyTestSupport.uc1DomainTerm(jsonMapper);
			term.getAdditionalProperties().stream()
					.filter(policy -> ProductOfferingPolicyCarrier.ACCESS_POLICY.equals(policy.getName()))
					.forEach(policy -> ((Map<String, Object>) policy.getValue()).put(POLICY_TARGET, LIST_TARGET));
			offering.setProductOfferingTerm(List.of(term));
			return offering;
		});
	}

	// a fresh map per entity, so no write path can alter the policy another entity carries
	private Map<String, Object> uc1Policy() {
		return jsonMapper.convertValue(AccessPolicyTestSupport.uc1Term().get(PolicyValues.ACCESS_POLICY), Map.class);
	}

	/** The entities the PDP was asked about for {@code identity}, each at most once since the last reset. */
	private Set<String> scannedFor(String identity) {
		List<String> forwarded = pdp().forwardedEntityIds(UC1_ACCESS_POLICY_UID, identity);
		Set<String> scanned = Set.copyOf(forwarded);
		assertEquals(forwarded.size(), scanned.size(), "Each entity must be decided once: " + forwarded);
		return scanned;
	}

	private static Set<String> intersection(Set<String> a, Set<String> b) {
		return a.stream().filter(b::contains).collect(Collectors.toSet());
	}

	private HttpResponse<String> get(String id, String token, String requestId) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking().exchange(
				withRequestId(HttpRequest.GET(PRODUCT_OFFERING_PATH + "/" + id + GET_QUERY).bearerAuth(token),
						requestId), String.class));
	}

	private HttpResponse<String> list(String token, String requestId) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking().exchange(
				withRequestId(HttpRequest.GET(PRODUCT_OFFERING_PATH + LIST_QUERY).bearerAuth(token), requestId),
				String.class));
	}

	private static <T> MutableHttpRequest<T> withRequestId(MutableHttpRequest<T> request, String requestId) {
		return requestId == null ? request : request.header(AccessAuditRequestId.REQUEST_ID_HEADER, requestId);
	}

	private List<String> ids(HttpResponse<String> response) {
		List<String> ids = new ArrayList<>();
		jsonMapper.readTree(response.body()).forEach(offering -> ids.add(offering.get(ID).asString()));
		return ids;
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(Objects.requireNonNull(response.body()));
	}

	private static String requestId() {
		return REQUEST_ID_PREFIX + UUID.randomUUID();
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}
}
