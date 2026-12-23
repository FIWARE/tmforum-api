package org.fiware.tmforum.productordering;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.wistefan.mapping.UnmappedProperty;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessAuditReason;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyTestEnvironment;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.LoggingAccessAuditSink;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.StorageTags;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.CategoryRef;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingRef;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.productordering.domain.ProductOrder;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-16 on {@code POST /productOrder}: every referenced offering's top-level access policy is decided at action
 * {@code use} against the order being created; a denial answers 403 and writes nothing. Reference validation reads the
 * offering through the {@code read} gate first, so one the caller may not read answers 400 like an unknown id and its
 * policy is never asked at {@code use}. The offering renders for the PDP through the views of
 * product-shared-models, since this module has none of its own.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productordering"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
// only a ref whose href names this host is external; the refs of every other test carry no href
@Property(name = "references.external-hosts", value = AccessPolicyOrderingIT.EXTERNAL_HOST)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyOrderingIT extends AbstractApiIT implements TestPropertyProvider {

	static final String EXTERNAL_HOST = "external-tmf.example.org";
	private static final String EXTERNAL_OFFERING_BASE_URL =
			"https://" + EXTERNAL_HOST + "/tmf-api/productCatalog/v4/productOffering/";

	private static final String PRODUCT_ORDER_PATH = "/productOrder";
	private static final String UC1_TERM_FIXTURE = "/access-policy/uc1-product-offering-term.json";
	private static final String ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	private static final String CONTRACT_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/contract";
	private static final String FIXTURE_CONTRACT_POLICY = "contractPolicy";
	private static final String ACCESS_POLICY_SCHEMA_LOCATION = "http://localhost:3000/schemas/tmf-access-policy.json";
	// admits both accessPolicy and contractPolicy on a term
	private static final String TERM_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/product-offering-term-policy-schema.json";
	private static final String IGNORED_POLICY_UID = "urn:policy:ap-24:ignored-contract-policy";
	private static final String CONTAINER_POLICY_UID = "urn:policy:ap-24:container";
	private static final String DSPACE_POLICY_UID = "urn:policy:ap-24:dspace-scope-pass-through";
	private static final String DSPACE_POLICY_FIXTURE = "/access-policy/dspace-scope-policy.json";
	/** Not an object, so the category's policy is unreadable. */
	private static final String NOT_A_POLICY = "not a policy";
	/** One category more than the 8 composition levels the resolver walks. */
	private static final int TOO_DEEP_CHAIN = 9;
	private static final String CONTAINER_NAME = "AP-24 container";
	private static final String PERMISSION = "permission";
	private static final String PROHIBITION = "prohibition";
	private static final int AUDITED_ACTIONS = 2;
	private static final Duration AUDIT_TIMEOUT = Duration.ofSeconds(10);
	private static final Duration AUDIT_POLL_INTERVAL = Duration.ofMillis(50);
	private static final String ODRL_UID = "odrl:uid";
	private static final String CONSTRAINT = "constraint";
	private static final String LEFT_OPERAND = "leftOperand";
	private static final String OPERATOR = "operator";
	private static final String RIGHT_OPERAND = "rightOperand";
	private static final String EQ = "eq";
	private static final String OWNER_OPERAND = "tmf:relatedParty";
	private static final String IDENTITY = "did:web:a.example.org";
	private static final String TOKEN = AccessPolicyTestEnvironment.token(IDENTITY);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String READ_ACTION = "read";
	private static final String USE_ACTION = "use";
	private static final int PDP_FAILURE_STATUS = 500;
	private static final int ONE_CATALOG_DECISION = 1;

	// the 400 names the offering and the order's generated id, so bodies are compared with both replaced
	private static final String OFFERING_PLACEHOLDER = "<offering>";
	private static final String ORDER_PLACEHOLDER = "<order>";
	private static final Pattern ORDER_ID = Pattern.compile(
			Pattern.quote("urn:ngsi-ld:" + ProductOrder.TYPE_PRODUCT_ORDER + ":") + "[^\\s\"]+");

	private static final String OFFERING_NAME = "AP-16 offering";
	private static final String ITEM_ID = "1";
	private static final String NESTED_ITEM_ID = "1.1";
	private static final String ADDED_ITEM_ID = "2";
	private static final int STORED_ITEMS = 1;
	private static final String ADD_ACTION = "add";
	private static final String ID = "id";
	private static final String HREF = "href";
	private static final String ACTION = "action";
	private static final String PRODUCT = "product";
	private static final String PRODUCT_OFFERING = "productOffering";
	private static final String PRODUCT_ORDER_ITEM = "productOrderItem";
	private static final String MESSAGE = "message";
	private static final String POLICY = "policy";
	private static final String JSON_INPUT = "jsonInput";
	private static final String PAYLOAD = "payload";
	private static final String SCOPE = "scope";
	private static final String RESOURCE = "resource";
	private static final String TYPE = "type";
	private static final String ENTITY = "entity";

	// ticket 221: use rules decided against the offering
	private static final String CLAIM_POLICY_UID = "urn:policy:ticket-221:claim";
	private static final String OWNER_POLICY_UID = "urn:policy:ticket-221:owner";
	private static final String TARGET_POLICY_UID = "urn:policy:ticket-221:target";
	private static final int USE_PERMISSION_INDEX = 1;
	private static final String PAP_LEFT_OPERAND = "ovc:leftOperand";
	private static final String PAP_OPERATOR = "odrl:operator";
	private static final String PAP_RIGHT_OPERAND = "odrl:rightOperand";
	private static final String CLAIM_OPERAND = "$.credentialSubject.country";
	private static final String IS_ANY_OF = "odrl:isAnyOf";
	private static final List<String> ADMITTED_COUNTRIES = List.of("DE", "AT", "CH");
	private static final String ODRL_TARGET = "odrl:target";
	private static final String ADMITTED_IDENTITY = "did:web:admitted.example.org";
	private static final String OTHER_IDENTITY = "did:web:other.example.org";
	private static final String CALLER_PARTY_ID = "urn:ngsi-ld:organization:ticket-221-caller";
	// external, so the caller's party need not be stored to pass reference validation
	private static final String EXTERNAL_PARTY_URL =
			"https://" + EXTERNAL_HOST + "/tmf-api/party/v4/organization/" + CALLER_PARTY_ID;
	private static final String OWNER_ROLE = "Owner";
	private static final String ORGANIZATION = "Organization";
	private static final String REFERRED_TYPE = "@referredType";
	private static final String ROLE = "role";
	private static final String RELATED_PARTY = "relatedParty";
	private static final String GRANTS_NO_USE = "does not grant use";
	private static final String UNEVALUABLE_FOR_USE = "cannot be evaluated for use";

	private AccessPolicyTestEnvironment environment;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private CacheManager<Object> cacheManager;
	@Inject
	private EntityRepository entityRepository;
	@Inject
	private TestEntityCleaner testEntityCleaner;
	@Inject
	private AccessPolicyProperties properties;

	public AccessPolicyOrderingIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return ProductOrder.TYPE_PRODUCT_ORDER;
	}

	@Override
	public Map<String, String> getProperties() {
		environment = AccessPolicyTestEnvironment.start();
		return environment.properties();
	}

	@AfterAll
	public void stopEnvironment() {
		environment.close();
	}

	/** No verdict cached by an earlier test, so every test counts its own PDP calls. */
	@BeforeEach
	public void resetDecisions() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		pdp().reset();
	}

	@AfterEach
	public void deleteOfferings() {
		properties.setLegacyBindings(AccessPolicyProperties.DEFAULT_LEGACY_BINDINGS);
		properties.getPdp().setMatchesAction(true);
		properties.getAudit().setEnabled(false);
		testEntityCleaner.deleteAll(String.join(",", ProductOffering.TYPE_PRODUCT_OFFERING, Category.TYPE_CATEGORY,
				Catalog.TYPE_CATALOG));
	}

	static Stream<Arguments> verdicts() {
		return Stream.of(
				Arguments.of(true, false, HttpStatus.FORBIDDEN),
				Arguments.of(true, true, HttpStatus.CREATED),
				Arguments.of(false, false, HttpStatus.BAD_REQUEST),
				Arguments.of(false, true, HttpStatus.BAD_REQUEST));
	}

	@ParameterizedTest(name = "catalog permits: {0}, contract permits: {1} -> {2}")
	@MethodSource("verdicts")
	public void decidesTheContractPolicyAgainstTheOffering(boolean catalogPermits, boolean contractPermits,
			HttpStatus expected) {
		rule(ACCESS_POLICY_UID, catalogPermits);
		contractRule(contractPermits);
		String offeringId = createOffering();
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		assertEquals(ONE_CATALOG_DECISION, pdp().requestCount(ACCESS_POLICY_UID, IDENTITY),
				"Catalog is evaluated once per policy and subject.");
		if (!catalogPermits) {
			assertAnsweredLikeAnUnknownOffering(response, offeringId, id -> postOrder(orderReferencing(id)));
			assertEquals(ordersBefore, orderCount(), "An order for a hidden offering must not be written.");
			return;
		}
		Map<String, Object> request = contractRequest();
		Map<String, Object> payload = map(map(request.get(JSON_INPUT)).get(PAYLOAD));
		assertFalse(payload.containsKey(SCOPE), "No request scope is configured, so none may be sent.");
		assertEquals(USE_ACTION, payload.get(ACTION));
		Map<String, Object> resource = map(payload.get(RESOURCE));
		assertEquals(ProductOffering.TYPE_PRODUCT_OFFERING, resource.get(TYPE));
		assertEquals(offeringId, resource.get(ID), "The resource must be the offering, never the order.");
		assertEquals(offeringId, map(resource.get(ENTITY)).get(ID), "The PDP must see the rendered offering.");
		if (expected == HttpStatus.CREATED) {
			assertEquals(ordersBefore + 1, orderCount());
		} else {
			assertDeniedWithoutWrite(response, offeringId, ordersBefore);
		}
	}

	@Test
	public void deniesAnOfferingOfANestedItem() {
		rule(ACCESS_POLICY_UID, true);
		contractRule(false);
		String offeringId = createOffering();
		int ordersBefore = orderCount();
		ObjectNode nested = item(NESTED_ITEM_ID);
		nested.putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode order = JsonNodeFactory.instance.objectNode();
		order.putArray(PRODUCT_ORDER_ITEM).add(item(ITEM_ID).set(PRODUCT_ORDER_ITEM,
				JsonNodeFactory.instance.arrayNode().add(nested)));

		assertDeniedWithoutWrite(postOrder(order), offeringId, ordersBefore);
	}

	@Test
	public void deniesAnOfferingNamedInlineOnTheProduct() {
		rule(ACCESS_POLICY_UID, true);
		contractRule(false);
		String offeringId = createOffering();
		int ordersBefore = orderCount();
		ObjectNode item = item(ITEM_ID);
		item.putObject(PRODUCT).putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode order = JsonNodeFactory.instance.objectNode();
		order.putArray(PRODUCT_ORDER_ITEM).add(item);

		assertDeniedWithoutWrite(postOrder(order), offeringId, ordersBefore);
		assertEquals(1, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION),
				"The inline offering's contract policy must be decided.");
	}

	@ParameterizedTest(name = "adds an offering: {0}, catalog permits: {1}, contract permits: {2} -> {3}")
	@MethodSource("patchVerdicts")
	public void decidesOnlyTheOfferingsAPatchAdds(boolean addsOffering, boolean catalogPermits,
			boolean contractPermits, HttpStatus expected) {
		rule(ACCESS_POLICY_UID, true);
		contractRule(true);
		// the resent offering carries no access policy, so only the added one can be hidden at catalog and the 400
		// names it alone
		String offeringId = createOffering(false);
		HttpResponse<String> created = postOrder(orderReferencing(offeringId));
		assertEquals(HttpStatus.CREATED, created.getStatus(), created.body());
		String orderId = body(created).get(ID).asString();
		String addedOfferingId = addsOffering ? createOffering() : offeringId;
		resetDecisions();
		rule(ACCESS_POLICY_UID, catalogPermits);
		contractRule(contractPermits);
		Function<String, HttpResponse<String>> sendPatch = added -> exchange(HttpRequest.PATCH(
				PRODUCT_ORDER_PATH + "/" + orderId, patchAdding(offeringId, added).toString()).bearerAuth(TOKEN));

		HttpResponse<String> response = sendPatch.apply(addedOfferingId);

		assertEquals(expected, response.getStatus(), response.body());
		HttpResponse<String> stored = exchange(HttpRequest.GET(PRODUCT_ORDER_PATH + "/" + orderId).bearerAuth(TOKEN));
		// a rejected patch is counted, a written one is checked by id: Orion-LD merges a written item array instead of
		// replacing it
		if (expected != HttpStatus.OK) {
			assertEquals(STORED_ITEMS, body(stored).get(PRODUCT_ORDER_ITEM).size(), "A denied patch must not be written.");
		} else {
			assertTrue(itemIds(body(stored)).contains(ADDED_ITEM_ID), "A permitted patch must be written.");
		}
		if (!addsOffering) {
			assertEquals(0, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION),
					"An offering already on the order must not be decided again.");
			return;
		}
		if (!catalogPermits) {
			// counted inside the patch lambda, which shows the request reached the reference port's decorator there
			assertTrue(pdp().requestCount(ACCESS_POLICY_UID, IDENTITY) >= ONE_CATALOG_DECISION,
					"The patch must evaluate catalog for the offerings it references.");
			assertAnsweredLikeAnUnknownOffering(response, addedOfferingId, sendPatch);
			return;
		}
		Map<String, Object> resource = map(map(map(contractRequest().get(JSON_INPUT)).get(PAYLOAD)).get(RESOURCE));
		assertEquals(ProductOffering.TYPE_PRODUCT_OFFERING, resource.get(TYPE));
		assertEquals(addedOfferingId, resource.get(ID), "The resource must be the added offering, never the order.");
	}

	static Stream<Arguments> patchVerdicts() {
		return Stream.of(
				Arguments.of(true, true, false, HttpStatus.FORBIDDEN),
				Arguments.of(true, true, true, HttpStatus.OK),
				Arguments.of(false, true, false, HttpStatus.OK),
				Arguments.of(true, false, false, HttpStatus.BAD_REQUEST),
				Arguments.of(true, false, true, HttpStatus.BAD_REQUEST));
	}

	@Test
	public void rejectsAnUnknownOfferingBeforeThePdp() {
		String unknownOffering = new ProductOffering(UUID.randomUUID().toString()).getId().toString();

		HttpResponse<String> response = postOrder(orderReferencing(unknownOffering));

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), response.body());
		assertEquals(0, pdp().requestCount(), "Referential integrity must answer before the PDP is asked.");
	}

	static Stream<Arguments> pdpFailures() {
		return Stream.of(
				// the contract check answers 503 without a verdict
				Arguments.of(CONTRACT_POLICY_UID, USE_ACTION, HttpStatus.SERVICE_UNAVAILABLE),
				// a failing catalog decision hides the offering, which then answers like an unknown id
				Arguments.of(ACCESS_POLICY_UID, READ_ACTION, HttpStatus.BAD_REQUEST));
	}

	@ParameterizedTest(name = "PDP fails on {0} at {1} -> {2}")
	@MethodSource("pdpFailures")
	public void answersWhenThePdpFails(String failingPolicyUid, String failingAction, HttpStatus expected) {
		rule(ACCESS_POLICY_UID, true);
		contractRule(true);
		pdp().failWith(failingPolicyUid, failingAction, PDP_FAILURE_STATUS);
		String offeringId = createOffering();
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		assertEquals(ordersBefore, orderCount(), "Nothing may be written without a verdict.");
	}

	static Stream<Arguments> externalHrefVerdicts() {
		return Stream.of(
				Arguments.of(false, false, false, HttpStatus.BAD_REQUEST),
				Arguments.of(true, false, false, HttpStatus.FORBIDDEN),
				Arguments.of(true, true, false, HttpStatus.CREATED),
				Arguments.of(true, true, true, HttpStatus.BAD_REQUEST));
	}

	// a governed id is validated as local under any href, so an external one neither hides nor skips anything (AP-9)
	@ParameterizedTest(name = "catalog permits: {0}, contract permits: {1}, catalog fails: {2} -> {3}")
	@MethodSource("externalHrefVerdicts")
	public void anExternalHrefSkipsNoCheck(boolean catalogPermits, boolean contractPermits, boolean catalogFails,
			HttpStatus expected) {
		rule(ACCESS_POLICY_UID, catalogPermits);
		contractRule(contractPermits);
		if (catalogFails) {
			pdp().failWith(ACCESS_POLICY_UID, PDP_FAILURE_STATUS);
		}
		String offeringId = createOffering();
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderUnderExternalHref(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		if (expected == HttpStatus.CREATED) {
			assertEquals(ordersBefore + 1, orderCount(), "The order must be written.");
			return;
		}
		assertEquals(ordersBefore, orderCount(), "Nothing may be written.");
		if (expected == HttpStatus.FORBIDDEN) {
			assertDeniedWithoutWrite(response, offeringId, ordersBefore);
		} else if (!catalogFails) {
			assertAnsweredLikeAnUnknownOffering(response, offeringId, id -> postOrder(orderUnderExternalHref(id)));
		}
	}

	/** UC-2 as one top-level policy: both subjects see the offering, only the member may order it. */
	@ParameterizedTest(name = "{0}")
	@EnumSource(Member.class)
	public void onePolicyLetsEveryoneSeeButOnlyMembersOrder(Member member) {
		pdp().permit(CONTRACT_POLICY_UID, member.identity, READ_ACTION);
		if (member.mayUse) {
			pdp().permit(CONTRACT_POLICY_UID, member.identity, USE_ACTION);
		} else {
			pdp().deny(CONTRACT_POLICY_UID, member.identity, USE_ACTION, STUB_DENY_REASON);
		}
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering, contractPolicy()));
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId), member.token);

		assertEquals(member.orderStatus, response.getStatus(), response.body());
		assertEquals(1, pdp().requestCount(CONTRACT_POLICY_UID, member.identity, READ_ACTION),
				"The offering must be read through its policy at read.");
		assertEquals(ordersBefore + (member.mayUse ? 1 : 0), orderCount());
	}

	/** A term's contractPolicy is no binding any more, so even a denying one is never sent. */
	@Test
	public void aTermContractPolicyDecidesNothing() {
		contractRule(true);
		pdp().deny(IGNORED_POLICY_UID, IDENTITY, STUB_DENY_REASON);
		ObjectNode denying = denying(contractPolicy(), IGNORED_POLICY_UID);
		String offeringId = storeOffering(offering -> {
			offering.setProductOfferingTerm(List.of(term(FIXTURE_CONTRACT_POLICY, denying)));
			return withTopLevelPolicy(offering, contractPolicy());
		});

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		assertEquals(0, pdp().requestCount(IGNORED_POLICY_UID, IDENTITY), "A contractPolicy must never reach the PDP.");
	}

	static Stream<Arguments> legacyBindings() {
		return Stream.of(
				Arguments.of(true, true, HttpStatus.CREATED),
				Arguments.of(true, false, HttpStatus.BAD_REQUEST),
				Arguments.of(false, true, HttpStatus.CREATED),
				Arguments.of(false, false, HttpStatus.CREATED));
	}

	/** A term's accessPolicy is a visibility policy: it hides at read and never decides use; switched off, nothing. */
	@ParameterizedTest(name = "legacy-bindings: {0}, legacy read permits: {1} -> {2}")
	@MethodSource("legacyBindings")
	public void aLegacyTermPolicyGovernsReadsButNotOrders(boolean legacyBindings, boolean legacyReadPermits,
			HttpStatus expected) {
		contractRule(true);
		if (legacyReadPermits) {
			pdp().permit(ACCESS_POLICY_UID, IDENTITY, READ_ACTION);
		} else {
			pdp().deny(ACCESS_POLICY_UID, IDENTITY, READ_ACTION, STUB_DENY_REASON);
		}
		pdp().deny(ACCESS_POLICY_UID, IDENTITY, USE_ACTION, STUB_DENY_REASON);
		String offeringId = createOffering();
		properties.setLegacyBindings(legacyBindings);

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		assertEquals(0, pdp().requestCount(ACCESS_POLICY_UID, IDENTITY, USE_ACTION),
				"A legacy binding must never decide use.");
		assertEquals(legacyBindings, pdp().requestCount(ACCESS_POLICY_UID, IDENTITY, READ_ACTION) > 0,
				"A legacy binding is read at read only while legacy-bindings is on.");
	}

	/**
	 * {@code dspace:scope} is plain ODRL content now: forwarded verbatim at both actions, never unreadable. Not on
	 * Scorpio, which compacts a single-element array - here the target's {@code refinement} - to an object while
	 * storing, so the body read back differs from the request before the policy layer ever sees it. The same
	 * compaction is pinned as a lossy outcome in {@code ProductOfferingPolicyRoundTripIT}.
	 */
	@Tag(StorageTags.NOT_ON_SCORPIO)
	@Test
	public void aDspaceScopeReachesThePdpUnchanged() throws Exception {
		pdp().permit(DSPACE_POLICY_UID, IDENTITY);
		ObjectNode policy = (ObjectNode) fixture(DSPACE_POLICY_FIXTURE);
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering, policy));
		properties.getAudit().setEnabled(true);

		List<String> audited = auditLogged(offeringId, () -> {
			HttpResponse<String> response = postOrder(orderReferencing(offeringId));
			assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		});

		for (String action : List.of(READ_ACTION, USE_ACTION)) {
			List<JsonNode> sent = pdp().requests().stream()
					.filter(request -> DSPACE_POLICY_UID.equals(map(request.get(POLICY)).get(ODRL_UID)))
					.filter(request -> action.equals(StubPolicyDecisionPoint.action(request)))
					.map(request -> (JsonNode) jsonMapper.valueToTree(request.get(POLICY)))
					.toList();
			assertFalse(sent.isEmpty(), "The policy must be decided at " + action);
			sent.forEach(body -> assertEquals(policy, body, "The policy must reach the PDP unchanged at " + action));
		}
		assertTrue(audited.stream().noneMatch(line -> line.contains(AccessAuditReason.POLICY_UNREADABLE.name())),
				"No decision may be audited as unreadable: " + audited);
	}

	/**
	 * A rule that may constrain the resource no longer refuses the order: at use the PDP decides it against the
	 * provider's offering, which the caller cannot write.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(ResourceSideReadRule.class)
	public void aResourceSideRuleIsDecidedAgainstTheOffering(ResourceSideReadRule rule) {
		pdp().permit(DSPACE_POLICY_UID, IDENTITY);
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering, rule.policy()));
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		assertEquals(ordersBefore + 1, orderCount());
		assertEquals(1, pdp().requestCount(DSPACE_POLICY_UID, IDENTITY, USE_ACTION),
				"The policy must be asked at use, not refused before the PDP.");
	}

	/** A read rule the use check may see as resource-side; both bodies carry an unconstrained use permission. */
	enum ResourceSideReadRule {
		DSPACE_SCOPE_TARGET_REFINEMENT,
		UC7_OWNER_CLAUSE;

		ObjectNode policy() {
			ObjectNode policy = ((ObjectNode) fixture(DSPACE_POLICY_FIXTURE)).deepCopy();
			if (this == UC7_OWNER_CLAUSE) {
				ObjectNode ownerClause = JsonNodeFactory.instance.objectNode();
				ownerClause.put(LEFT_OPERAND, OWNER_OPERAND).put(OPERATOR, EQ).put(RIGHT_OPERAND, IDENTITY);
				((ArrayNode) policy.get(PERMISSION)).set(0, JsonNodeFactory.instance.objectNode()
						.put(ACTION, READ_ACTION).set(CONSTRAINT, ownerClause));
			}
			return policy;
		}
	}

	/**
	 * Ticket 221, criterion 1: a use rule on a credential claim reaches the PDP, whose answer alone admits or refuses,
	 * and the PDP sees the offering, not the order.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(ClaimHolder.class)
	public void aClaimRuleIsDecidedByThePdpAgainstTheOffering(ClaimHolder holder) {
		pdp().permit(CLAIM_POLICY_UID, holder.identity, READ_ACTION);
		if (holder.admitted) {
			// stands in for odrl-pap evaluating the claim
			pdp().permit(CLAIM_POLICY_UID, holder.identity, USE_ACTION);
		}
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering, usePolicy(CLAIM_POLICY_UID,
				constrainedBy(JsonNodeFactory.instance.objectNode().put(PAP_LEFT_OPERAND, CLAIM_OPERAND)
						.put(PAP_OPERATOR, IS_ANY_OF)
						.set(PAP_RIGHT_OPERAND, jsonMapper.valueToTree(ADMITTED_COUNTRIES))))));
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId), holder.token);

		if (holder.admitted) {
			assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		} else {
			assertUseDenied(response, offeringId, CLAIM_POLICY_UID);
		}
		assertEquals(ordersBefore + (holder.admitted ? 1 : 0), orderCount());
		assertEquals(1, pdp().requestCount(CLAIM_POLICY_UID, holder.identity, USE_ACTION),
				"The claim rule must be asked at use.");
		Map<String, Object> resource = map(map(map(useRequest(CLAIM_POLICY_UID).get(JSON_INPUT)).get(PAYLOAD))
				.get(RESOURCE));
		assertEquals(ProductOffering.TYPE_PRODUCT_OFFERING, resource.get(TYPE));
		assertEquals(offeringId, resource.get(ID), "The resource must be the offering, never the order.");
		assertFalse(map(resource.get(ENTITY)).containsKey(PRODUCT_ORDER_ITEM),
				"The PDP must see the rendered offering, not the order: " + resource.get(ENTITY));
	}

	/** A subject of the claim rule: both may read, only the admitted one holds the claim. */
	enum ClaimHolder {
		ADMITTED(ADMITTED_IDENTITY, true),
		OTHER(OTHER_IDENTITY, false);

		private final String identity;
		private final String token;
		private final boolean admitted;

		ClaimHolder(String identity, boolean admitted) {
			this.identity = identity;
			this.token = AccessPolicyTestEnvironment.token(identity);
			this.admitted = admitted;
		}
	}

	/**
	 * Ticket 221, criterion 2: the stub would admit the caller on what it wrote into the order, but the PDP only ever
	 * sees the provider's offering, so the use rule stays unmet.
	 */
	@ParameterizedTest(name = "{0}")
	@EnumSource(SelfGrant.class)
	public void aResourceSideRuleCannotBeSelfGranted(SelfGrant selfGrant) {
		String offeringId = switch (selfGrant) {
			case OWNER_CLAUSE -> postOrderOwnedByTheCaller();
			case TARGET -> patchOrderWithAnOfferingTargetingIt();
		};

		assertEquals(1, pdp().requestCount(selfGrant.policyUid, IDENTITY, USE_ACTION),
				"The resource-side rule must be asked at use.");
		assertEquals(Set.of(offeringId), Set.copyOf(pdp().forwardedEntityIds(selfGrant.policyUid, IDENTITY)),
				"The PDP must only see the offering, never the order.");
	}

	/** A resource-side use rule the caller tries to satisfy through the order. */
	enum SelfGrant {
		/** The caller names itself as the order's relatedParty. */
		OWNER_CLAUSE(OWNER_POLICY_UID),
		/** The use rule's {@code odrl:target} is the caller's stored order. */
		TARGET(TARGET_POLICY_UID);

		private final String policyUid;

		SelfGrant(String policyUid) {
			this.policyUid = policyUid;
		}
	}

	/** The control for {@link #aResourceSideRuleCannotBeSelfGranted}: a target rule naming the offering admits. */
	@Test
	public void aResourceSideRuleMetByTheOfferingAdmits() {
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering,
				usePolicy(TARGET_POLICY_UID, targeting(offering.getId().toString()))));
		pdp().permit(TARGET_POLICY_UID, IDENTITY, READ_ACTION)
				.permitEntity(TARGET_POLICY_UID, offeringId, IDENTITY);
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		assertEquals(ordersBefore + 1, orderCount());
		assertEquals(1, pdp().requestCount(TARGET_POLICY_UID, IDENTITY, USE_ACTION),
				"The target rule must be asked at use.");
	}

	/** POSTs an order naming the caller as owner under an owner-clause offering; returns the offering's id. */
	private String postOrderOwnedByTheCaller() {
		pdp().permit(OWNER_POLICY_UID, IDENTITY, READ_ACTION)
				.permitRelatedParty(OWNER_POLICY_UID, OWNER_ROLE, CALLER_PARTY_ID, IDENTITY);
		String offeringId = storeOffering(offering -> withTopLevelPolicy(offering, usePolicy(OWNER_POLICY_UID,
				constrainedBy(JsonNodeFactory.instance.objectNode().put(LEFT_OPERAND, OWNER_OPERAND)
						.put(OPERATOR, EQ).put(RIGHT_OPERAND, CALLER_PARTY_ID)))));
		int ordersBefore = orderCount();
		ObjectNode order = orderReferencing(offeringId);
		order.putArray(RELATED_PARTY).addObject().put(ID, CALLER_PARTY_ID).put(HREF, EXTERNAL_PARTY_URL)
				.put(ROLE, OWNER_ROLE).put(REFERRED_TYPE, ORGANIZATION);

		assertUseDenied(postOrder(order), offeringId, OWNER_POLICY_UID);
		assertEquals(ordersBefore, orderCount(), "A denied order must not be written.");
		return offeringId;
	}

	/**
	 * Stores an order, then PATCHes in an offering whose use rule targets that order; returns the added offering's id.
	 * The order's id is server-generated, so only a stored order can be targeted.
	 */
	private String patchOrderWithAnOfferingTargetingIt() {
		contractRule(true);
		String storedOfferingId = createOffering(false);
		HttpResponse<String> created = postOrder(orderReferencing(storedOfferingId));
		assertEquals(HttpStatus.CREATED, created.getStatus(), created.body());
		String orderId = body(created).get(ID).asString();
		String addedOfferingId = storeOffering(offering -> withTopLevelPolicy(offering,
				usePolicy(TARGET_POLICY_UID, targeting(orderId))));
		resetDecisions();
		pdp().permit(CONTRACT_POLICY_UID, IDENTITY, READ_ACTION)
				.permit(TARGET_POLICY_UID, IDENTITY, READ_ACTION)
				.permitEntity(TARGET_POLICY_UID, orderId, IDENTITY);

		HttpResponse<String> response = exchange(HttpRequest.PATCH(PRODUCT_ORDER_PATH + "/" + orderId,
				patchAdding(storedOfferingId, addedOfferingId).toString()).bearerAuth(TOKEN));

		assertUseDenied(response, addedOfferingId, TARGET_POLICY_UID);
		HttpResponse<String> stored = exchange(HttpRequest.GET(PRODUCT_ORDER_PATH + "/" + orderId).bearerAuth(TOKEN));
		assertEquals(STORED_ITEMS, body(stored).get(PRODUCT_ORDER_ITEM).size(), "A denied patch must not be written.");
		return addedOfferingId;
	}

	static Stream<Arguments> containersWithoutAUsePermission() {
		return Stream.of(ContainerPath.values())
				.flatMap(path -> Stream.of(true, false).map(withUseRule -> Arguments.of(path, withUseRule)));
	}

	/**
	 * A container is not asked at use, whichever link reaches it: its policy lets S read the offering and grants S no
	 * use, yet the offering's own policy alone decides the order.
	 */
	@ParameterizedTest(name = "{0}, denying use rule: {1}")
	@MethodSource("containersWithoutAUsePermission")
	public void aContainerIsNotAskedAtUse(ContainerPath path, boolean withUseRule) {
		contractRule(true);
		pdp().permit(CONTAINER_POLICY_UID, IDENTITY, READ_ACTION)
				.deny(CONTAINER_POLICY_UID, IDENTITY, USE_ACTION, STUB_DENY_REASON);
		String offeringId = path.store(this, containerPolicy(withUseRule));
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(HttpStatus.CREATED, response.getStatus(), response.body());
		assertEquals(ordersBefore + 1, orderCount());
		assertTrue(pdp().requestCount(CONTAINER_POLICY_UID, IDENTITY, READ_ACTION) > 0,
				"The container must gate the read of the offering.");
		assertEquals(0, pdp().requestCount(CONTAINER_POLICY_UID, IDENTITY, USE_ACTION),
				"The container must not be asked at use.");
	}

	/** A container hiding the offering at read still refuses the order, through the read gate. */
	@ParameterizedTest(name = "{0}")
	@EnumSource(ContainerPath.class)
	public void aContainerHidingTheOfferingStillRefusesTheOrder(ContainerPath path) {
		contractRule(true);
		pdp().deny(CONTAINER_POLICY_UID, IDENTITY, READ_ACTION, STUB_DENY_REASON);
		String offeringId = path.store(this, containerPolicy(false));
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertAnsweredLikeAnUnknownOffering(response, offeringId, id -> postOrder(orderReferencing(id)));
		assertEquals(ordersBefore, orderCount(), "An order for a hidden offering must not be written.");
	}

	/** Unreadable and too-deep categories fail closed at read and so refuse the order; a missing one restricts nothing. */
	@ParameterizedTest(name = "{0}")
	@EnumSource(CategoryState.class)
	public void aBrokenCategoryActsThroughTheReadGate(CategoryState state) {
		contractRule(true);
		String category = switch (state) {
			case UNREADABLE -> storeCategory(unreadable -> unreadable.addAdditionalProperties(
					PolicyValues.ACCESS_POLICY, NOT_A_POLICY));
			case TOO_DEEP -> categoryChain(TOO_DEEP_CHAIN);
			case MISSING -> new Category(UUID.randomUUID().toString()).getId().toString();
		};
		String offeringId = storeOffering(offering -> {
			offering.setCategory(List.of(new CategoryRef(category)));
			return withTopLevelPolicy(offering, contractPolicy());
		});
		int ordersBefore = orderCount();

		HttpResponse<String> response = postOrder(orderReferencing(offeringId));

		assertEquals(state.orderStatus, response.getStatus(), response.body());
		assertEquals(ordersBefore + (state.orderStatus == HttpStatus.CREATED ? 1 : 0), orderCount());
	}

	/** The three links over which a container reaches an offering. */
	enum ContainerPath {
		/** A catalog listing a policy-less category that lists the offering. */
		CATALOG {
			@Override
			String store(AccessPolicyOrderingIT it, ObjectNode policy) {
				String offering = it.storeOffering(o -> it.withTopLevelPolicy(o, it.contractPolicy()));
				String category = it.storeCategory(c -> c.setProductOffering(List.of(new ProductOfferingRef(offering))));
				Catalog catalog = new Catalog(UUID.randomUUID().toString());
				catalog.setName(CONTAINER_NAME);
				catalog.setCategory(List.of(new CategoryRef(category)));
				catalog.addAdditionalProperties(PolicyValues.ACCESS_POLICY, it.asMap(policy));
				it.entityRepository.createDomainEntity(catalog).block();
				return offering;
			}
		},
		/** A category in the offering's own category list. */
		CATEGORY {
			@Override
			String store(AccessPolicyOrderingIT it, ObjectNode policy) {
				String category = it.storeCategory(c -> c.addAdditionalProperties(PolicyValues.ACCESS_POLICY,
						it.asMap(policy)));
				return it.storeOfferingIn(category);
			}
		},
		/** The parent of a policy-less category in the offering's category list. */
		PARENT_CATEGORY {
			@Override
			String store(AccessPolicyOrderingIT it, ObjectNode policy) {
				String parent = it.storeCategory(c -> c.addAdditionalProperties(PolicyValues.ACCESS_POLICY,
						it.asMap(policy)));
				String child = it.storeCategory(c -> c.setParentId(new CategoryRef(parent)));
				return it.storeOfferingIn(child);
			}
		};

		/** Stores the offering and its container carrying {@code policy}; returns the offering's id. */
		abstract String store(AccessPolicyOrderingIT it, ObjectNode policy);
	}

	/** A category the offering lists that resolution cannot use, and the order's answer. */
	enum CategoryState {
		UNREADABLE(HttpStatus.BAD_REQUEST),
		TOO_DEEP(HttpStatus.BAD_REQUEST),
		MISSING(HttpStatus.CREATED);

		private final HttpStatus orderStatus;

		CategoryState(HttpStatus orderStatus) {
			this.orderStatus = orderStatus;
		}
	}

	/** A subject of UC-2: every subject may read, only a member may use. */
	enum Member {
		MEMBER("did:web:member.example.org", true, HttpStatus.CREATED),
		NON_MEMBER("did:web:non-member.example.org", false, HttpStatus.FORBIDDEN);

		private final String identity;
		private final String token;
		private final boolean mayUse;
		private final HttpStatus orderStatus;

		Member(String identity, boolean mayUse, HttpStatus orderStatus) {
			this.identity = identity;
			this.token = AccessPolicyTestEnvironment.token(identity);
			this.mayUse = mayUse;
			this.orderStatus = orderStatus;
		}
	}

	private ObjectNode orderUnderExternalHref(String offeringId) {
		ObjectNode order = orderReferencing(offeringId);
		((ObjectNode) order.get(PRODUCT_ORDER_ITEM).get(0).get(PRODUCT_OFFERING))
				.put(HREF, EXTERNAL_OFFERING_BASE_URL + offeringId);
		return order;
	}

	private void assertDeniedWithoutWrite(HttpResponse<String> response, String offeringId, int ordersBefore) {
		assertEquals(HttpStatus.FORBIDDEN, response.getStatus(), response.body());
		String message = body(response).get(MESSAGE).asString();
		assertTrue(message.contains(offeringId), "The 403 must name the offering: " + message);
		assertTrue(message.contains(CONTRACT_POLICY_UID), "The 403 must name the contract policy: " + message);
		assertFalse(message.contains(STUB_DENY_REASON), "The 403 must not carry the PDP reason: " + message);
		assertEquals(ordersBefore, orderCount(), "A denied order must not be written.");
	}

	/** The PDP refused use: a 403 naming offering and policy, never as a policy that cannot be evaluated. */
	private void assertUseDenied(HttpResponse<String> response, String offeringId, String policyUid) {
		assertEquals(HttpStatus.FORBIDDEN, response.getStatus(), response.body());
		String message = body(response).get(MESSAGE).asString();
		assertTrue(message.contains(offeringId), "The 403 must name the offering: " + message);
		assertTrue(message.contains(policyUid), "The 403 must name the policy: " + message);
		assertTrue(message.contains(GRANTS_NO_USE), "The 403 must be the PDP's denial: " + message);
		assertFalse(message.contains(UNEVALUABLE_FOR_USE), "The policy must not be refused before the PDP: " + message);
	}

	/**
	 * The hidden offering's 400 must not tell it from an unknown one: {@code send} repeats the request with an unknown
	 * id in its place, after the contract count is checked.
	 */
	private void assertAnsweredLikeAnUnknownOffering(HttpResponse<String> response, String hiddenOfferingId,
			Function<String, HttpResponse<String>> send) {
		assertEquals(HttpStatus.BAD_REQUEST, response.getStatus(), response.body());
		assertEquals(0, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION),
				"The contract policy of a hidden offering must not be asked.");
		String unknownOfferingId = new ProductOffering(UUID.randomUUID().toString()).getId().toString();
		HttpResponse<String> unknown = send.apply(unknownOfferingId);
		assertEquals(HttpStatus.BAD_REQUEST, unknown.getStatus(), unknown.body());
		assertEquals(withoutIds(unknown, unknownOfferingId), withoutIds(response, hiddenOfferingId),
				"A hidden offering must answer like an unknown one.");
	}

	private static String withoutIds(HttpResponse<String> response, String offeringId) {
		String body = response.body().replace(offeringId, OFFERING_PLACEHOLDER);
		return ORDER_ID.matcher(body).replaceAll(Matcher.quoteReplacement(ORDER_PLACEHOLDER));
	}

	/** UC-2: the top-level policy reads unconstrained, so only its {@code use} verdict varies. */
	private void contractRule(boolean permits) {
		pdp().permit(CONTRACT_POLICY_UID, IDENTITY, READ_ACTION);
		if (permits) {
			pdp().permit(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION);
		} else {
			pdp().deny(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION, STUB_DENY_REASON);
		}
	}

	private void rule(String policyUid, boolean permits) {
		if (permits) {
			pdp().permit(policyUid, IDENTITY);
		} else {
			pdp().deny(policyUid, IDENTITY, STUB_DENY_REASON);
		}
	}

	/** Stores an offering with the UC-1 access policy on its term and contract rules top-level, via the repository. */
	private String createOffering() {
		return createOffering(true);
	}

	private String createOffering(boolean governedAtCatalog) {
		JsonNode uc1Term = fixture();
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setName(uc1Term.get("name").asString());
		List<UnmappedProperty> policies = new ArrayList<>();
		if (governedAtCatalog) {
			policies.add(policyProperty(uc1Term, ProductOfferingPolicyCarrier.ACCESS_POLICY));
		}
		term.setAdditionalProperties(policies);
		ProductOffering offering = new ProductOffering(UUID.randomUUID().toString());
		offering.setName(OFFERING_NAME);
		offering.setProductOfferingTerm(List.of(term));
		// the fixture's term contractPolicy is no longer read, so its rules become the offering's own accessPolicy
		offering.setAtSchemaLocation(URI.create(ACCESS_POLICY_SCHEMA_LOCATION));
		offering.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(
				ProductOfferingPolicyCarrier.ACCESS_POLICY,
				jsonMapper.convertValue(uc1Term.get(FIXTURE_CONTRACT_POLICY), Map.class)))));
		entityRepository.createDomainEntity(offering).block();
		return offering.getId().toString();
	}

	private UnmappedProperty policyProperty(JsonNode term, String name) {
		return new UnmappedProperty(name, jsonMapper.convertValue(term.get(name), Map.class));
	}

	/** Stores an offering through the repository after {@code shape} filled it; returns its id. */
	private String storeOffering(UnaryOperator<ProductOffering> shape) {
		ProductOffering offering = new ProductOffering(UUID.randomUUID().toString());
		offering.setName(OFFERING_NAME);
		ProductOffering shaped = shape.apply(offering);
		entityRepository.createDomainEntity(shaped).block();
		return shaped.getId().toString();
	}

	/** An offering whose own policy is the UC-2 one, listed in {@code category}. */
	private String storeOfferingIn(String category) {
		return storeOffering(offering -> {
			offering.setCategory(List.of(new CategoryRef(category)));
			return withTopLevelPolicy(offering, contractPolicy());
		});
	}

	private String storeCategory(Consumer<Category> shape) {
		Category category = new Category(UUID.randomUUID().toString());
		category.setName(CONTAINER_NAME);
		shape.accept(category);
		entityRepository.createDomainEntity(category).block();
		return category.getId().toString();
	}

	/** A chain of {@code length} policy-less categories, each the parent of the next; returns its lowest one. */
	private String categoryChain(int length) {
		String parent = null;
		for (int i = 0; i < length; i++) {
			String above = parent;
			parent = storeCategory(category -> {
				if (above != null) {
					category.setParentId(new CategoryRef(above));
				}
			});
		}
		return parent;
	}

	private ProductOffering withTopLevelPolicy(ProductOffering offering, ObjectNode policy) {
		offering.setAtSchemaLocation(URI.create(ACCESS_POLICY_SCHEMA_LOCATION));
		offering.setAdditionalProperties(new ArrayList<>(List.of(
				new UnmappedProperty(ProductOfferingPolicyCarrier.ACCESS_POLICY, asMap(policy)))));
		return offering;
	}

	private ProductOfferingTerm term(String binding, ObjectNode policy) {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setName(OFFERING_NAME);
		term.setAtSchemaLocation(URI.create(TERM_SCHEMA_LOCATION));
		term.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(binding, asMap(policy)))));
		return term;
	}

	/** The UC-2 policy: read unconstrained, use constrained. */
	private ObjectNode contractPolicy() {
		return (ObjectNode) fixture().get(FIXTURE_CONTRACT_POLICY);
	}

	/** The UC-2 policy under {@code uid}, its use permission's constraint replaced by {@code useRule}. */
	private ObjectNode usePolicy(String uid, ObjectNode useRule) {
		ObjectNode policy = contractPolicy().deepCopy().put(ODRL_UID, uid);
		((ArrayNode) policy.get(PERMISSION)).set(USE_PERMISSION_INDEX, useRule.put(ACTION, USE_ACTION));
		return policy;
	}

	private static ObjectNode constrainedBy(ObjectNode constraint) {
		return JsonNodeFactory.instance.objectNode().set(CONSTRAINT, constraint);
	}

	private static ObjectNode targeting(String entityId) {
		return JsonNodeFactory.instance.objectNode().put(ODRL_TARGET, entityId);
	}

	/** {@code policy} under {@code uid}, every permission turned into a prohibition. */
	private static ObjectNode denying(ObjectNode policy, String uid) {
		ObjectNode denying = policy.deepCopy().put(ODRL_UID, uid);
		denying.set(PROHIBITION, denying.remove(PERMISSION));
		return denying;
	}

	/** The UC-1 read rule under the container uid, with a constrained use permission if {@code withUseRule}. */
	private static ObjectNode containerPolicy(boolean withUseRule) {
		ObjectNode policy = ((ObjectNode) fixture().get(ProductOfferingPolicyCarrier.ACCESS_POLICY)).deepCopy();
		policy.put(ODRL_UID, CONTAINER_POLICY_UID);
		ArrayNode permissions = (ArrayNode) policy.get(PERMISSION);
		if (withUseRule) {
			permissions.add(((ObjectNode) permissions.get(0)).deepCopy().put(ACTION, USE_ACTION));
		}
		return policy;
	}

	private Map<String, Object> asMap(JsonNode node) {
		return jsonMapper.convertValue(node, Map.class);
	}

	/**
	 * The audit lines on {@code offeringId} logged while {@code call} runs, once its read and use records arrived (the
	 * sink writes asynchronously).
	 */
	private static List<String> auditLogged(String offeringId, Runnable call) throws InterruptedException {
		Logger logger = (Logger) LoggerFactory.getLogger(LoggingAccessAuditSink.LOGGER_NAME);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		// the test application.yaml sets ROOT to WARN, which would drop the INFO lines before any appender sees them
		Level configuredLevel = logger.getLevel();
		logger.setLevel(Level.INFO);
		logger.addAppender(appender);
		try {
			call.run();
			Instant deadline = Instant.now().plus(AUDIT_TIMEOUT);
			while (logged(appender, offeringId).size() < AUDITED_ACTIONS && Instant.now().isBefore(deadline)) {
				Thread.sleep(AUDIT_POLL_INTERVAL.toMillis());
			}
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(configuredLevel);
		}
		List<String> lines = logged(appender, offeringId);
		assertTrue(lines.size() >= AUDITED_ACTIONS, "The read and the use decision must be audited: " + lines);
		return lines;
	}

	private static List<String> logged(ListAppender<ILoggingEvent> appender, String offeringId) {
		return List.copyOf(appender.list).stream()
				.map(ILoggingEvent::getFormattedMessage)
				.filter(line -> line.contains(offeringId))
				.toList();
	}

	private static JsonNode fixture() {
		return fixture(UC1_TERM_FIXTURE);
	}

	private static JsonNode fixture(String path) {
		try (InputStream fixture = AccessPolicyOrderingIT.class.getResourceAsStream(path)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + path);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static ObjectNode item(String id) {
		return JsonNodeFactory.instance.objectNode().put(ID, id).put(ACTION, ADD_ACTION);
	}

	private static ObjectNode orderReferencing(String offeringId) {
		ObjectNode item = item(ITEM_ID);
		item.putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode order = JsonNodeFactory.instance.objectNode();
		order.putArray(PRODUCT_ORDER_ITEM).add(item);
		return order;
	}

	// a TMF patch resends the stored item next to the added one
	private static ObjectNode patchAdding(String storedOfferingId, String addedOfferingId) {
		ObjectNode patch = orderReferencing(storedOfferingId);
		ObjectNode added = item(ADDED_ITEM_ID);
		added.putObject(PRODUCT_OFFERING).put(ID, addedOfferingId);
		((ArrayNode) patch.get(PRODUCT_ORDER_ITEM)).add(added);
		return patch;
	}

	private HttpResponse<String> postOrder(ObjectNode order) {
		return postOrder(order, TOKEN);
	}

	private HttpResponse<String> postOrder(ObjectNode order, String token) {
		return exchange(HttpRequest.POST(PRODUCT_ORDER_PATH, order.toString()).bearerAuth(token));
	}

	private int orderCount() {
		HttpResponse<String> response = exchange(HttpRequest.GET(PRODUCT_ORDER_PATH).bearerAuth(TOKEN));
		assertEquals(HttpStatus.OK, response.getStatus(), response.body());
		return body(response).size();
	}

	private HttpResponse<String> exchange(HttpRequest<?> request) {
		try {
			return httpClient.toBlocking().exchange(request, String.class);
		} catch (HttpClientResponseException e) {
			// the error body is only readable through getBody; keep status and body for the assertions
			return HttpResponse.<String>status(e.getStatus()).body(e.getResponse().getBody(String.class).orElse(""));
		}
	}

	/** The single request the PDP recorded for the contract policy. */
	private Map<String, Object> contractRequest() {
		return useRequest(CONTRACT_POLICY_UID);
	}

	/** The single request the PDP recorded at use for {@code policyUid}; it is decided at read as well. */
	private Map<String, Object> useRequest(String policyUid) {
		List<Map<String, Object>> requests = pdp().requests().stream()
				.filter(request -> policyUid.equals(map(request.get(POLICY)).get(ODRL_UID)))
				.filter(request -> USE_ACTION.equals(StubPolicyDecisionPoint.action(request)))
				.toList();
		assertEquals(1, requests.size(), "The policy " + policyUid + " must be decided exactly once at use.");
		return requests.getFirst();
	}

	private static List<String> itemIds(JsonNode order) {
		List<String> ids = new ArrayList<>();
		for (JsonNode item : order.get(PRODUCT_ORDER_ITEM)) {
			ids.add(item.get(ID).asString());
		}
		return ids;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(Object value) {
		return (Map<String, Object>) value;
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body());
	}

	private StubPolicyDecisionPoint pdp() {
		return environment.pdp();
	}
}
