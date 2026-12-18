package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * all-in-one holds every production carrier, so only here can {@link GovernedEntityTypes#ALL} be checked for a type
 * no carrier governs any more, e.g. after a {@code @MappingEnabled} rename.
 */
class GovernedEntityTypesContextTest {

	private static final String CACHE_ENVIRONMENT = "in-memory";
	/** The deployment sets this placeholder in all-in-one's application.yaml; any value boots. */
	private static final String API_EXTENSION_PLACEHOLDER = "API_EXTENSION_ENABLED";
	private static final Map<String, Object> ENABLED = Map.of(
			API_EXTENSION_PLACEHOLDER, "false",
			AccessPolicyProperties.ENABLED_PROPERTY, "true",
			AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "https://jwks.example.org/jwks",
			AccessPolicyProperties.PREFIX + ".jwt.issuer", "https://issuer.example.org",
			AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api",
			AccessPolicyProperties.PREFIX + ".pdp.url", "http://pdp.example.org:8080");

	@Test
	void carriersGovernExactlyTheListedTypes() {
		try (ApplicationContext context = ApplicationContext.builder()
				.environments(CACHE_ENVIRONMENT)
				.properties(ENABLED)
				.start()) {
			Set<String> carried = new TreeSet<>();
			context.getBeansOfType(PolicyCarrier.class).forEach(carrier -> carried.addAll(carrier.entityTypes()));
			assertEquals(new TreeSet<>(GovernedEntityTypes.ALL), carried);
		}
	}
}
