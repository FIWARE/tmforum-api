package org.fiware.tmforum.productcatalog;

import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.DecisionCache;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.PRODUCT_OFFERING_PATH;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AP-14/AP-24: a catalog, category, offering or specification is decided by the {@code accessPolicy} it carries as a
 * top-level extension, and an offering or sub-category also by the policies of its categories and their parents; a
 * denied subject gets a 404 and does not see it listed. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyCatalogAndCategoryIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String CATALOG_PATH = "/catalog";
	private static final String CATEGORY_PATH = "/category";
	private static final String PRODUCT_SPECIFICATION_PATH = "/productSpecification";
	private static final String ENTITY_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/tmf-access-policy.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String CLEANED_TYPES = String.join(",", Catalog.TYPE_CATALOG, Category.TYPE_CATEGORY,
			ProductOffering.TYPE_PRODUCT_OFFERING, ProductSpecification.TYPE_PRODUCT_SPECIFICATION);
	private static final String OTHER_POLICY_UID = "urn:policy:ap-14:category-for-everyone";
	private static final String ODRL_UID = "odrl:uid";
	private static final String CATEGORY = "category";
	private static final String PARENT_ID = "parentId";
	private static final String INHERITING_NAME = "AP-14 inheriting entity";
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String ENTITY_NAME = "AP-14 governed container";

	/** The two subjects of UC-1 and the answer each gets for the governed entity. */
	enum Caller {
		A(TOKEN_A, HttpStatus.OK),
		B(TOKEN_B, HttpStatus.NOT_FOUND);

		private final String token;
		private final HttpStatus readStatus;

		Caller(String token, HttpStatus readStatus) {
			this.token = token;
			this.readStatus = readStatus;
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
	@Inject
	private TestEntityCleaner testEntityCleaner;

	public AccessPolicyCatalogAndCategoryIT() {
		super(null, null, null);
	}

	@Override
	protected String getEntityType() {
		return Catalog.TYPE_CATALOG;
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
		testEntityCleaner.deleteAll(CLEANED_TYPES);
		cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll();
		support.pdp().reset();
		support.pdp().permit(UC1_ACCESS_POLICY_UID, IDENTITY_A)
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON)
				.permit(OTHER_POLICY_UID, IDENTITY_A)
				.permit(OTHER_POLICY_UID, IDENTITY_B);
	}

	static Stream<Arguments> pathsAndCallers() {
		return Stream.of(CATALOG_PATH, CATEGORY_PATH, PRODUCT_OFFERING_PATH, PRODUCT_SPECIFICATION_PATH)
				.flatMap(path -> Stream.of(Caller.values()).map(caller -> Arguments.of(path, caller)));
	}

	@ParameterizedTest(name = "{0} as {1}")
	@MethodSource("pathsAndCallers")
	public void ownPolicyDecidesReadAndList(String path, Caller caller) throws Exception {
		String id = create(path);

		HttpResponse<String> read = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path + "/" + id).bearerAuth(caller.token), String.class));
		assertEquals(caller.readStatus, read.getStatus(), "The read must follow the PDP's decision.");

		HttpResponse<String> list = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path).bearerAuth(caller.token), String.class));
		assertEquals(HttpStatus.OK, list.getStatus(), list.body());
		List<String> expected = caller.readStatus == HttpStatus.OK ? List.of(id) : List.of();
		assertEquals(expected, ids(list), "The list must follow the PDP's decision.");
	}

	/** The entity that inherits the governed category's policy, and the path it is read under. */
	enum Inheritance {
		OFFERING_IN_CATEGORY(PRODUCT_OFFERING_PATH),
		OFFERING_IN_SUB_CATEGORY(PRODUCT_OFFERING_PATH),
		SUB_CATEGORY(CATEGORY_PATH);

		private final String path;

		Inheritance(String path) {
			this.path = path;
		}
	}

	static Stream<Arguments> inheritancesAndCallers() {
		return Stream.of(Inheritance.values())
				.flatMap(inheritance -> Stream.of(Caller.values()).map(caller -> Arguments.of(inheritance, caller)));
	}

	@ParameterizedTest(name = "{0} as {1}")
	@MethodSource("inheritancesAndCallers")
	public void categoryPolicyIsInherited(Inheritance inheritance, Caller caller) throws Exception {
		String governed = create(CATEGORY_PATH);
		String id = switch (inheritance) {
			case OFFERING_IN_CATEGORY -> createOffering(governed, UnaryOperator.identity());
			case OFFERING_IN_SUB_CATEGORY -> createOffering(createSubCategory(governed), UnaryOperator.identity());
			case SUB_CATEGORY -> createSubCategory(governed);
		};

		assertReadAndListed(inheritance.path, id, caller);
	}

	@Test
	public void theOfferingsOwnPolicyIsDecidedNextToItsCategorys() throws Exception {
		ObjectNode everyonesPolicy = (ObjectNode) uc1Term().get(ProductOfferingPolicyCarrier.ACCESS_POLICY).deepCopy();
		everyonesPolicy.put(ODRL_UID, OTHER_POLICY_UID);
		String category = create(CATEGORY_PATH, everyonesPolicy);
		String offering = createOffering(category, AccessPolicyTestSupport::withUc1Term);

		// the category admits B, so only the offering's own policy can hide it
		assertReadAndListed(PRODUCT_OFFERING_PATH, offering, Caller.B);
		assertReadAndListed(PRODUCT_OFFERING_PATH, offering, Caller.A);
		assertTrue(support.pdp().requestCount(UC1_ACCESS_POLICY_UID, IDENTITY_A) > 0,
				"The offering's own policy must be decided.");
		assertTrue(support.pdp().requestCount(OTHER_POLICY_UID, IDENTITY_A) > 0,
				"The category's policy must be decided.");
	}

	private void assertReadAndListed(String path, String id, Caller caller) throws Exception {
		HttpResponse<String> read = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path + "/" + id).bearerAuth(caller.token), String.class));
		assertEquals(caller.readStatus, read.getStatus(), "The read must follow the inherited decision.");

		HttpResponse<String> list = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.GET(path).bearerAuth(caller.token), String.class));
		assertEquals(HttpStatus.OK, list.getStatus(), list.body());
		assertEquals(caller.readStatus == HttpStatus.OK, ids(list).contains(id),
				"The list must follow the inherited decision.");
	}

	/** A policy-less category below {@code parent}. */
	private String createSubCategory(String parent) throws Exception {
		ObjectNode body = JsonNodeFactory.instance.objectNode().put(NAME, INHERITING_NAME);
		body.put(PARENT_ID, parent);
		return post(CATEGORY_PATH, body);
	}

	private String createOffering(String category, UnaryOperator<ObjectNode> ownPolicy) {
		return AccessPolicyTestSupport.createOffering(httpClient, jsonMapper, INHERITING_NAME,
				request -> request.bearerAuth(TOKEN_A), body -> {
					body.putArray(CATEGORY).addObject().put(ID, category);
					return ownPolicy.apply(body);
				});
	}

	private String create(String path) throws Exception {
		return create(path, uc1Term().get(ProductOfferingPolicyCarrier.ACCESS_POLICY));
	}

	private String create(String path, JsonNode policy) throws Exception {
		ObjectNode body = JsonNodeFactory.instance.objectNode().put(NAME, ENTITY_NAME);
		body.put(SCHEMA_LOCATION, ENTITY_SCHEMA_LOCATION);
		body.set(PolicyValues.ACCESS_POLICY, policy);
		return post(path, body);
	}

	private String post(String path, ObjectNode body) throws Exception {
		HttpResponse<String> created = callAndCatch(() -> httpClient.toBlocking()
				.exchange(HttpRequest.POST(path, body.toString()).bearerAuth(TOKEN_A), String.class));
		assertEquals(HttpStatus.CREATED, created.getStatus(), "The entity must be created: " + created.body());
		return jsonMapper.readTree(created.body()).get(ID).asString();
	}

	private List<String> ids(HttpResponse<String> list) {
		JsonNode items = jsonMapper.readTree(list.body());
		return StreamSupport.stream(items.spliterator(), false).map(item -> item.get(ID).asString()).toList();
	}
}
