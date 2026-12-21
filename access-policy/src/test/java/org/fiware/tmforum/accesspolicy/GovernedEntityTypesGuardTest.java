package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests that {@link GovernedEntityTypesGuard} rejects a carrier governing a type no governed-type list names. */
class GovernedEntityTypesGuardTest {

	private static final String UNLISTED_TYPE = "unlisted-type";
	private static final String UNLISTED_CARRIER_PROPERTY = "governed-types-guard-probe.enabled";
	private static final String JWKS_URI = "https://jwks.example.org/jwks";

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

	static Stream<Arguments> listedTypes() {
		return Stream.of(
				GovernedEntityTypes.ALL.stream().map(type -> Arguments.of(Set.of(type), List.of())),
				Stream.of(Arguments.of(GovernedEntityTypes.ALL, List.of())),
				Stream.of(Arguments.of(Set.of(UNLISTED_TYPE), List.of(UNLISTED_TYPE))),
				Stream.of(Arguments.of(Set.of("catalog", UNLISTED_TYPE), List.of(" " + UNLISTED_TYPE + " "))))
				.flatMap(Function.identity());
	}

	@ParameterizedTest
	@MethodSource("listedTypes")
	void carriersWithinTheListPass(Set<String> types, List<String> additionalTypes) {
		GovernedEntityTypesGuard guard = new GovernedEntityTypesGuard(List.of(new TypesCarrier(types)),
				properties(additionalTypes));
		assertDoesNotThrow(() -> guard.onApplicationEvent(null));
	}

	@Test
	void aCarrierGoverningAnUnlistedTypeFailsTheGuard() {
		List<PolicyCarrier<?>> carriers = List.of(new TypesCarrier(Set.of("catalog")),
				new TypesCarrier(Set.of("category", UNLISTED_TYPE)));

		GovernedEntityTypesGuard guard = new GovernedEntityTypesGuard(carriers, properties(List.of("other-type")));

		ConfigurationException failure = assertThrows(ConfigurationException.class,
				() -> guard.onApplicationEvent(null));
		assertTrue(failure.getMessage().contains(UNLISTED_TYPE), failure.getMessage());
	}

	@Test
	void theGuardFailsTheBoot() {
		ConfigurationException failure = assertThrows(ConfigurationException.class,
				() -> ApplicationContext.run(unlistedCarrierContext()).close());
		assertTrue(failure.getMessage().contains(UNLISTED_TYPE), failure.getMessage());
	}

	@Test
	void anAdditionalGovernedTypeLetsTheCarrierBoot() {
		Map<String, Object> properties = unlistedCarrierContext();
		properties.put(AccessPolicyProperties.PREFIX + ".additional-governed-types", List.of(UNLISTED_TYPE));

		assertDoesNotThrow(() -> ApplicationContext.run(properties).close());
	}

	private static Map<String, Object> unlistedCarrierContext() {
		Map<String, Object> properties = new HashMap<>(TestCaches.ENABLED_CACHES);
		properties.put(UNLISTED_CARRIER_PROPERTY, "true");
		properties.put(AccessPolicyProperties.ENABLED_PROPERTY, "true");
		properties.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", JWKS_URI);
		properties.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER);
		properties.put(AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE);
		properties.put(AccessPolicyProperties.PREFIX + ".pdp.url", AccessPolicyPropertiesTest.VALID_PDP_URL);
		return properties;
	}

	private static AccessPolicyProperties properties(List<String> additionalTypes) {
		AccessPolicyProperties properties = new AccessPolicyProperties();
		properties.setAdditionalGovernedTypes(additionalTypes);
		return properties;
	}
}
