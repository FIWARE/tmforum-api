package org.fiware.tmforum.service;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyBinding;
import org.fiware.tmforum.accesspolicy.PolicyAction;
import org.fiware.tmforum.accesspolicy.ResolvedPolicies;
import org.fiware.tmforum.accesspolicy.UnreadablePolicy;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServiceSpecificationPolicyCarrierTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final ServiceSpecificationPolicyCarrier CARRIER =
			new ServiceSpecificationPolicyCarrier(OBJECT_MAPPER);

	private static final String SPECIFICATION_ID = "urn:ngsi-ld:service-specification:s";
	private static final String UC6_POLICY_RESOURCE = "/access-policy/uc6-policy.json";
	private static final String UC6_UID = "https://mp-operation.org/policy/service/k8s-eu/visibility";
	private static final String OTHER_VALUE_TYPE = "string";
	private static final String FIRST_VALUE = "specCharacteristic[0].characteristicValueSpecification[0].value";
	private static final String SECOND_VALUE = "specCharacteristic[0].characteristicValueSpecification[1].value";
	private static final String SECOND_CHARACTERISTIC_VALUE =
			"specCharacteristic[1].characteristicValueSpecification[0].value";
	/** Stands for a label that fell back to the policy's digest. */
	private static final String DIGEST_LABEL = "<digest>";
	private static final String SCOPE_LESS_UID = "urn:policy:scope-less";
	private static final String SCOPE_LESS_POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/"},
			 "odrl:uid": "urn:policy:scope-less",
			 "odrl:permission": {"odrl:action": {"@id": "odrl:read"}}}""";
	private static final String UID_LESS_POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/"},
			 "odrl:permission": {"dspace:scope": "catalog", "odrl:action": {"@id": "odrl:read"}}}""";
	private static final String STRING_VALUE = "not a policy";
	private static final String PLAIN_ID = "plain-id";
	private static final String CONTRACT_POLICY = "contractPolicy";
	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:o";

	static Stream<Arguments> specifications() {
		return Stream.of(
				Arguments.of("the UC-6 policy as a map",
						spec(characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								value(uc6PolicyMap()))),
						List.of(UC6_UID), List.of()),
				Arguments.of("the UC-6 policy as a JsonNode",
						spec(characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								value(uc6PolicyTree()))),
						List.of(UC6_UID), List.of()),
				Arguments.of("a scope-less permission is forwarded",
						spec(characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								value(OBJECT_MAPPER.readTree(SCOPE_LESS_POLICY)))),
						List.of(SCOPE_LESS_UID), List.of()),
				Arguments.of("a string value and a policy without uid",
						spec(characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								value(STRING_VALUE), value(OBJECT_MAPPER.readTree(UID_LESS_POLICY)))),
						List.of(DIGEST_LABEL), List.of(FIRST_VALUE)),
				Arguments.of("a characteristic of another value type is ignored",
						spec(characteristic(OTHER_VALUE_TYPE, value(STRING_VALUE)),
								characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
										value(uc6PolicyMap()))),
						List.of(UC6_UID), List.of()),
				Arguments.of("an unreadable policy keeps its characteristic index",
						spec(characteristic(OTHER_VALUE_TYPE, value(uc6PolicyMap())),
								characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
										value(STRING_VALUE))),
						List.of(), List.of(SECOND_CHARACTERISTIC_VALUE)),
				Arguments.of("no characteristics", new ServiceSpecification(SPECIFICATION_ID), List.of(), List.of()),
				Arguments.of("null characteristic and value entries",
						spec(null, characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								(CharacteristicValueSpecification) null)),
						List.of(), List.of()),
				Arguments.of("a characteristic without values",
						spec(characteristic(CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE,
								(CharacteristicValueSpecification[]) null)),
						List.of(), List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("specifications")
	void resolvesAtRead(String description, ServiceSpecification specification, List<String> expectedLabels,
			List<String> expectedUnreadableLocations) {
		ResolvedPolicies resolved = CARRIER.resolve(specification, PolicyAction.READ, true);

		assertEquals(expectedLabels, labels(resolved), description);
		assertEquals(expectedUnreadableLocations,
				resolved.unreadable().stream().map(UnreadablePolicy::location).toList(), description);
	}

	private static List<String> labels(ResolvedPolicies resolved) {
		return resolved.policies().entrySet().stream()
				.map(entry -> entry.getKey().equals(entry.getValue().label()) ? DIGEST_LABEL : entry.getValue().label())
				.toList();
	}

	private static ServiceSpecification spec(CharacteristicSpecification... characteristics) {
		ServiceSpecification specification = new ServiceSpecification(SPECIFICATION_ID);
		specification.setSpecCharacteristic(Arrays.asList(characteristics));
		return specification;
	}

	private static CharacteristicSpecification characteristic(String valueType,
			CharacteristicValueSpecification... values) {
		CharacteristicSpecification characteristic = new CharacteristicSpecification();
		characteristic.setValueType(valueType);
		characteristic.setCharacteristicValueSpecification(values == null ? null : Arrays.asList(values));
		return characteristic;
	}

	private static CharacteristicValueSpecification value(Object tmfValue) {
		CharacteristicValueSpecification value = new CharacteristicValueSpecification();
		value.setTmfValue(tmfValue);
		return value;
	}

	private static JsonNode uc6PolicyTree() {
		try (InputStream policy = ServiceSpecificationPolicyCarrierTest.class.getResourceAsStream(
				UC6_POLICY_RESOURCE)) {
			return OBJECT_MAPPER.readTree(policy);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static Map<?, ?> uc6PolicyMap() {
		return OBJECT_MAPPER.convertValue(uc6PolicyTree(), Map.class);
	}

	static Stream<Arguments> typeSegments() {
		return Stream.of(
				Arguments.of("its own type", SPECIFICATION_ID, true),
				Arguments.of("another type", OFFERING_ID, false),
				Arguments.of("no type segment", PLAIN_ID, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("typeSegments")
	void hasOwnTypeOnlyForItsTypeSegment(String description, String id, boolean expected) {
		assertEquals(expected, CARRIER.hasOwnType(new ServiceSpecification(SPECIFICATION_ID), URI.create(id)));
	}

	@Test
	void entityTypesHoldTheTypeSegmentOfACreatedId() {
		URI createdId = new ServiceSpecification("id").getId();
		assertTrue(CARRIER.entityTypes().contains(IdHelper.typeSegment(createdId).orElseThrow()));
	}

	static Stream<Arguments> bindings() {
		return Stream.of(
				Arguments.of("a top-level accessPolicy", withTopLevel(spec(), PolicyValues.ACCESS_POLICY),
						List.of(new CarriedPolicy(PolicyValues.ACCESS_POLICY, uc6PolicyMap(), PolicyBinding.ACCESS_POLICY))),
				Arguments.of("an authorizationPolicy characteristic", spec(characteristic(
								CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE, value(uc6PolicyTree()))),
						List.of(new CarriedPolicy(FIRST_VALUE, uc6PolicyMap(), PolicyBinding.LEGACY_VISIBILITY))),
				Arguments.of("a top-level contractPolicy", withTopLevel(spec(), CONTRACT_POLICY), List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("bindings")
	void tagsEachPolicyWithItsBinding(String description, ServiceSpecification specification,
			List<CarriedPolicy> expected) {
		assertEquals(expected, CARRIER.carriedPolicies(specification), description);
	}

	private static ServiceSpecification withTopLevel(ServiceSpecification specification, String name) {
		specification.setAdditionalProperties(new ArrayList<>(List.of(new UnmappedProperty(name, uc6PolicyTree()))));
		return specification;
	}
}
