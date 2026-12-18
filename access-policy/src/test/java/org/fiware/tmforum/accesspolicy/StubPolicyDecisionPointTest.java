package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.ParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Self-test of the stub's rule lookup, counting and reset, talking plain JDK HTTP so it does not lean on the client
 * under test.
 */
class StubPolicyDecisionPointTest {

	private static final String POLICY_UID = "urn:uuid:7e4c2f1a-0b8d-4c3e-9f6a-1d2b3c4d5e6f";
	private static final String OTHER_POLICY_UID = "urn:uuid:0f1e2d3c-4b5a-4968-8776-655443322110";
	private static final String IDENTITY = "did:web:fancy-marketplace.biz";
	private static final String OTHER_IDENTITY = "did:web:other.org";
	private static final String DENY_REASON = "not a marketplace operator";
	private static final String EXPANDED_UID_KEY = "http://www.w3.org/ns/odrl/2/uid";
	private static final String ID_KEY = "@id";
	private static final String PROVIDER = "provider";
	private static final String CUSTOMER = "customer";
	private static final String PROVIDER_PARTY = "urn:ngsi-ld:organization:provider-a";
	private static final String CUSTOMER_PARTY = "urn:ngsi-ld:organization:customer-c";
	private static final String ENTITY_ID = "urn:ngsi-ld:product-offering:a";
	private static final String OTHER_ENTITY_ID = "urn:ngsi-ld:product-specification:b";
	private static final String TOKEN = "eyJhbGciOiJSUzI1NiJ9.e30.c2lnbmF0dXJl";
	private static final String READ = PolicyAction.READ.value();
	private static final String USE = PolicyAction.USE.value();
	private static final int OK = 200;

	private final HttpClient client = HttpClient.newHttpClient();
	private StubPolicyDecisionPoint stub;

	@BeforeEach
	void startStub() {
		stub = StubPolicyDecisionPoint.start();
	}

	@AfterEach
	void stopStub() {
		stub.close();
		client.close();
	}

	private static Map<String, Object> request(Map<String, Object> policy, String identity) {
		return request(policy, identity, null, null);
	}

	private static Map<String, Object> request(Map<String, Object> policy, String identity, String token,
			Map<String, Object> entity) {
		Map<String, Object> subject = new HashMap<>();
		if (identity != null) {
			subject.put("identity", identity);
		}
		if (token != null) {
			subject.put("token", token);
		}
		subject.put("claims", Map.of("vc", List.of()));
		Map<String, Object> jsonInput = new HashMap<>();
		jsonInput.put("subject", subject);
		if (entity != null) {
			jsonInput.put("payload", Map.of("resource", Map.of("type", "product-specification", "entity", entity)));
		}
		return Map.of("policy", policy, "jsonInput", jsonInput);
	}

	private static Map<String, Object> ownedRequest(String policyUid, String identity, Object relatedParty) {
		return request(Map.of("uid", policyUid), identity, null, Map.of("relatedParty", relatedParty));
	}

	private static Map<String, Object> entityRequest(String policyUid, String identity, String entityId) {
		return request(Map.of("uid", policyUid), identity, null, Map.of("id", entityId));
	}

	private static Map<String, Object> party(String id, String role) {
		return Map.of("id", id, "role", role, "@referredType", "Organization");
	}

	private static Map<String, Object> request(String policyUid, String identity) {
		return request(Map.of("uid", policyUid), identity);
	}

	private Map<String, Object> post(Map<String, Object> body) throws IOException, InterruptedException,
			ParseException {
		HttpResponse<String> response = client.send(HttpRequest.newBuilder(
								URI.create(stub.url() + AccessPolicyProperties.DEFAULT_PDP_PATH))
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(body)))
						.build(),
				HttpResponse.BodyHandlers.ofString());
		assertEquals(OK, response.statusCode());
		return JSONObjectUtils.parse(response.body());
	}

	private static Map<String, Object> permitted() {
		return Map.of("allow", true);
	}

	private static Map<String, Object> denied(String reason) {
		return Map.of("allow", false, "explanation", List.of(reason));
	}

	private static Stream<Arguments> lookups() {
		return Stream.of(
				Arguments.of("exact permit", request(POLICY_UID, IDENTITY), permitted()),
				Arguments.of("exact deny", request(OTHER_POLICY_UID, IDENTITY), denied(DENY_REASON)),
				Arguments.of("anonymous rule", request(POLICY_UID, null), permitted()),
				Arguments.of("unknown identity", request(POLICY_UID, OTHER_IDENTITY),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("anonymous rule only for anonymous", request(OTHER_POLICY_UID, null),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("lookups")
	void answersByPolicyAndIdentity(String name, Map<String, Object> request, Map<String, Object> expected)
			throws Exception {
		stub.permit(POLICY_UID, IDENTITY)
				.deny(OTHER_POLICY_UID, IDENTITY, DENY_REASON)
				.permit(POLICY_UID, null);

		assertEquals(expected, post(request));
	}

	private static Stream<Arguments> relatedPartyLookups() {
		List<Map<String, Object>> parties = List.of(party(PROVIDER_PARTY, PROVIDER), party(CUSTOMER_PARTY, CUSTOMER));
		return Stream.of(
				Arguments.of("party in role", ownedRequest(POLICY_UID, IDENTITY, parties), permitted()),
				Arguments.of("party in another role",
						ownedRequest(POLICY_UID, IDENTITY, List.of(party(PROVIDER_PARTY, CUSTOMER))),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("listed party, other caller", ownedRequest(POLICY_UID, OTHER_IDENTITY, parties),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("listed party, anonymous caller", ownedRequest(POLICY_UID, null, parties),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("listed party, other policy", ownedRequest(OTHER_POLICY_UID, IDENTITY, parties),
						denied(DENY_REASON)),
				Arguments.of("no relatedParty", request(Map.of("uid", POLICY_UID), IDENTITY, null, Map.of()),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("no entity", request(POLICY_UID, IDENTITY),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("malformed relatedParty", ownedRequest(POLICY_UID, IDENTITY, PROVIDER_PARTY),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("relatedPartyLookups")
	void answersByRelatedParty(String name, Map<String, Object> request, Map<String, Object> expected)
			throws Exception {
		stub.permitRelatedParty(POLICY_UID, PROVIDER, PROVIDER_PARTY, IDENTITY)
				.permitRelatedParty(OTHER_POLICY_UID, PROVIDER, PROVIDER_PARTY, OTHER_IDENTITY)
				.deny(OTHER_POLICY_UID, IDENTITY, DENY_REASON);

		assertEquals(expected, post(request));
	}

	@Test
	void relatedPartyRuleIsCheckedBeforeIdentityRules() throws Exception {
		stub.deny(POLICY_UID, IDENTITY, DENY_REASON)
				.permitRelatedParty(POLICY_UID, PROVIDER, PROVIDER_PARTY, IDENTITY);

		assertEquals(permitted(), post(ownedRequest(POLICY_UID, IDENTITY, List.of(party(PROVIDER_PARTY, PROVIDER)))));
	}

	private static Map<String, Object> actionRequest(String policyUid, String identity, String action) {
		return Map.of("policy", Map.of("uid", policyUid), "jsonInput", Map.of(
				"subject", Map.of("identity", identity, "claims", Map.of("vc", List.of())),
				"payload", Map.of("action", action)));
	}

	private static Stream<Arguments> actionLookups() {
		return Stream.of(
				Arguments.of("read permitted", actionRequest(POLICY_UID, IDENTITY, READ), permitted()),
				Arguments.of("use denied", actionRequest(POLICY_UID, IDENTITY, USE), denied(DENY_REASON)),
				Arguments.of("other action falls back to the uid rule",
						actionRequest(OTHER_POLICY_UID, IDENTITY, USE), permitted()),
				Arguments.of("no action rule, no uid rule", actionRequest(POLICY_UID, OTHER_IDENTITY, READ),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("actionLookups")
	void answersByAction(String name, Map<String, Object> request, Map<String, Object> expected) throws Exception {
		stub.permit(POLICY_UID, IDENTITY)
				.permit(POLICY_UID, IDENTITY, READ)
				.deny(POLICY_UID, IDENTITY, USE, DENY_REASON)
				.permit(OTHER_POLICY_UID, IDENTITY);

		assertEquals(expected, post(request));
	}

	private static Stream<Arguments> entityLookups() {
		return Stream.of(
				Arguments.of("listed entity", entityRequest(POLICY_UID, IDENTITY, ENTITY_ID), permitted()),
				Arguments.of("other entity", entityRequest(POLICY_UID, IDENTITY, OTHER_ENTITY_ID),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("listed entity, other caller", entityRequest(POLICY_UID, OTHER_IDENTITY, ENTITY_ID),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)),
				Arguments.of("listed entity, other policy", entityRequest(OTHER_POLICY_UID, IDENTITY, ENTITY_ID),
						denied(DENY_REASON)),
				Arguments.of("no entity", request(POLICY_UID, IDENTITY),
						denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("entityLookups")
	void answersByEntityId(String name, Map<String, Object> request, Map<String, Object> expected) throws Exception {
		stub.permitEntity(POLICY_UID, ENTITY_ID, IDENTITY)
				.deny(OTHER_POLICY_UID, IDENTITY, DENY_REASON);

		assertEquals(expected, post(request));
	}

	@Test
	void resetDropsEntityRules() throws Exception {
		stub.permitEntity(POLICY_UID, ENTITY_ID, IDENTITY);
		stub.reset();

		assertEquals(denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON),
				post(entityRequest(POLICY_UID, IDENTITY, ENTITY_ID)));
	}

	private static Stream<Arguments> tokens() {
		return Stream.of(
				Arguments.of("token", TOKEN),
				Arguments.of("no token", null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("tokens")
	void reportsTheLastRecordedToken(String name, String token) throws Exception {
		post(request(Map.of("uid", POLICY_UID), IDENTITY, TOKEN, null));
		post(request(Map.of("uid", POLICY_UID), IDENTITY, token, null));

		assertEquals(token, stub.lastToken());
	}

	@Test
	void noRecordedRequestHasNoToken() {
		assertNull(stub.lastToken());
	}

	@Test
	void defaultAnswerAppliesToUnmatchedRequests() throws Exception {
		stub.defaultAnswer(true);

		assertEquals(permitted(), post(request(POLICY_UID, IDENTITY)));
	}

	private static Stream<Arguments> uidShapes() {
		return Stream.of(
				Arguments.of("expanded IRI with node list",
						Map.of(EXPANDED_UID_KEY, List.of(Map.of(ID_KEY, POLICY_UID))), permitted()),
				Arguments.of("odrl:uid as node", Map.of("odrl:uid", Map.of(ID_KEY, POLICY_UID)), permitted()),
				Arguments.of("odrl:uid as string", Map.of("odrl:uid", POLICY_UID), permitted()),
				Arguments.of("plain uid", Map.of("uid", POLICY_UID), permitted()),
				Arguments.of("top-level @id", Map.of(ID_KEY, POLICY_UID), permitted()),
				Arguments.of("no uid", Map.of("@type", "Policy"),
						denied(StubPolicyDecisionPoint.NO_POLICY_UID_REASON)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("uidShapes")
	void readsThePolicyUidFromEveryShape(String name, Map<String, Object> policy, Map<String, Object> expected)
			throws Exception {
		stub.permit(POLICY_UID, IDENTITY).defaultAnswer(true);

		assertEquals(expected, post(request(policy, IDENTITY)));
	}

	@Test
	void countsAndRecordsRequests() throws Exception {
		Map<String, Object> first = request(POLICY_UID, IDENTITY);
		Map<String, Object> second = request(OTHER_POLICY_UID, null);

		post(first);
		post(second);

		assertEquals(2, stub.requestCount());
		assertEquals(List.of(first, second), stub.requests());
	}

	@Test
	void countsRequestsPerPolicyAndIdentity() throws Exception {
		post(request(POLICY_UID, IDENTITY));
		post(request(POLICY_UID, IDENTITY));
		post(request(POLICY_UID, OTHER_IDENTITY));
		post(request(POLICY_UID, null));

		assertEquals(2, stub.requestCount(POLICY_UID, IDENTITY));
		assertEquals(1, stub.requestCount(POLICY_UID, OTHER_IDENTITY));
		assertEquals(1, stub.requestCount(POLICY_UID, null));
		assertEquals(0, stub.requestCount(OTHER_POLICY_UID, IDENTITY));
	}

	@Test
	void reportsTheForwardedEntitiesPerPolicyAndIdentity() throws Exception {
		post(entityRequest(POLICY_UID, IDENTITY, ENTITY_ID));
		post(entityRequest(POLICY_UID, OTHER_IDENTITY, OTHER_ENTITY_ID));
		post(entityRequest(OTHER_POLICY_UID, IDENTITY, OTHER_ENTITY_ID));
		post(entityRequest(POLICY_UID, IDENTITY, OTHER_ENTITY_ID));

		assertEquals(List.of(ENTITY_ID, OTHER_ENTITY_ID), stub.forwardedEntityIds(POLICY_UID, IDENTITY));
		assertEquals(List.of(), stub.forwardedEntityIds(OTHER_POLICY_UID, OTHER_IDENTITY));
	}

	@Test
	void resetDropsRulesAndRequests() throws Exception {
		stub.permit(POLICY_UID, IDENTITY).defaultAnswer(true)
				.permitRelatedParty(OTHER_POLICY_UID, PROVIDER, PROVIDER_PARTY, IDENTITY);
		post(request(POLICY_UID, IDENTITY));

		stub.reset();

		assertEquals(0, stub.requestCount());
		assertEquals(List.of(), stub.requests());
		assertEquals(denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON), post(request(POLICY_UID, IDENTITY)));
		assertEquals(denied(StubPolicyDecisionPoint.DEFAULT_DENY_REASON),
				post(ownedRequest(OTHER_POLICY_UID, IDENTITY, List.of(party(PROVIDER_PARTY, PROVIDER)))));
	}
}
