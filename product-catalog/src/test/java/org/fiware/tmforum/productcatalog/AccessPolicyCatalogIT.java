package org.fiware.tmforum.productcatalog;

import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CompositionCache;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.fixture;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AP-14 (UC-3): a "Partner Preview" catalog's {@code accessPolicy} hides the catalog, every category it reaches and
 * their offerings, whichever side holds each link, while nothing derives a catalog's visibility from its contents.
 * Writes on a container take effect on the next read. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyCatalogIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String CATALOG_PATH = "/catalog";
	private static final String CATEGORY_PATH = "/category";
	private static final String PREVIEW_POLICY_FIXTURE = "/access-policy/uc3-partner-preview-policy.json";
	private static final String PREVIEW_POLICY_UID = "https://mp-operation.org/policy/catalog/partner-preview/access";
	private static final String OUTSIDER_POLICY_UID = "https://mp-operation.org/policy/catalog/outsider-only/access";
	private static final String ENTITY_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/entity-access-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String ODRL_UID = "odrl:uid";
	private static final String PARTNER_IDENTITY = "did:web:partner.example.org";
	private static final String NON_PARTNER_IDENTITY = "did:web:customer.example.org";
	private static final String OUTSIDER_IDENTITY = "did:web:outsider.example.org";
	private static final String STUB_DENY_REASON = "stub: not a partner";
	private static final String CATEGORY = "category";
	private static final String SUB_CATEGORY = "subCategory";
	private static final String PRODUCT_OFFERING = "productOffering";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String ENTITY_NAME = "AP-14 UC-3 entity";
	private static final String CLEANED_TYPES = String.join(",", Catalog.TYPE_CATALOG, Category.TYPE_CATEGORY,
			ProductOffering.TYPE_PRODUCT_OFFERING);

	/** One entity of the UC-3 fixture, with the path it is read and listed under. */
	enum Node {
		PREVIEW_CATALOG(CATALOG_PATH),
		PREVIEW(CATEGORY_PATH),
		PREVIEW_SUB(CATEGORY_PATH),
		PREVIEW_EXTRA(CATEGORY_PATH),
		PREVIEW_OFFERING(PRODUCT_OFFERING_PATH),
		SECOND_PREVIEW_OFFERING(PRODUCT_OFFERING_PATH),
		SUB_ONLY_OFFERING(PRODUCT_OFFERING_PATH),
		PUBLIC_CATALOG(CATALOG_PATH),
		PUBLIC(CATEGORY_PATH),
		PUBLIC_OFFERING(PRODUCT_OFFERING_PATH);

		private final String path;

		Node(String path) {
			this.path = path;
		}
	}

	/** A subject and the fixture entities it sees before any write. */
	enum Caller {
		PARTNER(AccessPolicyTestSupport.token(PARTNER_IDENTITY), EnumSet.allOf(Node.class)),
		// no upward rule: the public catalog and category stay visible although no offering in them is
		NON_PARTNER(AccessPolicyTestSupport.token(NON_PARTNER_IDENTITY),
				EnumSet.of(Node.PUBLIC_CATALOG, Node.PUBLIC)),
		OUTSIDER(AccessPolicyTestSupport.token(OUTSIDER_IDENTITY),
				EnumSet.of(Node.PUBLIC_CATALOG, Node.PUBLIC));

		private final String token;
		private final Set<Node> visible;

		Caller(String token, Set<Node> visible) {
			this.token = token;
			this.visible = visible;
		}
	}

	private AccessPolicyTestSupport support;

	// field injection: TestPropertyProvider needs the instance before the context, so the constructor cannot inject
	@Inject
	@Client("/")
	private HttpClient httpClient;
	@Inject
	private ObjectMapper jsonMapper;
	@Inject
	private CacheManager<Object> cacheManager;

	public AccessPolicyCatalogIT() {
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
	public void resetState() {
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		cacheManager.getCache(CompositionCache.CACHE_NAME).invalidateAll();
		support.pdp().reset();
		support.pdp().permit(PREVIEW_POLICY_UID, PARTNER_IDENTITY)
				.permit(UC1_ACCESS_POLICY_UID, PARTNER_IDENTITY)
				.deny(UC1_ACCESS_POLICY_UID, NON_PARTNER_IDENTITY, STUB_DENY_REASON)
				.permit(OUTSIDER_POLICY_UID, OUTSIDER_IDENTITY);
	}

	@ParameterizedTest
	@EnumSource(Caller.class)
	public void catalogPolicyGovernsEverythingItReaches(Caller caller) throws Exception {
		Map<Node, String> fixture = createFixture();
		assertVisible(caller, fixture, caller.visible);
	}

	@Test
	public void patchedCatalogPolicyAppliesOnTheNextRead() throws Exception {
		Map<Node, String> fixture = createFixture();
		// caches every node and the container index
		assertVisible(Caller.PARTNER, fixture, Caller.PARTNER.visible);

		send(HttpRequest.PATCH(CATALOG_PATH + "/" + fixture.get(Node.PREVIEW_CATALOG),
				withPolicy(objectNode(), OUTSIDER_POLICY_UID).toString()), HttpStatus.OK);

		assertVisible(Caller.PARTNER, fixture,
				EnumSet.of(Node.PUBLIC_CATALOG, Node.PUBLIC, Node.PUBLIC_OFFERING));
	}

	@Test
	public void createdCatalogPolicyAppliesOnTheNextRead() throws Exception {
		Map<Node, String> fixture = createFixture();
		// caches every node and the container index
		assertVisible(Caller.PARTNER, fixture, Caller.PARTNER.visible);

		String outsiderCatalog = post(CATALOG_PATH,
				withPolicy(withRefs(named(), CATEGORY, fixture.get(Node.PUBLIC)), OUTSIDER_POLICY_UID));

		// the non-partner is no witness here: the public offering's own policy already hides it from them
		// the second preview offering is also in the public category
		assertVisible(Caller.PARTNER, fixture, EnumSet.complementOf(EnumSet.of(Node.PUBLIC, Node.PUBLIC_OFFERING,
				Node.SECOND_PREVIEW_OFFERING)));
		assertEquals(HttpStatus.NOT_FOUND, read(CATALOG_PATH, outsiderCatalog, Caller.PARTNER),
				"The new catalog's own policy must hide it.");
	}

	/**
	 * UC-3, created by the partner. Every container list holds two ids, the shape Orion-LD's {@code q} never matches,
	 * and so does {@code SECOND_PREVIEW_OFFERING}'s own {@code category} ({@code PREVIEW} and {@code PUBLIC}), the shape
	 * Orion-LD leaves out of a list's entities. Only {@code PREVIEW_CATALOG} and {@code PUBLIC_OFFERING} carry a policy.
	 */
	private Map<Node, String> createFixture() throws Exception {
		Map<Node, String> ids = new EnumMap<>(Node.class);
		ids.put(Node.PUBLIC, post(CATEGORY_PATH, named()));
		ids.put(Node.PREVIEW, post(CATEGORY_PATH, named()));
		ids.put(Node.PREVIEW_EXTRA, post(CATEGORY_PATH, named()));
		ids.put(Node.PREVIEW_OFFERING, createOffering(body -> withRefs(body, CATEGORY, ids.get(Node.PREVIEW))));
		// its own two-id list is left out of Orion-LD's list results, and the public category must not unhide it
		ids.put(Node.SECOND_PREVIEW_OFFERING, createOffering(
				body -> withRefs(body, CATEGORY, ids.get(Node.PREVIEW), ids.get(Node.PUBLIC))));
		ids.put(Node.SUB_ONLY_OFFERING, createOffering(UnaryOperator.identity()));
		ids.put(Node.PREVIEW_SUB, post(CATEGORY_PATH, withRefs(named(), PRODUCT_OFFERING,
				ids.get(Node.PREVIEW_OFFERING), ids.get(Node.SUB_ONLY_OFFERING))));
		// preview -> preview-sub -> first offering -> preview is a reference loop, so only a patch can close it
		send(HttpRequest.PATCH(CATEGORY_PATH + "/" + ids.get(Node.PREVIEW), withRefs(objectNode(), SUB_CATEGORY,
				ids.get(Node.PREVIEW_SUB), ids.get(Node.PREVIEW_EXTRA)).toString()), HttpStatus.OK);
		ids.put(Node.PREVIEW_CATALOG, post(CATALOG_PATH, withPolicy(
				withRefs(named(), CATEGORY, ids.get(Node.PREVIEW), ids.get(Node.PREVIEW_EXTRA)), PREVIEW_POLICY_UID)));

		ids.put(Node.PUBLIC_OFFERING, createOffering(
				body -> AccessPolicyTestSupport.withUc1Term(withRefs(body, CATEGORY, ids.get(Node.PUBLIC)))));
		ids.put(Node.PUBLIC_CATALOG, post(CATALOG_PATH, withRefs(named(), CATEGORY, ids.get(Node.PUBLIC))));
		return ids;
	}

	/** Reads every fixture entity by id and lists every path; exactly the {@code visible} ones must show up. */
	private void assertVisible(Caller caller, Map<Node, String> ids, Set<Node> visible) throws Exception {
		for (Node node : Node.values()) {
			HttpStatus expected = visible.contains(node) ? HttpStatus.OK : HttpStatus.NOT_FOUND;
			assertEquals(expected, read(node.path, ids.get(node), caller), caller + " reading " + node);
		}
		for (String path : Stream.of(Node.values()).map(node -> node.path).distinct().toList()) {
			Set<String> expected = visible.stream().filter(node -> node.path.equals(path)).map(ids::get)
					.collect(Collectors.toSet());
			assertEquals(expected, list(path, caller), caller + " listing " + path);
		}
	}

	private HttpStatus read(String path, String id, Caller caller) throws Exception {
		return callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path + "/" + id).bearerAuth(caller.token), String.class)).getStatus();
	}

	private Set<String> list(String path, Caller caller) throws Exception {
		HttpResponse<String> list = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path).bearerAuth(caller.token), String.class));
		assertEquals(HttpStatus.OK, list.getStatus(), list.body());
		return StreamSupport.stream(jsonMapper.readTree(list.body()).spliterator(), false)
				.map(item -> item.get(ID).asString())
				.collect(Collectors.toSet());
	}

	private String createOffering(UnaryOperator<ObjectNode> body) {
		return AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, ENTITY_NAME,
				request -> request.bearerAuth(Caller.PARTNER.token), body);
	}

	private String post(String path, ObjectNode body) throws Exception {
		return jsonMapper.readTree(send(HttpRequest.POST(path, body.toString()), HttpStatus.CREATED).body())
				.get(ID).asString();
	}

	/** Sends {@code request} as the partner and asserts {@code expected}. */
	private HttpResponse<String> send(MutableHttpRequest<String> request, HttpStatus expected) throws Exception {
		HttpResponse<String> response = callAndCatch(() -> httpClient.toBlocking()
				.exchange(request.bearerAuth(Caller.PARTNER.token), String.class));
		assertEquals(expected, response.getStatus(), "The fixture write must succeed: " + response.body());
		return response;
	}

	private static ObjectNode objectNode() {
		return JsonNodeFactory.instance.objectNode();
	}

	private static ObjectNode named() {
		return objectNode().put(NAME, ENTITY_NAME);
	}

	private static ObjectNode withRefs(ObjectNode body, String field, String... ids) {
		ArrayNode refs = body.putArray(field);
		Stream.of(ids).forEach(id -> refs.addObject().put(ID, id));
		return body;
	}

	/** Puts the UC-3 policy, under {@code uid}, as the entity's own {@code accessPolicy}. */
	private static ObjectNode withPolicy(ObjectNode body, String uid) {
		ObjectNode policy = (ObjectNode) fixture(PREVIEW_POLICY_FIXTURE);
		policy.put(ODRL_UID, uid);
		body.put(SCHEMA_LOCATION, ENTITY_SCHEMA_LOCATION);
		body.set(ProductOfferingPolicyCarrier.ACCESS_POLICY, policy);
		return body;
	}
}
