package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.accesspolicy.PolicyScope;
import org.fiware.tmforum.accesspolicy.ResolvedPolicies;
import org.fiware.tmforum.accesspolicy.UnreadablePolicy;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogAndCategoryPolicyCarrierTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final String CATALOG_ID = "urn:ngsi-ld:catalog:c";
	private static final String CATEGORY_ID = "urn:ngsi-ld:category:c";
	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:o";
	private static final String POLICY_UID = "urn:policy:own";
	private static final String POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/"},
			 "odrl:uid": "%s",
			 "odrl:permission": {"dspace:scope": "catalog", "odrl:action": {"@id": "odrl:read"}}}""".formatted(POLICY_UID);
	private static final String OTHER_PROPERTY = "otherExtension";
	private static final String STRING_VALUE = "not a policy";

	private record Governed(String name, PolicyCarrier<EntityWithId> carrier,
			Function<List<UnmappedProperty>, EntityWithId> entity) {
		@Override
		public String toString() {
			return name;
		}
	}

	@SuppressWarnings("unchecked")
	private static Stream<Governed> governedTypes() {
		PolicyCarrier<?> catalogCarrier = new CatalogPolicyCarrier(OBJECT_MAPPER);
		PolicyCarrier<?> categoryCarrier = new CategoryPolicyCarrier(OBJECT_MAPPER);
		return Stream.of(
				new Governed("catalog", (PolicyCarrier<EntityWithId>) catalogCarrier,
						properties -> withProperties(new Catalog(CATALOG_ID), properties)),
				new Governed("category", (PolicyCarrier<EntityWithId>) categoryCarrier,
						properties -> withProperties(new Category(CATEGORY_ID), properties)));
	}

	static Stream<Arguments> extensions() {
		Object policy = OBJECT_MAPPER.readTree(POLICY);
		return governedTypes().flatMap(governed -> Stream.of(
				Arguments.of(governed, "no extensions", null, List.of(), List.of()),
				Arguments.of(governed, "an unrelated extension", List.of(property(OTHER_PROPERTY, policy)),
						List.of(), List.of()),
				Arguments.of(governed, "an accessPolicy", List.of(property(ProductOfferingPolicyCarrier.ACCESS_POLICY,
						policy)), List.of(POLICY_UID), List.of()),
				Arguments.of(governed, "a contractPolicy is ignored",
						List.of(property(ProductOfferingPolicyCarrier.CONTRACT_POLICY, policy)), List.of(), List.of()),
				Arguments.of(governed, "an unreadable accessPolicy and a null entry",
						Arrays.asList(null, property(ProductOfferingPolicyCarrier.ACCESS_POLICY, STRING_VALUE)),
						List.of(), List.of(ProductOfferingPolicyCarrier.ACCESS_POLICY))));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("extensions")
	void resolvesOwnAccessPolicy(Governed governed, String description, List<UnmappedProperty> properties,
			List<String> expectedUids, List<String> expectedUnreadableLocations) {
		ResolvedPolicies resolved = governed.carrier().resolve(governed.entity().apply(properties), PolicyScope.CATALOG);

		assertEquals(expectedUids, List.copyOf(resolved.policies().keySet()), description);
		assertEquals(expectedUnreadableLocations,
				resolved.unreadable().stream().map(UnreadablePolicy::location).toList(), description);
	}

	static Stream<Arguments> ids() {
		return governedTypes().flatMap(governed -> Stream.of(
				Arguments.of(governed, CATALOG_ID, "catalog".equals(governed.name())),
				Arguments.of(governed, CATEGORY_ID, "category".equals(governed.name())),
				Arguments.of(governed, OFFERING_ID, false)));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("ids")
	void hasOwnTypeOnlyForItsTypeSegment(Governed governed, String id, boolean expected) {
		EntityWithId entity = governed.entity().apply(null);

		assertEquals(expected, governed.carrier().hasOwnType(entity, URI.create(id)));
		assertEquals(entity.getId(), governed.carrier().id(entity));
		assertEquals(List.of(), governed.carrier().composedOf(entity));
	}

	private static EntityWithId withProperties(EntityWithId entity, List<UnmappedProperty> properties) {
		entity.setAdditionalProperties(properties == null ? null : new ArrayList<>(properties));
		return entity;
	}

	private static UnmappedProperty property(String name, Object value) {
		return new UnmappedProperty(name, value);
	}
}
