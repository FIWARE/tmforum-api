package org.fiware.tmforum.productcatalog;

import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.productcatalog.api.EventsSubscriptionApiTestClient;
import org.fiware.productcatalog.model.EventSubscriptionInputVO;
import org.fiware.productcatalog.model.EventSubscriptionVO;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.storage.postgresql.OutboxProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.awaitility.Awaitility.await;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.NOT_FOUND_MESSAGE;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_TERM;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-08, the {@code get} half of UC-1: an offering whose term carries a visibility policy is served to a subject the
 * PDP permits and answers a denied subject exactly like an entity that does not exist. The read side of UC-2: the
 * offering's own policy is asked at action {@code read} only, so its {@code use} verdict never decides a read.
 * Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@Property(name = RecordingHubController.ENABLED_PROPERTY, value = "true")
// postgresql delivers the update event through the outbox, which the module's test config turns off
@Property(name = OutboxProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyProductOfferingIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String HUB_PATH = "/hub";
	private static final String POLICY_UID = "odrl:uid";
	private static final String CONTRACT_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/contract";
	/** The policy the permitted PATCH adds; the PDP denies it to everyone. */
	private static final String ADDED_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/added";
	private static final String ADDED_TERM_NAME = "edc:addedContractDefinition";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String READ_ACTION = "read";
	private static final String USE_ACTION = "use";

	private static final String OFFERING_NAME = "AP-08 offering";
	private static final String PATCHED_NAME = "patched by a denied subject";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String EVENT_TYPE_KEY = "eventType";
	private static final String EVENT_KEY = "event";
	private static final String EVENT_PAYLOAD_KEY = "productOffering";
	private static final String UPDATE_EVENT = "ProductOfferingAttributeValueChangeEvent";
	private static final String HUB_NAME = "access-policy-update";
	private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(20);
	private static final int REPEATED_READS = 3;

	/** The two subjects of UC-1 and the answer each gets for the governed offering. */
	enum Caller {
		A(IDENTITY_A, TOKEN_A, HttpStatus.OK),
		B(IDENTITY_B, TOKEN_B, HttpStatus.NOT_FOUND);

		private final String identity;
		private final String token;
		private final HttpStatus readStatus;

		Caller(String identity, String token, HttpStatus readStatus) {
			this.identity = identity;
			this.token = token;
			this.readStatus = readStatus;
		}
	}

	private AccessPolicyTestSupport support;
	private final List<String> hubIds = new ArrayList<>();

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private EventsSubscriptionApiTestClient hubApiTestClient;
	@Inject
	private RecordingHubController hubs;
	@Inject
	private EmbeddedServer server;

	public AccessPolicyProductOfferingIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ProductOffering.TYPE_PRODUCT_OFFERING;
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

	/** Fresh rules, and no verdict cached by an earlier test, so every test counts its own PDP calls. */
	@BeforeEach
	public void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
		pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON)
				.deny(ADDED_POLICY_UID, IDENTITY_A, STUB_DENY_REASON);
		// UC-2: the offering's own policy reads unconstrained
		for (Caller caller : Caller.values()) {
			pdp().permit(CONTRACT_POLICY_UID, caller.identity, READ_ACTION);
		}
	}

	@AfterEach
	public void unregisterHubs() throws Exception {
		for (String hubId : hubIds) {
			callAndCatch(() -> hubApiTestClient.unregisterListener(null, hubId));
		}
		hubIds.clear();
		hubs.clear();
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Caller.class)
	public void readIsAnsweredByTheDecision(Caller caller) throws Exception {
		String id = createOffering();

		HttpResponse<String> read = get(id, caller);

		assertEquals(caller.readStatus, read.getStatus(), "The read must follow the PDP's decision.");
		if (caller.readStatus == HttpStatus.OK) {
			assertEquals(id, body(read).get(ID).asString(), "The permitted read must return the offering.");
		}
	}

	/**
	 * UC-2, read side: the {@code use} verdict of the offering's own policy never decides a read, whichever way it
	 * would decide. A gets the offering although {@code use} is denied to A, and a {@code use} permit does not open the
	 * read the term's policy denies B.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(Caller.class)
	public void contractPolicyDoesNotDecideReads(Caller caller) throws Exception {
		if (caller.readStatus == HttpStatus.OK) {
			pdp().deny(CONTRACT_POLICY_UID, caller.identity, USE_ACTION, STUB_DENY_REASON);
		} else {
			pdp().permit(CONTRACT_POLICY_UID, caller.identity, USE_ACTION);
		}
		String id = createOffering();

		HttpResponse<String> read = get(id, caller);

		assertEquals(caller.readStatus, read.getStatus(), "The read must ignore the use verdict.");
		boolean visible = caller.readStatus == HttpStatus.OK;
		if (!visible) {
			assertTrue(read.getBody(String.class).orElse("").contains(NOT_FOUND_MESSAGE),
					"A denied read must answer the standard not-found body: " + read.body());
		}
		assertEquals(visible, list(caller).contains(id), "The list must ignore the use verdict.");
		assertEquals(0, pdp().requestCount(CONTRACT_POLICY_UID, caller.identity, USE_ACTION),
				"A read must never ask a policy at action use.");
	}

	@Test
	public void denialIsIndistinguishableFromAMissingEntity() throws Exception {
		String id = createOffering();
		HttpResponse<String> denied = get(id, Caller.B);
		assertEquals(HttpStatus.NOT_FOUND, denied.getStatus(), "B must be denied.");

		// through the API, so the entities cache is invalidated and the next read is a genuine miss; as A, so the
		// deletion does not lean on the D6 gap that AP-23 closes
		assertTrue(delete(id, Caller.A).getStatus().getCode() < HttpStatus.MULTIPLE_CHOICES.getCode(),
				"The offering must be deleted.");
		assertEquals(HttpStatus.NOT_FOUND, get(id, Caller.A).getStatus(), "The offering must be gone.");
		HttpResponse<String> missing = get(id, Caller.B);

		assertEquals(missing.getStatus(), denied.getStatus(), "A denial must answer the status of a miss.");
		assertEquals(headersWithoutDate(missing), headersWithoutDate(denied),
				"A denial must answer the headers of a miss.");
		String deniedBody = denied.getBody(String.class).orElse("");
		assertTrue(deniedBody.contains(NOT_FOUND_MESSAGE),
				"The denial must carry the standard not-found body, or the comparison proves nothing: " + deniedBody);
		assertEquals(missing.getBody(String.class).orElse(""), deniedBody, "A denial must answer the body of a miss.");
	}

	@Test
	public void deniedSubjectCannotPatch() throws Exception {
		String id = createOffering();
		ObjectNode patch = JsonNodeFactory.instance.objectNode().put(NAME, PATCHED_NAME);

		assertEquals(HttpStatus.NOT_FOUND, patch(id, patch, Caller.B).getStatus(),
				"A denied subject must not find the offering to patch.");

		HttpResponse<String> readBack = get(id, Caller.A);
		assertEquals(HttpStatus.OK, readBack.getStatus());
		assertEquals(OFFERING_NAME, body(readBack).get(NAME).asString(), "The denied PATCH must not be applied.");
	}

	/** Guards Step 1: the event publisher reads the new state unfiltered, so the write is answered and announced. */
	@Test
	public void permittedPatchThatDeniesTheCallerSucceedsAndFiresTheUpdate() throws Exception {
		registerUpdateHub();
		String id = createOffering();
		ObjectNode patch = JsonNodeFactory.instance.objectNode();
		patch.putArray(PRODUCT_OFFERING_TERM).add(uc1Term()).add(addedTerm());

		HttpResponse<String> patched = patch(id, patch, Caller.A);

		assertEquals(HttpStatus.OK, patched.getStatus(), "The permitted PATCH must succeed: " + patched.body());
		assertEquals(2, body(patched).get(PRODUCT_OFFERING_TERM).size(), "The PATCH must answer the patched body.");
		await().atMost(DELIVERY_TIMEOUT).until(() -> !updateEvents(id).isEmpty());
		assertEquals(HttpStatus.NOT_FOUND, get(id, Caller.A).getStatus(),
				"The added policy must deny A from now on.");
	}

	/** A subject that cannot read an entity cannot delete it (AP-23). */
	@Test
	public void deleteOfDeniedEntityIsBlocked() throws Exception {
		String id = createOffering();

		assertEquals(HttpStatus.NOT_FOUND, delete(id, Caller.B).getStatus(),
				"A denied subject must not find the offering to delete.");
		assertEquals(HttpStatus.OK, get(id, Caller.A).getStatus(), "The denied DELETE must not remove the offering.");
	}

	@Test
	public void repeatedReadsAskThePdpOncePerPolicyAndSubject() throws Exception {
		String id = createOffering();

		for (int i = 0; i < REPEATED_READS; i++) {
			for (Caller caller : Caller.values()) {
				assertEquals(caller.readStatus, get(id, caller).getStatus());
			}
		}

		assertEquals(1, pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_A), "A's verdict must be cached.");
		assertEquals(1, pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_B), "B's verdict must be cached.");
		assertEquals(1, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY_A, READ_ACTION),
				"The offering's own policy must be asked once at action read.");
		assertEquals(0, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY_A, USE_ACTION),
				"A read must never ask a policy at action use.");
	}

	private String createOffering() {
		return AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, OFFERING_NAME,
				request -> authorize(request, Caller.A),
				offering -> AccessPolicyTestSupport.withUc1ContractPolicy(AccessPolicyTestSupport.withUc1Term(offering)));
	}

	private HttpResponse<String> get(String id, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(authorize(HttpRequest.GET(offeringPath(id)), caller), String.class));
	}

	private Set<String> list(Caller caller) throws Exception {
		HttpResponse<String> list = callAndCatch(() -> httpClient.toBlocking()
				.exchange(authorize(HttpRequest.GET(PRODUCT_OFFERING_PATH), caller), String.class));
		assertEquals(HttpStatus.OK, list.getStatus(), list.body());
		Set<String> ids = new HashSet<>();
		body(list).forEach(item -> ids.add(item.get(ID).asString()));
		return ids;
	}

	private HttpResponse<String> patch(String id, ObjectNode body, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(authorize(HttpRequest.PATCH(offeringPath(id), body.toString()), caller), String.class));
	}

	private HttpResponse<String> delete(String id, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(authorize(HttpRequest.DELETE(offeringPath(id)), caller), String.class));
	}

	private void registerUpdateHub() throws Exception {
		EventSubscriptionInputVO input = new EventSubscriptionInputVO()
				.callback(server.getURI() + RecordingHubController.PATH + "/" + HUB_NAME)
				.query(EVENT_TYPE_KEY + "=" + UPDATE_EVENT);
		HttpResponse<EventSubscriptionVO> response = callAndCatch(() -> hubApiTestClient.registerListener(null, input));
		assertEquals(HttpStatus.CREATED, response.getStatus(), "The hub must be registered.");
		hubIds.add(response.getBody().orElseThrow().getId());
	}

	// earlier tests may leave outbox rows of other offerings behind
	private List<Map<String, Object>> updateEvents(String id) {
		return hubs.received(HUB_NAME).stream()
				.filter(event -> UPDATE_EVENT.equals(event.get(EVENT_TYPE_KEY)))
				.filter(event -> event.get(EVENT_KEY) instanceof Map<?, ?> payload
						&& payload.get(EVENT_PAYLOAD_KEY) instanceof Map<?, ?> offering
						&& id.equals(offering.get(ID)))
				.toList();
	}

	private static <T> MutableHttpRequest<T> authorize(MutableHttpRequest<T> request, Caller caller) {
		return request.bearerAuth(caller.token);
	}

	private static String offeringPath(String id) {
		return PRODUCT_OFFERING_PATH + "/" + id;
	}

	private static Map<String, List<String>> headersWithoutDate(HttpResponse<?> response) {
		Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		headers.putAll(response.getHeaders().asMap());
		headers.remove(HttpHeaders.DATE);
		return headers;
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body());
	}

	private StubPolicyDecisionPoint pdp() {
		return support.pdp();
	}

	// the UC-1 access policy under another uid
	private static ObjectNode addedTerm() {
		ObjectNode term = uc1Term();
		term.put(NAME, ADDED_TERM_NAME);
		((ObjectNode) term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)).put(POLICY_UID, ADDED_POLICY_UID);
		return term;
	}
}
