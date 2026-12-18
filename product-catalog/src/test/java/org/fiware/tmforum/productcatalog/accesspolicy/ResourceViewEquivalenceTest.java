package org.fiware.tmforum.productcatalog.accesspolicy;

import io.github.wistefan.mapping.UnmappedProperty;
import io.micronaut.context.ApplicationContext;
import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;
import org.fiware.productcatalog.model.CatalogVO;
import org.fiware.productcatalog.model.CategoryVO;
import org.fiware.productcatalog.model.ProductOfferingVO;
import org.fiware.productcatalog.model.ProductSpecificationVO;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties;
import org.fiware.tmforum.accesspolicy.PolicyResourceRenderer;
import org.fiware.tmforum.common.domain.Entity;
import org.fiware.tmforum.common.test.FirstMatchConfigContextBuilder;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.productcatalog.TMForumMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The shared policy resource views must render what {@code retrieve<Type>} returns here, or a decision would depend
 * on the module that asks; fails when a mapping changes in {@link TMForumMapper} and not in the shared one.
 */
class ResourceViewEquivalenceTest {

	private static final String FIXTURES = "/access-policy/view-equivalence/";
	private static final String UC1_TERM = "/access-policy/uc1-product-offering-term.json";
	/** Stored on the term as an unread extension; it only has to reach the view like any other term field. */
	private static final String TERM_CONTRACT_POLICY = "contractPolicy";
	private static final URI EXTENSION_SCHEMA = URI.create(
			"classpath:access-policy/view-equivalence/extension-schema.json");
	private static final String REGION = "region";
	private static final String REGION_VALUE = "eu-central";
	private static final Argument<Map<String, Object>> JSON_OBJECT = Argument.mapOf(String.class, Object.class);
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

	private static Stream<Arguments> governedTypes() {
		return Stream.of(
				type("product offering", "product-offering.json", ProductOfferingVO.class, TMForumMapper::map,
						TMForumMapper::map),
				type("product specification", "product-specification.json", ProductSpecificationVO.class,
						TMForumMapper::map, TMForumMapper::map),
				type("catalog", "catalog.json", CatalogVO.class, TMForumMapper::map, TMForumMapper::map),
				type("category", "category.json", CategoryVO.class, TMForumMapper::map, TMForumMapper::map));
	}

	private static <V, E extends Entity> Arguments type(String name, String fixture, Class<V> voType,
			BiFunction<TMForumMapper, V, E> toEntity, BiFunction<TMForumMapper, E, Object> toVo) {
		Function<TMForumMapper, Entity> entity = mapper -> extended(toEntity.apply(mapper, read(fixture, voType)));
		@SuppressWarnings("unchecked")
		BiFunction<TMForumMapper, Entity, Object> view = (mapper, e) -> toVo.apply(mapper, (E) e);
		Set<String> populated = new HashSet<>(read(fixture, Map.class).keySet());
		populated.add(REGION);
		return Arguments.of(Named.of(name, entity), view, populated);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("governedTypes")
	void sharedViewRendersTheRetrievedResource(Function<TMForumMapper, Entity> entity,
			BiFunction<TMForumMapper, Entity, Object> retrieved, Set<String> populated) throws IOException {
		TMForumMapper mapper = context.getBean(TMForumMapper.class);
		JsonMapper jsonMapper = context.getBean(JsonMapper.class);
		Entity governed = entity.apply(mapper);

		Map<String, Object> expected = jsonMapper.readValue(
				jsonMapper.writeValueAsBytes(retrieved.apply(mapper, governed)), JSON_OBJECT);

		// every fixture attribute survives, so the comparison covers each mapping
		assertEquals(Set.of(), difference(populated, expected.keySet()));
		assertEquals(expected, context.getBean(PolicyResourceRenderer.class).render(governed));
	}

	private static Set<String> difference(Set<String> minuend, Set<String> subtrahend) {
		Set<String> missing = new HashSet<>(minuend);
		missing.removeAll(subtrahend);
		return missing;
	}

	/** Adds what a VO fixture cannot carry: a schema extension and, on an offering, a policy-carrying term. */
	private static Entity extended(Entity entity) {
		entity.setAtSchemaLocation(EXTENSION_SCHEMA);
		// a scalar, as a broker compacts a one-element array; the schema turns it back into a list
		entity.addAdditionalProperties(REGION, REGION_VALUE);
		if (entity instanceof ProductOffering offering) {
			List<ProductOfferingTerm> terms = new ArrayList<>(offering.getProductOfferingTerm());
			terms.add(policyTerm());
			offering.setProductOfferingTerm(terms);
		}
		return entity;
	}

	@SuppressWarnings("unchecked")
	private static ProductOfferingTerm policyTerm() {
		Map<String, Object> uc1 = read(UC1_TERM, Map.class);
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setAtSchemaLocation(EXTENSION_SCHEMA);
		term.setAdditionalProperties(new ArrayList<>(List.of(
				new UnmappedProperty(ProductOfferingPolicyCarrier.ACCESS_POLICY,
						uc1.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)),
				new UnmappedProperty(TERM_CONTRACT_POLICY, uc1.get(TERM_CONTRACT_POLICY)))));
		return term;
	}

	private static <T> T read(String resource, Class<T> type) {
		String path = resource.startsWith("/") ? resource : FIXTURES + resource;
		try (InputStream in = ResourceViewEquivalenceTest.class.getResourceAsStream(path)) {
			assertNotNull(in, path);
			return context.getBean(JsonMapper.class).readValue(in.readAllBytes(), type);
		} catch (IOException e) {
			throw new IllegalStateException(path, e);
		}
	}
}
