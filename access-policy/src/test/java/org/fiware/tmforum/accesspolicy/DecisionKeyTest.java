package org.fiware.tmforum.accesspolicy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the decision cache key: every input that can change a verdict must change the key, and nothing else may.
 */
class DecisionKeyTest {

	private static final ResourceConstraintDetector DETECTOR = new ResourceConstraintDetector(
			ResourceConstraintDetector.Vocabulary.DEFAULTS);
	private static final String SHA_256_HEX_PATTERN = "[0-9a-f]{64}";
	private static final String SCOPE = "catalog";
	private static final String ACTION = "read";
	private static final String IDENTITY = "did:web:consumer.example";
	private static final Instant EXPIRES_AT = Instant.parse("2026-11-26T12:00:00Z");
	private static final String TOKEN = "eyJhbGciOiJFUzI1NiJ9.presented-token.signature";
	private static final String REFRESHED_TOKEN = "eyJhbGciOiJFUzI1NiJ9.refreshed-token.signature";
	private static final Map<String, Object> CLAIMS = Map.of("verifiableCredential",
			List.of(Map.of("type", List.of("VerifiableCredential", "OperatorCredential"))));
	private static final Map<String, Object> SUBJECT_ONLY_POLICY = Map.of("permission", List.of(Map.of(
			"action", "read", "constraint", Map.of("leftOperand", "vc:country", "rightOperand", "DE"))));
	private static final Map<String, Object> RESOURCE_POLICY = Map.of("permission", List.of(Map.of(
			"action", "read", "constraint", Map.of("leftOperand", "tmf:catalog", "rightOperand", "c"))));
	private static final String RESOURCE_TYPE = "ProductOffering";
	private static final String RESOURCE_ID = "urn:ngsi-ld:ProductOffering:1";
	private static final String OTHER_RESOURCE_ID = "urn:ngsi-ld:ProductOffering:2";
	private static final ValidationRequest.Resource RESOURCE = new ValidationRequest.Resource(RESOURCE_TYPE,
			RESOURCE_ID, entity("provider", "urn:ngsi-ld:organization:provider"));
	private static final Subject SUBJECT = Subject.of(IDENTITY, CLAIMS, EXPIRES_AT, TOKEN);

	/** The arguments of one {@link DecisionKey#of} call. */
	private record Input(Map<String, Object> policy, String scope, String action,
			ValidationRequest.Resource resource, Subject subject) {

		DecisionKey key() {
			return of(DETECTOR);
		}

		DecisionKey of(ResourceConstraintDetector detector) {
			return DecisionKey.of(detector, policy, action, resource, subject, scope);
		}

		Input withResource(ValidationRequest.Resource other) {
			return new Input(policy, scope, action, other, subject);
		}
	}

	private static Map<String, Object> entity(String role, String partyId) {
		return Map.of("id", RESOURCE_ID, "name", "Offering",
				"relatedParty", List.of(Map.of("id", partyId, "role", role, "@referredType", "Organization")));
	}

	private static Input base(Map<String, Object> policy) {
		return new Input(policy, SCOPE, ACTION, RESOURCE, SUBJECT);
	}

	private static Stream<Arguments> differingInputs() {
		Input base = base(SUBJECT_ONLY_POLICY);
		return Stream.of(
				Arguments.of("fingerprint", new Input(SUBJECT_ONLY_POLICY, SCOPE, ACTION, RESOURCE,
						Subject.of(IDENTITY, Map.of("verifiableCredential", List.of()), EXPIRES_AT, TOKEN))),
				Arguments.of("scope", new Input(SUBJECT_ONLY_POLICY, "contract.negotiation", ACTION, RESOURCE,
						SUBJECT)),
				Arguments.of("action", new Input(SUBJECT_ONLY_POLICY, SCOPE, "order", RESOURCE, SUBJECT)),
				Arguments.of("identity", new Input(SUBJECT_ONLY_POLICY, SCOPE, ACTION, RESOURCE,
						Subject.of("did:web:other.example", CLAIMS, EXPIRES_AT, TOKEN))),
				Arguments.of("anonymous subject", new Input(SUBJECT_ONLY_POLICY, SCOPE, ACTION, RESOURCE,
						Subject.ANONYMOUS)),
				Arguments.of("policy body", new Input(Map.of("permission", List.of(Map.of("action", "read",
						"constraint", Map.of("leftOperand", "vc:country", "rightOperand", "AT")))), SCOPE, ACTION,
						RESOURCE, SUBJECT)),
				Arguments.of("missing scope", new Input(SUBJECT_ONLY_POLICY, null, ACTION, RESOURCE, SUBJECT)),
				Arguments.of("scope moved to action", new Input(SUBJECT_ONLY_POLICY, null, SCOPE, RESOURCE,
						SUBJECT)))
				.map(arguments -> Arguments.of(arguments.get()[0], base, arguments.get()[1]));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("differingInputs")
	void aDifferentInputGivesADifferentKey(String description, Input base, Input changed) {
		assertNotEquals(base.key(), changed.key());
	}

	@Test
	void aRefreshedTokenWithTheSameClaimsKeepsTheKey() {
		Input refreshed = new Input(SUBJECT_ONLY_POLICY, SCOPE, ACTION, RESOURCE,
				Subject.of(IDENTITY, CLAIMS, EXPIRES_AT.plusSeconds(3600), REFRESHED_TOKEN));
		assertEquals(base(SUBJECT_ONLY_POLICY).key(), refreshed.key());
	}

	@Test
	void theTokenIsNotPartOfTheKey() {
		Input otherToken = new Input(RESOURCE_POLICY, SCOPE, ACTION, RESOURCE,
				Subject.of(IDENTITY, CLAIMS, EXPIRES_AT, REFRESHED_TOKEN));
		assertEquals(base(RESOURCE_POLICY).key(), otherToken.key());
	}

	private static Stream<Arguments> resourceChanges() {
		Map<String, Object> extended = new LinkedHashMap<>(RESOURCE.entity());
		extended.put("lifecycleStatus", "Active");
		return Stream.of(
				Arguments.of("type", new ValidationRequest.Resource("Catalog", RESOURCE_ID, RESOURCE.entity())),
				Arguments.of("id", new ValidationRequest.Resource(RESOURCE_TYPE, "urn:other", RESOURCE.entity())),
				Arguments.of("entity relatedParty role", new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID,
						entity("customer", "urn:ngsi-ld:organization:provider"))),
				Arguments.of("entity relatedParty id", new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID,
						entity("provider", "urn:ngsi-ld:organization:other"))),
				Arguments.of("entity extra field", new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID,
						extended)),
				Arguments.of("no entity", new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID, null)),
				Arguments.of("no resource", null));
	}

	@Test
	void theInjectedDetectorDecidesWhetherTheResourceIsKeyed() {
		AccessPolicyProperties.ResourceConstraints withoutVcNamespace = new AccessPolicyProperties.ResourceConstraints();
		withoutVcNamespace.setSubjectSideNamespaces(Set.of());
		ResourceConstraintDetector detector = new ResourceConstraintDetector(
				ResourceConstraintDetector.Vocabulary.of(withoutVcNamespace));
		Input base = base(SUBJECT_ONLY_POLICY);
		Input otherResource = base.withResource(new ValidationRequest.Resource(RESOURCE_TYPE, OTHER_RESOURCE_ID,
				entity("provider", "urn:ngsi-ld:organization:provider")));
		assertEquals(base.key(), otherResource.key());
		assertNotEquals(base.of(detector), otherResource.of(detector));
	}

	@Test
	void entityKeyOrderDoesNotChangeTheKey() {
		Map<String, Object> reordered = new LinkedHashMap<>();
		List.copyOf(RESOURCE.entity().keySet()).reversed()
				.forEach(name -> reordered.put(name, RESOURCE.entity().get(name)));
		Input base = base(RESOURCE_POLICY);
		assertEquals(base.key(),
				base.withResource(new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID, reordered)).key());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("resourceChanges")
	void aDifferentResourceKeepsTheKeyOfASubjectOnlyPolicy(String field, ValidationRequest.Resource other) {
		Input base = base(SUBJECT_ONLY_POLICY);
		assertEquals(base.key(), base.withResource(other).key());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("resourceChanges")
	void aDifferentResourceChangesTheKeyOfAResourceConstrainedPolicy(String field,
			ValidationRequest.Resource other) {
		Input base = base(RESOURCE_POLICY);
		assertNotEquals(base.key(), base.withResource(other).key());
	}

	private static Map<String, Object> policyWith(Map<String, Object> constraintExtras, Map<String, Object> topExtras) {
		Map<String, Object> constraint = new LinkedHashMap<>(Map.of("leftOperand", "vc:country", "rightOperand", "DE"));
		constraint.putAll(constraintExtras);
		Map<String, Object> policy = new LinkedHashMap<>(Map.of("permission",
				List.of(Map.of("action", "read", "constraint", constraint))));
		policy.putAll(topExtras);
		return policy;
	}

	private static Map<String, Object> nullValued(String key) {
		Map<String, Object> entry = new LinkedHashMap<>();
		entry.put(key, null);
		return entry;
	}

	private static Stream<Arguments> policyVariants() {
		Map<String, Object> plain = policyWith(Map.of(), Map.of());
		return Stream.of(
				Arguments.of("a top-level null entry and its absence", policyWith(Map.of(), nullValued("profile")),
						plain, true),
				Arguments.of("a nested null entry and its absence", policyWith(nullValued("unit"), Map.of()), plain,
						true),
				Arguments.of("an Integer and a Long", policyWith(Map.of("unit", 5), Map.of()),
						policyWith(Map.of("unit", 5L), Map.of()), true),
				Arguments.of("an array and a list", policyWith(Map.of("unit", new String[]{"a", "b"}), Map.of()),
						policyWith(Map.of("unit", List.of("a", "b")), Map.of()), true),
				Arguments.of("an empty list and its absence", policyWith(Map.of("unit", List.of()), Map.of()), plain,
						false),
				Arguments.of("a null list element and a missing one",
						policyWith(Map.of("unit", Arrays.asList("a", null)), Map.of()),
						policyWith(Map.of("unit", List.of("a")), Map.of()), false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("policyVariants")
	void onlyACanonicallyDifferentPolicyChangesTheKey(String description, Map<String, Object> policy,
			Map<String, Object> other, boolean sameKey) {
		assertEquals(sameKey, base(policy).key().equals(base(other).key()));
	}

	private static Stream<Arguments> sparseInputs() {
		return Stream.of(
				Arguments.of("anonymous subject", new Input(RESOURCE_POLICY, SCOPE, ACTION, RESOURCE,
						Subject.ANONYMOUS)),
				Arguments.of("null resource", base(RESOURCE_POLICY).withResource(null)),
				Arguments.of("null type, id and entity", base(RESOURCE_POLICY).withResource(
						new ValidationRequest.Resource(null, null, null))),
				Arguments.of("null values in the entity", base(RESOURCE_POLICY).withResource(
						new ValidationRequest.Resource(RESOURCE_TYPE, RESOURCE_ID, nullValues()))),
				Arguments.of("null policy", new Input(null, SCOPE, ACTION, RESOURCE, SUBJECT)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("sparseInputs")
	void acceptsAbsentInputs(String description, Input input) {
		DecisionKey key = input.key();
		assertTrue(key.value().matches(SHA_256_HEX_PATTERN), key.value());
		assertEquals(key.value(), key.toString());
	}

	private static Map<String, Object> nullValues() {
		Map<String, Object> entity = new LinkedHashMap<>();
		entity.put("id", RESOURCE_ID);
		entity.put("description", null);
		entity.put("relatedParty", Arrays.asList(Map.of("role", "provider"), null));
		return entity;
	}

	private static Stream<Arguments> keyedRecords() {
		return Stream.of(Arguments.of(RESOURCE, DecisionKey.resourceMap(RESOURCE).keySet()));
	}

	// Asserts on the map the key is really built from, so a field missing in resourceMap fails here.
	@ParameterizedTest(name = "{0}")
	@MethodSource("keyedRecords")
	void everyRecordComponentEntersTheKey(Record populated, Set<String> keyedFields) throws ReflectiveOperationException {
		for (RecordComponent component : populated.getClass().getRecordComponents()) {
			assertNotNull(component.getAccessor().invoke(populated),
					"The fixture must set every component, " + component.getName() + " is null.");
		}
		Set<String> components = Arrays.stream(populated.getClass().getRecordComponents())
				.map(RecordComponent::getName)
				.collect(Collectors.toSet());
		assertEquals(components, keyedFields, "A new field must be added to the decision key on purpose.");
	}
}
