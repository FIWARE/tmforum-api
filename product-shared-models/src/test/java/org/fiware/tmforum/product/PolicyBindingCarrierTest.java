package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyBinding;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.productcatalog.domain.Catalog;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.CharacteristicSpecification;
import org.fiware.tmforum.service.CharacteristicValueSpecification;
import org.fiware.tmforum.service.ServiceSpecificationPolicyCarrier;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The binding every carrier tags its policies with: top-level {@code accessPolicy} or a legacy location. */
class PolicyBindingCarrierTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final String POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/"},
			 "odrl:uid": "urn:policy:binding",
			 "odrl:permission": {"odrl:action": {"@id": "odrl:read"}}}""";
	private static final String ACCESS_POLICY = ProductOfferingPolicyCarrier.ACCESS_POLICY;
	private static final String CONTRACT_POLICY = "contractPolicy";
	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:o";
	private static final String PRODUCT_SPECIFICATION_ID = "urn:ngsi-ld:product-specification:s";
	private static final String SERVICE_SPECIFICATION_ID = "urn:ngsi-ld:service-specification:s";
	private static final String CATALOG_ID = "urn:ngsi-ld:catalog:c";
	private static final String CATEGORY_ID = "urn:ngsi-ld:category:c";
	private static final String TERM_LOCATION = "productOfferingTerm[0].accessPolicy";
	private static final String PRODUCT_CHARACTERISTIC_LOCATION =
			"productSpecCharacteristic[0].productSpecCharacteristicValue[0].value";
	private static final String SERVICE_CHARACTERISTIC_LOCATION =
			"specCharacteristic[0].characteristicValueSpecification[0].value";

	private record Governed(String name, PolicyCarrier<EntityWithId> carrier, Supplier<EntityWithId> entity) {
		@Override
		public String toString() {
			return name;
		}
	}

	@SuppressWarnings("unchecked")
	private static Governed governed(String name, PolicyCarrier<?> carrier, Supplier<EntityWithId> entity) {
		return new Governed(name, (PolicyCarrier<EntityWithId>) carrier, entity);
	}

	static Stream<Governed> governedTypes() {
		return Stream.of(
				governed("product offering", new ProductOfferingPolicyCarrier(OBJECT_MAPPER),
						() -> new ProductOffering(OFFERING_ID)),
				governed("product specification", new ProductSpecificationPolicyCarrier(OBJECT_MAPPER),
						() -> new ProductSpecification(PRODUCT_SPECIFICATION_ID)),
				governed("service specification", new ServiceSpecificationPolicyCarrier(OBJECT_MAPPER),
						() -> new ServiceSpecification(SERVICE_SPECIFICATION_ID)),
				governed("catalog", new CatalogPolicyCarrier(OBJECT_MAPPER),
						() -> new Catalog(CATALOG_ID)),
				governed("category", new CategoryPolicyCarrier(OBJECT_MAPPER),
						() -> new Category(CATEGORY_ID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("governedTypes")
	void topLevelAccessPolicyIsBoundAccessPolicy(Governed governed) {
		EntityWithId entity = withTopLevel(governed.entity().get(), ACCESS_POLICY);

		assertEquals(List.of(new CarriedPolicy(ACCESS_POLICY, policyMap(),
				PolicyBinding.ACCESS_POLICY)), governed.carrier().carriedPolicies(entity));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("governedTypes")
	void topLevelContractPolicyYieldsNothing(Governed governed) {
		EntityWithId entity = withTopLevel(governed.entity().get(), CONTRACT_POLICY);

		assertEquals(List.of(), governed.carrier().carriedPolicies(entity));
	}

	static Stream<Arguments> legacyBindings() {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setProductOfferingTerm(List.of(term(ACCESS_POLICY)));

		ProductSpecificationCharacteristic productCharacteristic = new ProductSpecificationCharacteristic();
		productCharacteristic.setAtValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
		productCharacteristic.setProductSpecCharacteristicValue(List.of(policyValue()));
		ProductSpecification productSpecification = new ProductSpecification(PRODUCT_SPECIFICATION_ID);
		productSpecification.setProductSpecCharacteristic(List.of(productCharacteristic));

		CharacteristicSpecification serviceCharacteristic = new CharacteristicSpecification();
		serviceCharacteristic.setValueType(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE);
		serviceCharacteristic.setCharacteristicValueSpecification(List.of(policyValue()));
		ServiceSpecification serviceSpecification = new ServiceSpecification(SERVICE_SPECIFICATION_ID);
		serviceSpecification.setSpecCharacteristic(List.of(serviceCharacteristic));

		return Stream.of(
				Arguments.of("a product offering term's accessPolicy", new ProductOfferingPolicyCarrier(OBJECT_MAPPER),
						offering, TERM_LOCATION),
				Arguments.of("a product specification's authorizationPolicy characteristic",
						new ProductSpecificationPolicyCarrier(OBJECT_MAPPER), productSpecification,
						PRODUCT_CHARACTERISTIC_LOCATION),
				Arguments.of("a service specification's authorizationPolicy characteristic",
						new ServiceSpecificationPolicyCarrier(OBJECT_MAPPER), serviceSpecification,
						SERVICE_CHARACTERISTIC_LOCATION));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("legacyBindings")
	<T> void legacyBindingIsTaggedLegacyVisibility(String description, PolicyCarrier<T> carrier, T entity,
			String location) {
		assertEquals(List.of(new CarriedPolicy(location, policyMap(), PolicyBinding.LEGACY_VISIBILITY)),
				carrier.carriedPolicies(entity), description);
	}

	@Test
	void contractPolicyOnATermYieldsNothing() {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setProductOfferingTerm(List.of(term(CONTRACT_POLICY)));

		assertEquals(List.of(), new ProductOfferingPolicyCarrier(OBJECT_MAPPER).carriedPolicies(offering));
	}

	@Test
	void topLevelPolicyComesBeforeTheTermPolicy() {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setProductOfferingTerm(List.of(term(ACCESS_POLICY)));
		withTopLevel(offering, ACCESS_POLICY);

		assertEquals(List.of(
						new CarriedPolicy(ACCESS_POLICY, policyMap(), PolicyBinding.ACCESS_POLICY),
						new CarriedPolicy(TERM_LOCATION, policyMap(), PolicyBinding.LEGACY_VISIBILITY)),
				new ProductOfferingPolicyCarrier(OBJECT_MAPPER).carriedPolicies(offering));
	}

	private static EntityWithId withTopLevel(EntityWithId entity, String name) {
		entity.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(name, policyTree()))));
		return entity;
	}

	private static ProductOfferingTerm term(String name) {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(name, policyTree()))));
		return term;
	}

	private static CharacteristicValueSpecification policyValue() {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setTmfValue(policyTree());
		return value;
	}

	private static Object policyTree() {
		return OBJECT_MAPPER.readTree(POLICY);
	}

	private static Map<?, ?> policyMap() {
		return OBJECT_MAPPER.readValue(POLICY, Map.class);
	}
}
