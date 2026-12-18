package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.exceptions.ConfigurationException;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests the governed-type lookup of {@link PolicyCarriers}: the ungoverned short-circuit, subclasses, and the
 * ambiguities it refuses at startup or resolves to an unreadable result.
 */
class PolicyCarriersTest {

	private static final String UID = "urn:policy:offering:access";
	private static final Map<String, Object> CATALOG_POLICY = Map.of(
			"@context", "http://www.w3.org/ns/odrl.jsonld",
			"odrl:uid", UID,
			"permission", List.of(Map.of("action", "read")));
	private static final String GOVERNED_TYPE = "governed";
	private static final URI ENTITY_ID = URI.create("urn:ngsi-ld:" + GOVERNED_TYPE + ":1");

	static class Governed {
	}

	static class GovernedChild extends Governed {
	}

	static class Ungoverned {
	}

	interface Visible {
	}

	interface Orderable {
	}

	static class VisibleAndOrderable implements Visible, Orderable {
	}

	/** Carries {@link #CATALOG_POLICY} and {@link #ENTITY_ID} on every instance of its type. */
	record FixedCarrier<T>(Class<T> carriedType) implements PolicyCarrier<T> {

		@Override
		public Set<String> entityTypes() {
			return Set.of(carriedType.getSimpleName());
		}

		@Override
		public URI id(T entity) {
			return ENTITY_ID;
		}

		@Override
		public boolean hasOwnType(T entity, URI id) {
			return true;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(T entity) {
			return List.of(new CarriedPolicy("accessPolicy", CATALOG_POLICY, PolicyBinding.ACCESS_POLICY));
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void anUngovernedEntityIsNeverRead() {
		PolicyCarrier<Governed> carrier = mock(PolicyCarrier.class);
		when(carrier.carriedType()).thenReturn(Governed.class);
		Ungoverned entity = mock(Ungoverned.class);
		PolicyCarriers carriers = new PolicyCarriers(List.of(carrier));

		assertSame(ResolvedPolicies.NONE, carriers.resolve(entity, PolicyAction.READ, true));
		assertFalse(carriers.isGoverned(Ungoverned.class));
		verifyNoInteractions(entity);
		verify(carrier, never()).carriedPolicies(any());
		verify(carrier, never()).resolve(any(), any(), anyBoolean());
	}

	@Test
	void aNullEntityResolvesToNone() {
		PolicyCarriers carriers = new PolicyCarriers(List.of(new FixedCarrier<>(Governed.class)));

		assertSame(ResolvedPolicies.NONE, carriers.resolve(null, PolicyAction.READ, true));
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void aSubclassResolvesThroughItsParentsCarrier(PolicyAction action) {
		PolicyCarriers carriers = new PolicyCarriers(List.of(new FixedCarrier<>(Governed.class)));

		assertTrue(carriers.isGoverned(GovernedChild.class));
		ResolvedPolicies resolved = carriers.resolve(new GovernedChild(), action, true);
		assertEquals(List.of(UID), resolved.labels());
		assertEquals(List.of(), resolved.unreadable());
	}

	static Stream<Named<List<PolicyCarrier<?>>>> relatedCarriers() {
		return Stream.of(
				Named.of("one type twice", List.of(new FixedCarrier<>(Governed.class),
						new FixedCarrier<>(Governed.class))),
				Named.of("a type and its subclass", List.of(new FixedCarrier<>(GovernedChild.class),
						new FixedCarrier<>(Governed.class))),
				Named.of("an interface and its implementation", List.of(new FixedCarrier<>(Visible.class),
						new FixedCarrier<>(VisibleAndOrderable.class))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("relatedCarriers")
	void relatedCarriersFailConstruction(List<PolicyCarrier<?>> carriers) {
		assertThrows(ConfigurationException.class, () -> new PolicyCarriers(carriers));
	}

	@Test
	void aClassMatchingTwoUnrelatedCarriersIsUnreadable() {
		PolicyCarriers carriers = new PolicyCarriers(List.of(new FixedCarrier<>(Visible.class),
				new FixedCarrier<>(Orderable.class)));

		assertTrue(carriers.isGoverned(VisibleAndOrderable.class));
		ResolvedPolicies resolved = carriers.resolve(new VisibleAndOrderable(), PolicyAction.READ, true);
		assertEquals(Map.of(), resolved.policies());
		assertEquals(1, resolved.unreadable().size());
		assertEquals(VisibleAndOrderable.class.getName(), resolved.unreadable().getFirst().location());
	}

	@Test
	void aThrowingCarrierResolvesUnreadable() {
		PolicyCarrier<Governed> throwing = new PolicyCarrier<>() {
			@Override
			public Class<Governed> carriedType() {
				return Governed.class;
			}

			@Override
			public Set<String> entityTypes() {
				return Set.of(GOVERNED_TYPE);
			}

			@Override
			public List<CarriedPolicy> carriedPolicies(Governed entity) {
				throw new IllegalStateException("broken walk");
			}

			@Override
			public URI id(Governed entity) {
				return ENTITY_ID;
			}

			@Override
			public boolean hasOwnType(Governed entity, URI id) {
				return true;
			}
		};
		PolicyCarriers carriers = new PolicyCarriers(List.of(throwing));

		ResolvedPolicies resolved = carriers.resolve(new Governed(), PolicyAction.READ, true);

		assertEquals(Map.of(), resolved.policies());
		assertEquals(1, resolved.unreadable().size());
	}

	/** Governs {@link Governed}, carries nothing, and answers its id through {@code id} and its type check as given. */
	record IdCarrier(Function<Governed, URI> id, boolean ownType) implements PolicyCarrier<Governed> {

		IdCarrier(Function<Governed, URI> id) {
			this(id, true);
		}

		@Override
		public Class<Governed> carriedType() {
			return Governed.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(GOVERNED_TYPE);
		}

		@Override
		public URI id(Governed entity) {
			return id.apply(entity);
		}

		@Override
		public boolean hasOwnType(Governed entity, URI id) {
			return ownType;
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Governed entity) {
			return List.of();
		}
	}

	/** The id {@code idOf} must answer, or the start of the reason it must give instead. */
	record IdCase(List<PolicyCarrier<?>> carriers, Object entity, URI expectedId, String expectedReason) {
	}

	static Stream<Named<IdCase>> idCases() {
		return Stream.of(
				Named.of("a null entity", new IdCase(List.of(new FixedCarrier<>(Governed.class)), null, null,
						PolicyCarriers.NO_ENTITY)),
				Named.of("an ungoverned entity", new IdCase(List.of(new FixedCarrier<>(Governed.class)),
						new Ungoverned(), null, PolicyCarriers.UNGOVERNED)),
				Named.of("an ambiguous carrier match", new IdCase(List.of(new FixedCarrier<>(Visible.class),
						new FixedCarrier<>(Orderable.class)), new VisibleAndOrderable(), null, "ambiguous policy carriers")),
				Named.of("a null id", new IdCase(List.of(new IdCarrier(entity -> null)), new Governed(), null,
						PolicyCarriers.NO_ID)),
				Named.of("a throwing carrier", new IdCase(List.of(new IdCarrier(entity -> {
					throw new IllegalStateException("broken id walk");
				})), new Governed(), null, PolicyCarriers.ID_FAILED)),
				Named.of("an id of another type", new IdCase(List.of(new IdCarrier(entity -> ENTITY_ID, false)),
						new Governed(), null, PolicyCarriers.FOREIGN_TYPE)),
				Named.of("a subclass", new IdCase(List.of(new FixedCarrier<>(Governed.class)), new GovernedChild(),
						ENTITY_ID, null)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("idCases")
	void idOfNeverThrows(IdCase idCase) {
		PolicyCarriers.ListedId listed = new PolicyCarriers(idCase.carriers()).idOf(idCase.entity());

		assertEquals(idCase.expectedId(), listed.id());
		if (idCase.expectedReason() == null) {
			assertNull(listed.unusableReason());
		} else {
			assertTrue(listed.unusableReason().startsWith(idCase.expectedReason()), listed.unusableReason());
		}
	}

	@ParameterizedTest(name = "{1} of {0}: {2}")
	@MethodSource("idsOfTypes")
	void isIdOfMatchesTheTypeSegmentOfTheClassesCarrier(Class<?> type, String id, boolean expected) {
		PolicyCarriers carriers = new PolicyCarriers(List.of(new FixedCarrier<>(Governed.class),
				new FixedCarrier<>(Visible.class)));

		assertEquals(expected, carriers.isIdOf(type, id));
	}

	private static Stream<Arguments> idsOfTypes() {
		return Stream.of(
				Arguments.of(Governed.class, "urn:ngsi-ld:Governed:1", true),
				Arguments.of(GovernedChild.class, "urn:ngsi-ld:Governed:1", true),
				Arguments.of(Governed.class, "urn:ngsi-ld:Visible:1", false),
				Arguments.of(Governed.class, "1234", false),
				Arguments.of(Governed.class, null, false),
				Arguments.of(Ungoverned.class, "urn:ngsi-ld:Ungoverned:1", false));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("storedTypes")
	void governedTypeOfMapsTheStoredTypeToItsCarriedClass(String entityType, Class<?> expected) {
		PolicyCarriers carriers = new PolicyCarriers(List.of(new FixedCarrier<>(Governed.class),
				new FixedCarrier<>(Visible.class)));

		assertEquals(Optional.ofNullable(expected), carriers.governedTypeOf(entityType));
	}

	private static Stream<Arguments> storedTypes() {
		return Stream.of(
				Arguments.of("Governed", Governed.class),
				Arguments.of("Visible", Visible.class),
				Arguments.of("Ungoverned", null),
				Arguments.of("urn:ngsi-ld:Governed:1", null),
				Arguments.of(null, null));
	}

	@Test
	void anEnabledContextWithoutCarriersGovernsNothing() {
		Map<String, Object> configuration = new HashMap<>(TestCaches.ENABLED_CACHES);
		configuration.put(AccessPolicyProperties.ENABLED_PROPERTY, "true");
		configuration.put(AccessPolicyProperties.PREFIX + ".jwt.jwks-uri",
				"https://keycloak.example.org/realms/test/protocol/openid-connect/certs");
		configuration.put(AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER);
		configuration.put(AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE);
		configuration.put(AccessPolicyProperties.PREFIX + ".pdp.url", "http://localhost:8080");
		try (ApplicationContext context = ApplicationContext.run(configuration)) {
			assertFalse(context.getBean(PolicyCarriers.class).isGoverned(Object.class));
		}
	}
}
