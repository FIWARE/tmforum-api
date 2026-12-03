package org.fiware.tmforum.product;

import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cache eviction keys on {@code entityTypes()}; an id the entity is created with must be one of them, or a write to
 * it would evict nothing.
 */
class PolicyCarrierEntityTypesTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final String LOCAL_ID = "id";

	static Stream<Arguments> carriers() {
		return Stream.of(
				Arguments.of(new CatalogPolicyCarrier(OBJECT_MAPPER), new Catalog(LOCAL_ID).getId()),
				Arguments.of(new CategoryPolicyCarrier(OBJECT_MAPPER), new Category(LOCAL_ID).getId()),
				Arguments.of(new ProductOfferingPolicyCarrier(OBJECT_MAPPER), new ProductOffering(LOCAL_ID).getId()),
				Arguments.of(new ProductSpecificationPolicyCarrier(OBJECT_MAPPER),
						new ProductSpecification(LOCAL_ID).getId()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("carriers")
	void entityTypesHoldTheTypeSegmentOfACreatedId(PolicyCarrier<?> carrier, URI createdId) {
		String typeSegment = IdHelper.typeSegment(createdId).orElseThrow();
		assertTrue(carrier.entityTypes().contains(typeSegment),
				carrier.entityTypes() + " lacks " + typeSegment);
	}
}
