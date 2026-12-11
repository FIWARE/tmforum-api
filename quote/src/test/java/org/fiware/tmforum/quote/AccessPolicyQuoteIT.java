package org.fiware.tmforum.quote;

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
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyTestEnvironment;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.accesspolicy.StubPolicyDecisionPoint;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.Quote;
import org.fiware.tmforum.product.QuoteItemState;
import org.fiware.tmforum.storage.EntityRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-16 on {@code POST /quote}: every referenced offering's top-level access policy is decided at action
 * {@code use} against the quote being created; a denial answers 403 and writes nothing. Reference validation reads the
 * offering through the {@code read} gate first, so one the caller may not read answers 400 like an unknown id and its
 * policy is never asked at {@code use}. The offering renders for the PDP through the views of
 * product-shared-models, since this module has none of its own.
 */
@MicronautTest(packages = {"org.fiware.tmforum.quote"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
// only a ref whose href names this host is external; the refs of every other test carry no href
@Property(name = "references.external-hosts", value = AccessPolicyQuoteIT.EXTERNAL_HOST)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyQuoteIT extends AbstractApiIT implements TestPropertyProvider {

	static final String EXTERNAL_HOST = "external-tmf.example.org";
	private static final String EXTERNAL_OFFERING_BASE_URL =
			"https://" + EXTERNAL_HOST + "/tmf-api/productCatalog/v4/productOffering/";

	private static final String QUOTE_PATH = "/quote";
	private static final String UC1_TERM_FIXTURE = "/access-policy/uc1-product-offering-term.json";
	private static final String ACCESS_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	private static final String CONTRACT_POLICY_UID = "https://mp-operation.org/policy/offering/k8s-eu/contract";
	private static final String FIXTURE_CONTRACT_POLICY = "contractPolicy";
	private static final String ACCESS_POLICY_SCHEMA_LOCATION = "http://localhost:3000/schemas/tmf-access-policy.json";
	private static final String ODRL_UID = "odrl:uid";
	private static final String IDENTITY = "did:web:a.example.org";
	private static final String TOKEN = AccessPolicyTestEnvironment.token(IDENTITY);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String READ_ACTION = "read";
	private static final String USE_ACTION = "use";
	private static final int PDP_FAILURE_STATUS = 500;
	private static final int ONE_CATALOG_DECISION = 1;

	// the 400 names the offering and the quote's generated id, so bodies are compared with both replaced
	private static final String OFFERING_PLACEHOLDER = "<offering>";
	private static final String QUOTE_PLACEHOLDER = "<quote>";
	private static final Pattern QUOTE_ID = Pattern.compile(
			Pattern.quote("urn:ngsi-ld:" + Quote.TYPE_QUOTE + ":") + "[^\\s\"]+");

	private static final String OFFERING_NAME = "AP-16 offering";
	private static final String ITEM_ID = "1";
	private static final String NESTED_ITEM_ID = "1.1";
	private static final String ADDED_ITEM_ID = "2";
	private static final int STORED_ITEMS = 1;
	private static final String ADD_ACTION = "add";
	private static final String STATE = "state";
	private static final String ID = "id";
	private static final String HREF = "href";
	private static final String ACTION = "action";
	private static final String PRODUCT = "product";
	private static final String PRODUCT_OFFERING = "productOffering";
	private static final String QUOTE_ITEM = "quoteItem";
	private static final String MESSAGE = "message";
	private static final String POLICY = "policy";
	private static final String JSON_INPUT = "jsonInput";
	private static final String PAYLOAD = "payload";
	private static final String SCOPE = "scope";
	private static final String RESOURCE = "resource";
	private static final String TYPE = "type";
	private static final String ENTITY = "entity";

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

	public AccessPolicyQuoteIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return Quote.TYPE_QUOTE;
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
		testEntityCleaner.deleteAll(ProductOffering.TYPE_PRODUCT_OFFERING);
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
	public void decidesTheContractPolicyAgainstTheQuote(boolean catalogPermits, boolean contractPermits,
			HttpStatus expected) {
		rule(ACCESS_POLICY_UID, catalogPermits);
		contractRule(contractPermits);
		String offeringId = createOffering();
		int quotesBefore = quoteCount();

		HttpResponse<String> response = postQuote(quoteReferencing(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		assertEquals(ONE_CATALOG_DECISION, pdp().requestCount(ACCESS_POLICY_UID, IDENTITY),
				"Catalog is evaluated once per policy and subject.");
		if (!catalogPermits) {
			assertAnsweredLikeAnUnknownOffering(response, offeringId, id -> postQuote(quoteReferencing(id)));
			assertEquals(quotesBefore, quoteCount(), "A quote for a hidden offering must not be written.");
			return;
		}
		Map<String, Object> request = contractRequest();
		Map<String, Object> payload = map(map(request.get(JSON_INPUT)).get(PAYLOAD));
		assertFalse(payload.containsKey(SCOPE), "No request scope is configured, so none may be sent.");
		assertEquals(USE_ACTION, payload.get(ACTION));
		Map<String, Object> resource = map(payload.get(RESOURCE));
		assertEquals(Quote.TYPE_QUOTE, resource.get(TYPE));
		assertEquals(offeringId, firstItemOfferingId(jsonMapper.valueToTree(resource.get(ENTITY))),
				"The PDP must see the offering in the rendered quote.");
		if (expected == HttpStatus.CREATED) {
			assertEquals(body(response).get(ID).asString(), resource.get(ID),
					"The resource id must be the id of the created quote.");
			assertEquals(quotesBefore + 1, quoteCount());
		} else {
			assertDeniedWithoutWrite(response, offeringId, quotesBefore);
		}
	}

	@Test
	public void deniesAnOfferingOfANestedItem() {
		rule(ACCESS_POLICY_UID, true);
		contractRule(false);
		String offeringId = createOffering();
		int quotesBefore = quoteCount();
		ObjectNode nested = item(NESTED_ITEM_ID);
		nested.putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode quote = JsonNodeFactory.instance.objectNode();
		quote.putArray(QUOTE_ITEM).add(item(ITEM_ID).set(QUOTE_ITEM,
				JsonNodeFactory.instance.arrayNode().add(nested)));

		assertDeniedWithoutWrite(postQuote(quote), offeringId, quotesBefore);
	}

	@Test
	public void deniesAnOfferingNamedInlineOnTheProduct() {
		rule(ACCESS_POLICY_UID, true);
		contractRule(false);
		String offeringId = createOffering();
		int quotesBefore = quoteCount();
		ObjectNode item = item(ITEM_ID);
		item.putObject(PRODUCT).putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode quote = JsonNodeFactory.instance.objectNode();
		quote.putArray(QUOTE_ITEM).add(item);

		assertDeniedWithoutWrite(postQuote(quote), offeringId, quotesBefore);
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
		HttpResponse<String> created = postQuote(quoteReferencing(offeringId));
		assertEquals(HttpStatus.CREATED, created.getStatus(), created.body());
		String quoteId = body(created).get(ID).asString();
		String addedOfferingId = addsOffering ? createOffering() : offeringId;
		resetDecisions();
		rule(ACCESS_POLICY_UID, catalogPermits);
		contractRule(contractPermits);
		Function<String, HttpResponse<String>> sendPatch = added -> exchange(HttpRequest.PATCH(
				QUOTE_PATH + "/" + quoteId, patchAdding(offeringId, added).toString()).bearerAuth(TOKEN));

		HttpResponse<String> response = sendPatch.apply(addedOfferingId);

		assertEquals(expected, response.getStatus(), response.body());
		HttpResponse<String> stored = exchange(HttpRequest.GET(QUOTE_PATH + "/" + quoteId).bearerAuth(TOKEN));
		// a rejected patch is counted, a written one is checked by id: Orion-LD merges a written item array instead of
		// replacing it
		if (expected != HttpStatus.OK) {
			assertEquals(STORED_ITEMS, body(stored).get(QUOTE_ITEM).size(), "A denied patch must not be written.");
		} else {
			assertTrue(itemIds(body(stored)).contains(ADDED_ITEM_ID), "A permitted patch must be written.");
		}
		if (!addsOffering) {
			assertEquals(0, pdp().requestCount(CONTRACT_POLICY_UID, IDENTITY, USE_ACTION),
					"An offering already on the quote must not be decided again.");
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
		assertEquals(Quote.TYPE_QUOTE, resource.get(TYPE));
		assertEquals(quoteId, resource.get(ID), "The resource id must be the id of the patched quote.");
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

		HttpResponse<String> response = postQuote(quoteReferencing(unknownOffering));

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
		int quotesBefore = quoteCount();

		HttpResponse<String> response = postQuote(quoteReferencing(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		assertEquals(quotesBefore, quoteCount(), "Nothing may be written without a verdict.");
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
		int quotesBefore = quoteCount();

		HttpResponse<String> response = postQuote(quoteUnderExternalHref(offeringId));

		assertEquals(expected, response.getStatus(), response.body());
		if (expected == HttpStatus.CREATED) {
			assertEquals(quotesBefore + 1, quoteCount(), "The quote must be written.");
			return;
		}
		assertEquals(quotesBefore, quoteCount(), "Nothing may be written.");
		if (expected == HttpStatus.FORBIDDEN) {
			assertDeniedWithoutWrite(response, offeringId, quotesBefore);
		} else if (!catalogFails) {
			assertAnsweredLikeAnUnknownOffering(response, offeringId, id -> postQuote(quoteUnderExternalHref(id)));
		}
	}

	private ObjectNode quoteUnderExternalHref(String offeringId) {
		ObjectNode quote = quoteReferencing(offeringId);
		((ObjectNode) quote.get(QUOTE_ITEM).get(0).get(PRODUCT_OFFERING))
				.put(HREF, EXTERNAL_OFFERING_BASE_URL + offeringId);
		return quote;
	}

	private void assertDeniedWithoutWrite(HttpResponse<String> response, String offeringId, int quotesBefore) {
		assertEquals(HttpStatus.FORBIDDEN, response.getStatus(), response.body());
		String message = body(response).get(MESSAGE).asString();
		assertTrue(message.contains(offeringId), "The 403 must name the offering: " + message);
		assertTrue(message.contains(CONTRACT_POLICY_UID), "The 403 must name the contract policy: " + message);
		assertFalse(message.contains(STUB_DENY_REASON), "The 403 must not carry the PDP reason: " + message);
		assertEquals(quotesBefore, quoteCount(), "A denied quote must not be written.");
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
		return QUOTE_ID.matcher(body).replaceAll(Matcher.quoteReplacement(QUOTE_PLACEHOLDER));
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

	private static JsonNode fixture() {
		try (InputStream fixture = AccessPolicyQuoteIT.class.getResourceAsStream(UC1_TERM_FIXTURE)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + UC1_TERM_FIXTURE);
			}
			return new ObjectMapper().readTree(fixture);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static ObjectNode item(String id) {
		return JsonNodeFactory.instance.objectNode().put(ID, id).put(ACTION, ADD_ACTION)
				.put(STATE, QuoteItemState.IN_PROGRESS.getValue());
	}

	private static ObjectNode quoteReferencing(String offeringId) {
		ObjectNode item = item(ITEM_ID);
		item.putObject(PRODUCT_OFFERING).put(ID, offeringId);
		ObjectNode quote = JsonNodeFactory.instance.objectNode();
		quote.putArray(QUOTE_ITEM).add(item);
		return quote;
	}

	// a TMF patch resends the stored item next to the added one
	private static ObjectNode patchAdding(String storedOfferingId, String addedOfferingId) {
		ObjectNode patch = quoteReferencing(storedOfferingId);
		ObjectNode added = item(ADDED_ITEM_ID);
		added.putObject(PRODUCT_OFFERING).put(ID, addedOfferingId);
		((ArrayNode) patch.get(QUOTE_ITEM)).add(added);
		return patch;
	}

	private HttpResponse<String> postQuote(ObjectNode quote) {
		return exchange(HttpRequest.POST(QUOTE_PATH, quote.toString()).bearerAuth(TOKEN));
	}

	private int quoteCount() {
		HttpResponse<String> response = exchange(HttpRequest.GET(QUOTE_PATH).bearerAuth(TOKEN));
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
		List<Map<String, Object>> requests = pdp().requests().stream()
				.filter(request -> CONTRACT_POLICY_UID.equals(map(request.get(POLICY)).get(ODRL_UID)))
				.filter(request -> USE_ACTION.equals(StubPolicyDecisionPoint.action(request)))
				.toList();
		assertEquals(1, requests.size(), "The contract policy must be decided exactly once.");
		return requests.getFirst();
	}

	private static List<String> itemIds(JsonNode quote) {
		List<String> ids = new ArrayList<>();
		for (JsonNode item : quote.get(QUOTE_ITEM)) {
			ids.add(item.get(ID).asString());
		}
		return ids;
	}

	private static String firstItemOfferingId(JsonNode quote) {
		ArrayNode items = (ArrayNode) quote.get(QUOTE_ITEM);
		return items.get(0).get(PRODUCT_OFFERING).get(ID).asString();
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
