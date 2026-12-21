package org.fiware.tmforum.servicecatalog.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;
import org.fiware.servicecatalog.model.ServiceSpecificationVO;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceRenderer;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.servicecatalog.TMForumMapper;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The shared policy resource view must render what {@code retrieveServiceSpecification} returns here, or a decision
 * would depend on the module that asks; fails when a mapping changes in {@link TMForumMapper} and not in the shared one.
 */
class ServiceSpecificationViewEquivalenceTest {

	private static final String FIXTURE = "/access-policy/view-equivalence/service-specification.json";
	private static final URI EXTENSION_SCHEMA = URI.create(
			"classpath:access-policy/view-equivalence/extension-schema.json");
	private static final String REGION = "region";
	private static final String REGION_VALUE = "eu-central";
	private static final Argument<Map<String, Object>> JSON_OBJECT = Argument.mapOf(String.class, Object.class);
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

	@Test
	void sharedViewRendersTheRetrievedResource() throws IOException {
		TMForumMapper mapper = context.getBean(TMForumMapper.class);
		JsonMapper jsonMapper = context.getBean(JsonMapper.class);
		ServiceSpecification specification = mapper.map(read(ServiceSpecificationVO.class));
		specification.setAtSchemaLocation(EXTENSION_SCHEMA);
		// a scalar, as a broker compacts a one-element array; the schema turns it back into a list
		specification.addAdditionalProperties(REGION, REGION_VALUE);

		Map<String, Object> expected = jsonMapper.readValue(jsonMapper.writeValueAsBytes(mapper.map(specification)),
				JSON_OBJECT);

		// every fixture attribute survives, so the comparison covers each mapping
		Set<String> missing = new HashSet<>(read(Map.class).keySet());
		missing.add(REGION);
		missing.removeAll(expected.keySet());
		assertEquals(Set.of(), missing);
		assertEquals(expected, context.getBean(PolicyResourceRenderer.class).render(specification));
	}

	private static <T> T read(Class<T> type) throws IOException {
		try (InputStream in = ServiceSpecificationViewEquivalenceTest.class.getResourceAsStream(FIXTURE)) {
			assertNotNull(in, FIXTURE);
			return context.getBean(JsonMapper.class).readValue(in.readAllBytes(), type);
		}
	}
}
