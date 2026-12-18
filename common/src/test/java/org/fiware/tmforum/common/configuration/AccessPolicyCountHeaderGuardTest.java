package org.fiware.tmforum.common.configuration;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.exceptions.ConfigurationException;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.CompositionCache;
import org.fiware.tmforum.accesspolicy.CursorMemo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The container index needs the broker's total count, so access policies on a broker refuse to start without
 * {@code general.countHeader}.
 */
class AccessPolicyCountHeaderGuardTest {

	private static final String COUNT_HEADER_PROPERTY = "general.count-header";
	private static final String BLANK = "  ";
	private static final String HEADER = "NGSILD-Results-Count";
	private static final String CACHE_SIZE = "100";
	private static final Map<String, Object> ACCESS_POLICY_PROPERTIES = Map.ofEntries(
			entry("micronaut.caches.entities.maximum-size", CACHE_SIZE),
			entry("micronaut.caches.subscriptions.maximum-size", CACHE_SIZE),
			entry("micronaut.caches.decisions.maximum-size", CACHE_SIZE),
			entry("micronaut.caches." + CompositionCache.CACHE_NAME + ".maximum-size", CACHE_SIZE),
			entry("micronaut.caches." + CursorMemo.CACHE_NAME + ".maximum-size", CACHE_SIZE),
			entry(AccessPolicyProperties.ENABLED_PROPERTY, "true"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "https://jwks.example.org/jwks"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.issuer", "did:web:issuer.example"),
			entry(AccessPolicyProperties.PREFIX + ".jwt.audience", "tmforum-api"),
			entry(AccessPolicyProperties.PREFIX + ".pdp.url", "http://odrl-pap.example.org:8080"));

	@DisplayName("A missing or blank count header is refused, a set one accepted.")
	@ParameterizedTest
	@NullSource
	@ValueSource(strings = {"", BLANK, HEADER})
	void checksTheHeader(String countHeader) {
		NgsiLdBrokerProperties properties = new NgsiLdBrokerProperties();
		properties.setCountHeader(countHeader);

		if (countHeader == null || countHeader.isBlank()) {
			ConfigurationException thrown = assertThrows(ConfigurationException.class,
					() -> new AccessPolicyCountHeaderGuard(properties));
			assertEquals(AccessPolicyCountHeaderGuard.NO_COUNT_HEADER, thrown.getMessage());
		} else {
			assertDoesNotThrow(() -> new AccessPolicyCountHeaderGuard(properties));
		}
	}

	static Stream<Arguments> startups() {
		return Stream.of(
				Arguments.of(true, BLANK, true),
				Arguments.of(true, HEADER, false),
				Arguments.of(false, BLANK, false),
				Arguments.of(false, HEADER, false));
	}

	@DisplayName("Only an access-policy deployment without count header fails to start.")
	@ParameterizedTest
	@MethodSource("startups")
	void guardsTheStartup(boolean accessPolicies, String countHeader, boolean fails) {
		Map<String, Object> properties = new HashMap<>(accessPolicies ? ACCESS_POLICY_PROPERTIES : Map.of());
		properties.put(COUNT_HEADER_PROPERTY, countHeader);

		if (fails) {
			RuntimeException thrown = assertThrows(RuntimeException.class, () -> ApplicationContext.run(properties));
			assertTrue(causes(thrown).anyMatch(AccessPolicyCountHeaderGuard.NO_COUNT_HEADER::equals),
					"The startup should fail on the guard's message.");
		} else {
			try (ApplicationContext context = ApplicationContext.run(properties)) {
				assertEquals(accessPolicies, context.containsBean(AccessPolicyCountHeaderGuard.class),
						"The guard should only exist with access policies on.");
			}
		}
	}

	private static Stream<String> causes(Throwable thrown) {
		return Stream.iterate(thrown, cause -> cause != null, Throwable::getCause).map(Throwable::getMessage);
	}
}
