package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests that {@link GovernedEntityTypesGuard} rejects a carrier governing a type missing from the literal list. */
class GovernedEntityTypesGuardTest {

	private static final String UNLISTED_TYPE = "unlisted-type";
	private static final String UNLISTED_CARRIER_PROPERTY = "governed-types-guard-probe.enabled";
	private static final String JWKS_URI = "http://jwks.example.org/jwks";

	/** Governs {@code types}; only {@link PolicyCarrier#entityTypes()} matters to the guard. */
	static class TypesCarrier implements PolicyCarrier<Object> {

		private final Set<String> types;

		TypesCarrier(Set<String> types) {
			this.types = types;
		}

		@Override
		public Class<Object> carriedType() {
			return Object.class;
		}

		@Override
		public Set<String> entityTypes() {
			return types;
		}

		@Override
		public URI id(Object entity) {
			return null;
		}

		@Override
		public boolean hasOwnType(Object entity, URI id) {
			return true;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Object entity) {
			return List.of();
		}
	}

	/** A carrier bean governing {@link #UNLISTED_TYPE}, registered only in {@link #theGuardFailsTheBoot()}. */
	@Singleton
	@Requires(property = UNLISTED_CARRIER_PROPERTY, value = "true")
	static class UnlistedCarrier extends TypesCarrier {

		UnlistedCarrier() {
			super(Set.of(UNLISTED_TYPE));
		}
	}

	static Stream<Set<String>> listedTypes() {
		return Stream.concat(GovernedEntityTypes.ALL.stream().map(Set::of), Stream.of(GovernedEntityTypes.ALL));
	}

	@ParameterizedTest
	@MethodSource("listedTypes")
	void carriersWithinTheListPass(Set<String> types) {
		GovernedEntityTypesGuard guard = new GovernedEntityTypesGuard(List.of(new TypesCarrier(types)));
		assertDoesNotThrow(() -> guard.onApplicationEvent(null));
	}

	@Test
	void aCarrierGoverningAnUnlistedTypeFailsTheGuard() {
		List<PolicyCarrier<?>> carriers = List.of(new TypesCarrier(Set.of("catalog")),
				new TypesCarrier(Set.of("category", UNLISTED_TYPE)));

		GovernedEntityTypesGuard guard = new GovernedEntityTypesGuard(carriers);

		ConfigurationException failure = assertThrows(ConfigurationException.class,
				() -> guard.onApplicationEvent(null));
		assertTrue(failure.getMessage().contains(UNLISTED_TYPE), failure.getMessage());
	}

	@Test
	void theGuardFailsTheBoot() {
		Map<String, Object> properties = new HashMap<>(TestCaches.ENABLED_CACHES);
		properties.put(UNLISTED_CARRIER_PROPERTY, "true");
		properties.put(AccessPolicyProperties.ENABLED_PROPERTY, "true");
		properties.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI);
		properties.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER);
		properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL);

		ConfigurationException failure = assertThrows(ConfigurationException.class,
				() -> ApplicationContext.run(properties).close());
		assertTrue(failure.getMessage().contains(UNLISTED_TYPE), failure.getMessage());
	}
}
