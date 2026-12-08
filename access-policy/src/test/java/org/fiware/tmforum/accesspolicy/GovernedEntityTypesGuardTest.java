package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.exceptions.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests that {@link GovernedEntityTypesGuard} rejects a carrier governing a type missing from the literal list. */
class GovernedEntityTypesGuardTest {

	private static final String UNLISTED_TYPE = "unlisted-type";

	/** Governs {@code types}; only {@link PolicyCarrier#entityTypes()} matters to the guard. */
	private record TypesCarrier(Set<String> types) implements PolicyCarrier<Object> {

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

	static Stream<Set<String>> listedTypes() {
		return Stream.concat(GovernedEntityTypes.ALL.stream().map(Set::of), Stream.of(GovernedEntityTypes.ALL));
	}

	@ParameterizedTest
	@MethodSource("listedTypes")
	void carriersWithinTheListPass(Set<String> types) {
		assertDoesNotThrow(() -> new GovernedEntityTypesGuard(List.of(new TypesCarrier(types))));
	}

	@Test
	void aCarrierGoverningAnUnlistedTypeFailsTheBoot() {
		List<PolicyCarrier<?>> carriers = List.of(new TypesCarrier(Set.of("catalog")),
				new TypesCarrier(Set.of("category", UNLISTED_TYPE)));

		ConfigurationException failure = assertThrows(ConfigurationException.class,
				() -> new GovernedEntityTypesGuard(carriers));
		assertTrue(failure.getMessage().contains(UNLISTED_TYPE), failure.getMessage());
	}
}
