package org.fiware.tmforum.productcatalog.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceRenderer;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The PDP sees a product specification as its TMF resource, whole, whatever {@code fields} the request carries. */
class ProductSpecificationResourceViewTest {

	// the entity shape the PDP contract is documented with; ValidationRequestSerializationTest holds a copy
	private static final String FIXTURE = "/access-policy/product-specification-resource-entity.json";
	private static final String SCHEMA_LOCATION = "classpath:access-policy/product-specification-extension-schema.json";
	private static final String SPECIFICATION_ID = "urn:ngsi-ld:product-specification:42";
	private static final String FIELDS_PATH = "/productSpecification/" + SPECIFICATION_ID + "?fields=name";
	private static final String ORGANIZATION = "Organization";
	// unused endpoints: the context only has to boot, it never calls them
	private static final String UNUSED_URL = "http://localhost:1";

	// the access-policy decision cache is configured per cache environment
	private static final String CACHE_ENVIRONMENT = "in-memory";

	private static ApplicationContext context;

	@BeforeAll
	static void startContext() {
		context = new FirstMatchConfigContextBuilder().environments(CACHE_ENVIRONMENT).properties(Map.of(
				AccessPolicyProperties.ENABLED_PROPERTY, "true",
				AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", UNUSED_URL + "/jwks",
				AccessPolicyProperties.PREFIX + ".jwt.issuer", UNUSED_URL,
				AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api",
				AccessPolicyProperties.PREFIX + ".pdp.url", UNUSED_URL)).start();
	}

	@AfterAll
	static void stopContext() {
		context.close();
	}

	private static Stream<Arguments> requests() {
		Function<Supplier<Map<String, Object>>, Map<String, Object>> outside = Supplier::get;
		Function<Supplier<Map<String, Object>>, Map<String, Object>> inside = render -> ServerRequestContext.with(
				HttpRequest.GET(FIELDS_PATH), render);
		return Stream.of(
				Arguments.of(Named.of("no current request", outside)),
				Arguments.of(Named.of("current request with fields=name", inside)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("requests")
	void rendersTheWholeTmfResource(Function<Supplier<Map<String, Object>>, Map<String, Object>> request)
			throws IOException {
		PolicyResourceRenderer renderer = context.getBean(PolicyResourceRenderer.class);

		Map<String, Object> rendered = request.apply(() -> renderer.render(specification()));

		assertEquals(fixture(), rendered);
	}

	private static ProductSpecification specification() {
		ProductSpecification specification = new ProductSpecification(SPECIFICATION_ID);
		specification.setName("Compute");
		specification.setLifecycleStatus("Active");
		specification.setVersion("1.0");
		specification.setRelatedParty(List.of(
				party("urn:ngsi-ld:organization:provider", "provider"),
				party("urn:ngsi-ld:organization:customer", "customer")));
		specification.setAtSchemaLocation(URI.create(SCHEMA_LOCATION));
		// stored as a scalar, as a broker compacts a one-element array; the schema turns it back into a list
		specification.addAdditionalProperties("region", "eu-central");
		return specification;
	}

	private static RelatedParty party(String id, String role) {
		RelatedParty party = new RelatedParty(id);
		party.setRole(role);
		party.setAtReferredType(ORGANIZATION);
		return party;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> fixture() throws IOException {
		try (InputStream in = ProductSpecificationResourceViewTest.class.getResourceAsStream(FIXTURE)) {
			assertNotNull(in, FIXTURE);
			return context.getBean(JsonMapper.class).readValue(in.readAllBytes(), Map.class);
		}
	}
}
