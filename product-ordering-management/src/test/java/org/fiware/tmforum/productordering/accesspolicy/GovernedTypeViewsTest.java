package org.fiware.tmforum.productordering.accesspolicy;

import io.micronaut.context.ApplicationContext;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceViews;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.Category;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A governed type referenced from an order must be renderable here, or its reference check is denied unasked. */
class GovernedTypeViewsTest {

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

	@ParameterizedTest
	@ValueSource(classes = {ProductOffering.class, ProductSpecification.class, Catalog.class, Category.class,
			ServiceSpecification.class})
	void governedTypeHasAView(Class<?> governedType) {
		assertTrue(context.getBean(PolicyResourceViews.class).find(governedType).isPresent());
	}
}
