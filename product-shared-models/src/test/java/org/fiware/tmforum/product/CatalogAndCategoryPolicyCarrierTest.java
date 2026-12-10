package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.accesspolicy.PolicyAction;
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
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogAndCategoryPolicyCarrierTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final String CATALOG_ID = "urn:ngsi-ld:catalog:c";
	private static final String CATEGORY_ID = "urn:ngsi-ld:category:c";
	private static final String PARENT_ID = "urn:ngsi-ld:category:parent";
	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:o";
	private static final String POLICY_UID = "urn:policy:own";
	private static final String POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/"},
			 "odrl:uid": "%s",
			 "odrl:permission": {"dspace:scope": "catalog", "odrl:action": {"@id": "odrl:read"}}}""".formatted(POLICY_UID);
	private static final String OTHER_PROPERTY = "otherExtension";
	private static final String CONTRACT_POLICY = "contractPolicy";
	private static final String STRING_VALUE = "not a policy";
	private static final String OTHER_ID_PREFIX = "urn:ngsi-ld:listed:";
	private static final int SEVERAL = 3;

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
						List.of(property(CONTRACT_POLICY, policy)), List.of(), List.of()),
				Arguments.of(governed, "an unreadable accessPolicy and a null entry",
						Arrays.asList(null, property(ProductOfferingPolicyCarrier.ACCESS_POLICY, STRING_VALUE)),
						List.of(), List.of(ProductOfferingPolicyCarrier.ACCESS_POLICY))));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("extensions")
	void resolvesOwnAccessPolicy(Governed governed, String description, List<UnmappedProperty> properties,
			List<String> expectedUids, List<String> expectedUnreadableLocations) {
		ResolvedPolicies resolved = governed.carrier().resolve(governed.entity().apply(properties), PolicyAction.READ, true);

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

	static Stream<Arguments> parents() {
		return Stream.of(
				Arguments.of("no parent", null, List.of()),
				Arguments.of("a parent", new CategoryRef(PARENT_ID),
						List.of(new ComposedReference(PARENT_ID, Category.class))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("parents")
	void aCategoryIsComposedOfItsParent(String description, CategoryRef parent, List<ComposedReference> expected) {
		Category category = new Category(CATEGORY_ID);
		category.setParentId(parent);

		assertEquals(expected, new CategoryPolicyCarrier(OBJECT_MAPPER).composedOf(category), description);
	}

	static Stream<Arguments> containedTypes() {
		return Stream.of(
				Arguments.of(new CatalogPolicyCarrier(OBJECT_MAPPER), Set.of(Category.class)),
				Arguments.of(new CategoryPolicyCarrier(OBJECT_MAPPER), Set.of(ProductOffering.class, Category.class)),
				Arguments.of(new ProductOfferingPolicyCarrier(OBJECT_MAPPER), Set.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("containedTypes")
	void containedTypesNameWhatTheContainerLists(PolicyCarrier<?> carrier, Set<Class<?>> expected) {
		assertEquals(expected, carrier.containedTypes());
	}

	static Stream<Arguments> listedIds() {
		return Stream.of(
				Arguments.of("none", null),
				Arguments.of("empty", List.of()),
				Arguments.of("one", List.of(OTHER_ID_PREFIX + 0)),
				Arguments.of("several", IntStream.range(0, SEVERAL).mapToObj(i -> OTHER_ID_PREFIX + i).toList()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listedIds")
	void aCatalogListsItsCategories(String description, List<String> ids) {
		Catalog catalog = new Catalog(CATALOG_ID);
		catalog.setCategory(refs(ids, CategoryRef::new));

		assertEquals(references(ids, Category.class),
				new CatalogPolicyCarrier(OBJECT_MAPPER).containedLinks(catalog), description);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listedIds")
	void aCategoryListsItsOfferingsAndSubCategories(String description, List<String> ids) {
		Category category = new Category(CATEGORY_ID);
		category.setProductOffering(refs(ids, ProductOfferingRef::new));
		category.setSubCategory(refs(ids, CategoryRef::new));

		List<ComposedReference> expected = new ArrayList<>(references(ids, ProductOffering.class));
		expected.addAll(references(ids, Category.class));
		assertEquals(expected, new CategoryPolicyCarrier(OBJECT_MAPPER).containedLinks(category), description);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("listedIds")
	void nullEntriesAreSkipped(String description, List<String> ids) {
		List<CategoryRef> refs = new ArrayList<>(Arrays.asList((CategoryRef) null));
		refs.addAll(Objects.requireNonNullElse(refs(ids, CategoryRef::new), List.of()));
		Catalog catalog = new Catalog(CATALOG_ID);
		catalog.setCategory(refs);

		assertEquals(references(ids, Category.class),
				new CatalogPolicyCarrier(OBJECT_MAPPER).containedLinks(catalog), description);
	}

	private static <R> List<R> refs(List<String> ids, Function<String, R> ref) {
		return ids == null ? null : ids.stream().map(ref).collect(Collectors.toCollection(ArrayList::new));
	}

	private static List<ComposedReference> references(List<String> ids, Class<?> type) {
		return ids == null ? List.of() : ids.stream().map(id -> new ComposedReference(id, type)).toList();
	}

	private static EntityWithId withProperties(EntityWithId entity, List<UnmappedProperty> properties) {
		entity.setAdditionalProperties(properties == null ? null : new ArrayList<>(properties));
		return entity;
	}

	private static UnmappedProperty property(String name, Object value) {
		return new UnmappedProperty(name, value);
	}
}
