package org.fiware.tmforum.accesspolicy;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Stand-ins for offering, category and catalog with carriers shaped like the product ones: an offering composed of its
 * categories, a category composed of its parent and listing offerings and sub-categories, a catalog listing categories.
 */
final class ContainmentFixture {

	static final String OFFERING_TYPE = "product-offering";
	static final String CATEGORY_TYPE = "category";
	static final String CATALOG_TYPE = "catalog";
	private static final String ID_PREFIX = "urn:ngsi-ld:";
	private static final String ID_SEPARATOR = ":";
	private static final String POLICY_LOCATION = "accessPolicy[%d]";

	private ContainmentFixture() {
	}

	record Offering(String id, List<Object> policies, List<String> categories) {
	}

	record Category(String id, List<Object> policies, String parent, List<String> offerings,
			List<String> subCategories) {
	}

	record Catalog(String id, List<Object> policies, List<String> categories) {
	}

	static String id(String type, String name) {
		return ID_PREFIX + type + ID_SEPARATOR + name;
	}

	static String offeringId(String name) {
		return id(OFFERING_TYPE, name);
	}

	static String categoryId(String name) {
		return id(CATEGORY_TYPE, name);
	}

	static String catalogId(String name) {
		return id(CATALOG_TYPE, name);
	}

	/** The id of any fixture entity. */
	static String idOf(Object entity) {
		return switch (entity) {
			case Offering offering -> offering.id();
			case Category category -> category.id();
			case Catalog catalog -> catalog.id();
			default -> throw new IllegalArgumentException("unknown fixture " + entity);
		};
	}

	/** The three carriers, plus the composition test ones, so every test id's type is governed. */
	static PolicyCarriers policyCarriers() {
		return new PolicyCarriers(carriers());
	}

	static List<PolicyCarrier<?>> carriers() {
		return List.of(new OfferingCarrier(), new CategoryCarrier(), new CatalogCarrier(),
				new PolicyResolverTest.NodeCarrier(), new PolicyResolverTest.BrokenCarrier());
	}

	private static List<CarriedPolicy> carried(List<Object> policies) {
		return IntStream.range(0, policies.size())
				.mapToObj(i -> new CarriedPolicy(POLICY_LOCATION.formatted(i), policies.get(i),
						PolicyBinding.ACCESS_POLICY))
				.toList();
	}

	private static List<ComposedReference> links(List<String> ids, Class<?> type) {
		return ids == null ? List.of() : ids.stream().map(id -> new ComposedReference(id, type)).toList();
	}

	/** Base of the three carriers: id and type check from the id, policies from the given list. */
	private abstract static class FixtureCarrier<T> implements PolicyCarrier<T> {

		@Override
		public URI id(T entity) {
			return URI.create(idOf(entity));
		}

		@Override
		public boolean hasOwnType(T entity, URI id) {
			return entityTypes().stream().anyMatch(type -> id.toString().startsWith(ID_PREFIX + type + ID_SEPARATOR));
		}
	}

	static final class OfferingCarrier extends FixtureCarrier<Offering> {

		@Override
		public Class<Offering> carriedType() {
			return Offering.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(OFFERING_TYPE);
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Offering entity) {
			return carried(entity.policies());
		}

		@Override
		public List<ComposedReference> composedOf(Offering entity) {
			return links(entity.categories(), Category.class);
		}
	}

	static final class CategoryCarrier extends FixtureCarrier<Category> {

		@Override
		public Class<Category> carriedType() {
			return Category.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(CATEGORY_TYPE);
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Category entity) {
			return carried(entity.policies());
		}

		@Override
		public List<ComposedReference> composedOf(Category entity) {
			return entity.parent() == null ? List.of() : links(List.of(entity.parent()), Category.class);
		}

		@Override
		public Set<Class<?>> containedTypes() {
			return Set.of(Offering.class, Category.class);
		}

		@Override
		public List<ComposedReference> containedLinks(Category entity) {
			List<ComposedReference> links = new ArrayList<>(links(entity.offerings(), Offering.class));
			links.addAll(links(entity.subCategories(), Category.class));
			return links;
		}
	}

	static final class CatalogCarrier extends FixtureCarrier<Catalog> {

		@Override
		public Class<Catalog> carriedType() {
			return Catalog.class;
		}

		@Override
		public Set<String> entityTypes() {
			return Set.of(CATALOG_TYPE);
		}

		@Override
		public List<CarriedPolicy> carriedPolicies(Catalog entity) {
			return carried(entity.policies());
		}

		@Override
		public Set<Class<?>> containedTypes() {
			return Set.of(Category.class);
		}

		@Override
		public List<ComposedReference> containedLinks(Catalog entity) {
			return links(entity.categories(), Category.class);
		}
	}
}
