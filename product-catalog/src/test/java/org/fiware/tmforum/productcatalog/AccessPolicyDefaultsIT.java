package org.fiware.tmforum.productcatalog;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.runtime.server.EmbeddedServer;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.common.test.TestEntityCleaner;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPrice;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AP-08, UC-8: {@code default-decision} answers a governed entity without policy (offering, catalog, category) and
 * never asks the PDP; an ungoverned type and an unreadable policy ignore it. One server per decision, as the setting
 * is read at startup.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AccessPolicyDefaultsIT {

	private static final String PACKAGE = "org.fiware.tmforum.productcatalog";
	private static final String DEFAULT_DECISION_PROPERTY = AccessPolicyProperties.PREFIX + ".default-decision";
	private static final String PRODUCT_OFFERING_PATH = "/productOffering";
	private static final String CATEGORY_PATH = "/category";
	private static final String CATALOG_PATH = "/catalog";
	private static final String PRODUCT_OFFERING_PRICE_PATH = "/productOfferingPrice";
	private static final String MALFORMED_TERM_FIXTURE = "/access-policy/malformed-access-policy-term.json";
	private static final String TERM_SCHEMA_LOCATION =
			"http://localhost:3000/schemas/product-offering-term-policy-schema.json";
	private static final String SCHEMA_LOCATION = "@schemaLocation";
	private static final String TOKEN = AccessPolicyTestSupport.token("did:web:defaults.example.org");
	private static final String NAME = "name";
	private static final String ID = "id";
	private static final String PRODUCT_OFFERING_TERM = "productOfferingTerm";
	private static final String OFFERING_NAME = "AP-08 defaults offering";
	private static final String GOVERNED_NAME = "AP-08 defaults governed entity";
	private static final String PRICE_NAME = "AP-08 defaults price";
	private static final String CLEANED_TYPES = String.join(",", ProductOffering.TYPE_PRODUCT_OFFERING,
			Category.TYPE_CATEGORY, Catalog.TYPE_CATALOG, ProductOfferingPrice.TYPE_PRODUCT_OFFERING_PRICE);

	private final ObjectMapper jsonMapper = new ObjectMapper();
	private final Map<Decision, EmbeddedServer> servers = new EnumMap<>(Decision.class);
	private final Map<Decision, HttpClient> clients = new EnumMap<>(Decision.class);
	private AccessPolicyTestSupport support;

	@BeforeAll
	public void startSupport() {
		support = AccessPolicyTestSupport.start();
	}

	@AfterAll
	public void stopAll() {
		clients.values().forEach(HttpClient::close);
		servers.values().forEach(server -> server.getApplicationContext().close());
		support.close();
	}

	@BeforeEach
	public void resetPdp() {
		support.pdp().reset();
	}

	@AfterEach
	public void cleanUp() {
		servers.values().stream().findFirst().ifPresent(server ->
				server.getApplicationContext().getBean(TestEntityCleaner.class).deleteAll(CLEANED_TYPES));
	}

	static Stream<Arguments> governedPaths() {
		return Stream.of(PRODUCT_OFFERING_PATH, CATALOG_PATH, CATEGORY_PATH)
				.flatMap(path -> Stream.of(Decision.values()).map(decision -> Arguments.of(decision, path)));
	}

	/** The UC-8 headline: without a policy the default answers, and {@code allow} costs no PDP call. */
	@ParameterizedTest(name = "default-decision={0} on {1}")
	@MethodSource("governedPaths")
	public void governedEntityWithoutPolicyFollowsTheDefaultWithoutAskingThePdp(Decision decision, String path)
			throws Exception {
		String id = create(decision, path, named(GOVERNED_NAME));

		assertEquals(expectedStatus(decision), get(decision, path, id).getStatus(),
				"A governed entity without policy must be answered by the default decision.");
		assertEquals(0, support.pdp().requestCount(), "No policy must mean no PDP call.");
	}

	@ParameterizedTest(name = "default-decision={0}")
	@EnumSource(Decision.class)
	public void ungovernedTypeIgnoresTheDefault(Decision decision) throws Exception {
		ObjectNode price = JsonNodeFactory.instance.objectNode().put(NAME, PRICE_NAME);
		String id = create(decision, PRODUCT_OFFERING_PRICE_PATH, price);

		assertEquals(HttpStatus.OK, get(decision, PRODUCT_OFFERING_PRICE_PATH, id).getStatus(),
				"A type no carrier governs must be served whatever the default.");
		assertEquals(0, support.pdp().requestCount(), "An ungoverned type must not reach the PDP.");
	}

	/** An unreadable policy is not "no policy": it fails closed under either default. */
	@ParameterizedTest(name = "default-decision={0}")
	@EnumSource(Decision.class)
	public void unreadablePolicyIsDeniedWithoutAskingThePdp(Decision decision) throws Exception {
		ObjectNode offering = named(OFFERING_NAME);
		offering.putArray(PRODUCT_OFFERING_TERM).add(malformedTerm());
		String id = create(decision, PRODUCT_OFFERING_PATH, offering);

		assertEquals(HttpStatus.NOT_FOUND, get(decision, PRODUCT_OFFERING_PATH, id).getStatus(),
				"An unreadable policy must deny with fail-open off.");
		assertEquals(0, support.pdp().requestCount(), "An unreadable policy must not reach the PDP.");
	}

	private static HttpStatus expectedStatus(Decision decision) {
		return switch (decision) {
			case ALLOW -> HttpStatus.OK;
			case DENY -> HttpStatus.NOT_FOUND;
		};
	}

	private String create(Decision decision, String path, ObjectNode body) throws Exception {
		HttpResponse<String> created = exchange(decision, HttpRequest.POST(path, body.toString()).bearerAuth(TOKEN));
		assertEquals(HttpStatus.CREATED, created.getStatus(), "The entity must be created: " + created.body());
		return body(created).get(ID).asString();
	}

	private HttpResponse<String> get(Decision decision, String path, String id) {
		return exchange(decision, HttpRequest.GET(path + "/" + id).bearerAuth(TOKEN));
	}

	@SuppressWarnings("unchecked")
	private HttpResponse<String> exchange(Decision decision, HttpRequest<?> request) {
		try {
			return client(decision).toBlocking().exchange(request, String.class);
		} catch (HttpClientResponseException e) {
			return (HttpResponse<String>) e.getResponse();
		}
	}

	private HttpClient client(Decision decision) {
		return clients.computeIfAbsent(decision, d -> HttpClient.create(server(d).getURL()));
	}

	// started on first use and kept for the class: one context per decision, never one per test
	private EmbeddedServer server(Decision decision) {
		return servers.computeIfAbsent(decision, d -> {
			Map<String, Object> properties = new HashMap<>(support.properties());
			properties.put(AccessPolicyProperties.ENABLED_PROPERTY, Boolean.TRUE.toString());
			properties.put(DEFAULT_DECISION_PROPERTY, d.name());
			// micronaut.environments (cache, broker) comes from the failsafe argLine, as for every @MicronautTest
			return new FirstMatchConfigContextBuilder()
					.packages(PACKAGE)
					.properties(properties)
					.run(EmbeddedServer.class);
		});
	}

	private JsonNode body(HttpResponse<String> response) {
		return jsonMapper.readTree(response.body());
	}

	private static ObjectNode named(String name) {
		return JsonNodeFactory.instance.objectNode().put(NAME, name);
	}

	private ObjectNode malformedTerm() {
		try (InputStream fixture = AccessPolicyDefaultsIT.class.getResourceAsStream(MALFORMED_TERM_FIXTURE)) {
			if (fixture == null) {
				throw new IllegalStateException("Missing fixture " + MALFORMED_TERM_FIXTURE);
			}
			ObjectNode term = (ObjectNode) jsonMapper.readTree(fixture);
			term.put(SCHEMA_LOCATION, TERM_SCHEMA_LOCATION);
			return term;
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
