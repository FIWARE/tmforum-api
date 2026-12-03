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
import org.fiware.tmforum.common.test.AbstractApiIT;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.UC1_ACCESS_POLICY_UID;
import static org.fiware.tmforum.productcatalog.AccessPolicyTestSupport.uc1Term;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AP-16, Step 2: a catalog or category is decided by the {@code accessPolicy} it carries as a top-level extension;
 * a denied subject gets a 404 and does not see it listed. Runs on every storage backend.
 */
@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"}, contextBuilder = FirstMatchConfigContextBuilder.class)
@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyCatalogAndCategoryIT extends AbstractApiIT implements TestPropertyProvider {

	private static final String CATALOG_PATH = "/catalog";
	private static final String CATEGORY_PATH = "/category";
	private static final String ENTITY_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/entity-access-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String IDENTITY_A = "did:web:a.example.org";
	private static final String IDENTITY_B = "did:web:b.example.org";
	private static final String TOKEN_A = AccessPolicyTestSupport.token(IDENTITY_A);
	private static final String TOKEN_B = AccessPolicyTestSupport.token(IDENTITY_B);
	private static final String STUB_DENY_REASON = "stub: denied by the IT";
	private static final String CLEANED_TYPES = String.join(",", Catalog.TYPE_CATALOG, Category.TYPE_CATEGORY);
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String ENTITY_NAME = "AP-16 governed container";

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
				.deny(UC1_ACCESS_POLICY_UID, IDENTITY_B, STUB_DENY_REASON);
	}

	static Stream<Arguments> pathsAndCallers() {
		return Stream.of(CATALOG_PATH, CATEGORY_PATH)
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

	private String create(String path) throws Exception {
		ObjectNode body = JsonNodeFactory.instance.objectNode().put(NAME, ENTITY_NAME);
		body.put(SCHEMA_LOCATION, ENTITY_SCHEMA_LOCATION);
		body.set(ProductOfferingPolicyCarrier.ACCESS_POLICY, uc1Term().get(ProductOfferingPolicyCarrier.ACCESS_POLICY));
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
