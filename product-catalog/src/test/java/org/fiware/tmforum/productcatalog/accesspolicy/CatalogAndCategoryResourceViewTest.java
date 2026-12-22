package org.fiware.tmforum.productcatalog.accesspolicy;

import io.micronaut.context.ApplicationContext;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceRenderer;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.CategoryRef;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Catalogs and categories carry their own policy, so the PDP must see them as their TMF resource. */
class CatalogAndCategoryResourceViewTest {

	private static final String CATALOG_ID = "urn:ngsi-ld:catalog:preview";
	private static final String CATEGORY_ID = "urn:ngsi-ld:category:preview";
	private static final String SUB_CATEGORY_ID = "urn:ngsi-ld:category:preview-sub";
	private static final String NAME = "Partner Preview";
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

	private static Stream<Arguments> entities() {
		Catalog catalog = new Catalog(CATALOG_ID);
		catalog.setName(NAME);
		catalog.setCategory(List.of(new CategoryRef(CATEGORY_ID)));
		Category category = new Category(CATEGORY_ID);
		category.setName(NAME);
		category.setSubCategory(List.of(new CategoryRef(SUB_CATEGORY_ID)));
		return Stream.of(
				Arguments.of(Named.of("catalog", catalog), "category", CATEGORY_ID),
				Arguments.of(Named.of("category", category), "subCategory", SUB_CATEGORY_ID));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("entities")
	@SuppressWarnings("unchecked")
	void rendersTheTmfResource(EntityWithId entity, String containerList, String listedId) {
		Map<String, Object> rendered = context.getBean(PolicyResourceRenderer.class).render(entity);

		assertEquals(entity.getId().toString(), rendered.get("id"));
		assertEquals(NAME, rendered.get("name"));
		List<Map<String, Object>> listed = (List<Map<String, Object>>) rendered.get(containerList);
		assertEquals(List.of(listedId), listed.stream().map(ref -> ref.get("id")).toList());
	}
}
