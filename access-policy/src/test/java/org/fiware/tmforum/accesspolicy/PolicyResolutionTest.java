package org.fiware.tmforum.accesspolicy;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.PolicyAction.READ;
import static org.fiware.tmforum.accesspolicy.PolicyAction.USE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that {@link PolicyResolution} forwards every carried body whole, keyed by its canonical digest, and only filters
 * by binding and action.
 */
class PolicyResolutionTest {

	private static final String UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	private static final String LOCATION = "accessPolicy";
	private static final String OTHER_LOCATION = "productOfferingTerm[0].accessPolicy";
	private static final String COUNTRY_CONSTRAINT = """
			{"leftOperand": "vc:country", "operator": "odrl:isAnyOf", "rightOperand": ["DE", "AT"]}""";
	private static final String CONTEXT = """
			"@context": ["http://www.w3.org/ns/odrl.jsonld",
			  {"vc": "https://w3id.org/fiware/dsc/vc#", "dspace": "https://w3id.org/dspace/2024/1/"}]""";

	private static Map<String, Object> json(String json) {
		try {
			return JSONObjectUtils.parse(json);
		} catch (ParseException e) {
			throw new IllegalArgumentException("Invalid fixture: " + json, e);
		}
	}

	private static String policy(String members) {
		return "{%s, \"@type\": \"Offer\", %s}".formatted(CONTEXT, members);
	}

	private static Map<String, Object> permissions(String... rules) {
		return json(policy("\"permission\": [%s]".formatted(String.join(", ", rules))));
	}

	private static CarriedPolicy carried(String location, Object value, PolicyBinding binding) {
		return new CarriedPolicy(location, value, binding);
	}

	private static CarriedPolicy carried(Object value) {
		return carried(LOCATION, value, PolicyBinding.ACCESS_POLICY);
	}

	private static ResolvedPolicies resolve(PolicyAction action, CarriedPolicy... carried) {
		return PolicyResolution.resolve(Arrays.asList(carried), action, true);
	}

	private static Stream<Arguments> formerlyScopedBodies() {
		return Stream.of(
				Arguments.of("dspace:scope as a rule key", permissions("""
						{"action": "read", "dspace:scope": "catalog", "constraint": %s}""".formatted(COUNTRY_CONSTRAINT))),
				Arguments.of("dspace:scope as a leftOperand", permissions("""
						{"action": "use", "constraint": {"leftOperand": "dspace:scope", "operator": "eq",
						 "rightOperand": "contract.negotiation"}}""")),
				Arguments.of("dspace:scope inside an odrl:target refinement", permissions("""
						{"action": "read", "target": {"@type": "AssetCollection", "refinement": [
						 {"leftOperand": "dspace:scope", "operator": "eq", "rightOperand": "catalog"}]}}""")),
				Arguments.of("an unknown scope", permissions("""
						{"action": "use", "dspace:scope": "transfer.process"}""")),
				Arguments.of("an untrusted remote context", json("""
						{"@context": "https://evil.example/context.jsonld", "permission": [{"action": "read"}]}""")),
				Arguments.of("@vocab in the context", json("""
						{"@context": {"@vocab": "http://www.w3.org/ns/odrl/2/"}, "permission": [{"action": "read"}]}""")),
				Arguments.of("a non-object rule", permissions("\"read\"")),
				Arguments.of("inheritFrom", json(policy("\"inheritFrom\": \"urn:policy:parent\", \"permission\": []"))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("formerlyScopedBodies")
	void everyObjectBodyIsForwardedWholeAtEveryAction(String name, Map<String, Object> body) {
		for (PolicyAction action : PolicyAction.values()) {
			ResolvedPolicies resolved = resolve(action, carried(body));

			assertEquals(List.of(), resolved.unreadable(), action.value());
			ResolvedPolicy only = resolved.policies().get(CanonicalJson.policyDigest(body));
			assertEquals(CanonicalJson.canonicalPolicy(body), CanonicalJson.canonicalPolicy(only.body()), action.value());
			assertEquals(LOCATION, only.location());
		}
	}

	private static Stream<Arguments> labels() {
		Map<String, Object> bare = permissions("{\"action\": \"read\"}");
		return Stream.of(
				Arguments.of("odrl:uid", Map.of("odrl:uid", UID, "permission", List.of()), UID),
				Arguments.of("uid", Map.of("uid", UID, "permission", List.of()), UID),
				Arguments.of("@id", Map.of("@id", UID, "permission", List.of()), UID),
				Arguments.of("the ODRL uid IRI", Map.of("http://www.w3.org/ns/odrl/2/uid", UID), UID),
				Arguments.of("odrl:uid before @id", Map.of("@id", "urn:other", "odrl:uid", UID), UID),
				Arguments.of("a non-string uid", Map.of("odrl:uid", Map.of("@id", UID)),
						CanonicalJson.policyDigest(Map.of("odrl:uid", Map.of("@id", UID)))),
				Arguments.of("no uid", bare, CanonicalJson.policyDigest(bare)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("labels")
	void theLabelIsALiteralUidElseTheDigest(String name, Map<String, Object> body, String label) {
		assertEquals(List.of(label), resolve(READ, carried(body)).labels());
	}

	private static Stream<Arguments> unreadable() {
		return Stream.of(
				Arguments.of("null value", carried((Object) null), PolicyResolution.NOT_AN_OBJECT),
				Arguments.of("a string", carried("{\"permission\": []}"), PolicyResolution.NOT_AN_OBJECT),
				Arguments.of("a list", carried(List.of(Map.of())), PolicyResolution.NOT_AN_OBJECT),
				Arguments.of("a null entry", null, PolicyResolution.NULL_CARRIED_POLICY));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unreadable")
	void nullOrNonObjectIsUnreadableAtEveryAction(String name, CarriedPolicy policy, String reason) {
		Map<String, Object> readable = permissions("{\"action\": \"read\"}");
		for (PolicyAction action : PolicyAction.values()) {
			ResolvedPolicies resolved = resolve(action, policy, carried(OTHER_LOCATION, readable,
					PolicyBinding.ACCESS_POLICY));

			assertEquals(List.of(reason), resolved.unreadable().stream().map(UnreadablePolicy::reason).toList());
			assertEquals(1, resolved.policies().size(), "The readable neighbour still resolves.");
		}
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void equalBodiesOnTwoPathsAreOneEntryAtTheFirstLocation(PolicyAction action) {
		Map<String, Object> body = permissions("{\"action\": \"read\"}", "{\"action\": \"use\"}");

		ResolvedPolicies resolved = resolve(action, carried(LOCATION, body, PolicyBinding.ACCESS_POLICY),
				carried(OTHER_LOCATION, json(policy("\"permission\": [{\"action\": \"read\"}, {\"action\": \"use\"}]")),
						PolicyBinding.ACCESS_POLICY));

		assertEquals(1, resolved.policies().size());
		assertEquals(LOCATION, resolved.policies().values().iterator().next().location());
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void differentBodiesWithTheSameUidAreBothKeptInCarriedOrder(PolicyAction action) {
		Map<String, Object> first = json(policy("\"odrl:uid\": \"%s\", \"permission\": [{\"action\": \"read\"}]"
				.formatted(UID)));
		Map<String, Object> second = json(policy("\"odrl:uid\": \"%s\", \"permission\": [{\"action\": \"use\"}]"
				.formatted(UID)));

		ResolvedPolicies resolved = resolve(action, carried(LOCATION, first, PolicyBinding.ACCESS_POLICY),
				carried(OTHER_LOCATION, second, PolicyBinding.ACCESS_POLICY));

		assertEquals(List.of(), resolved.unreadable());
		assertEquals(List.of(CanonicalJson.policyDigest(first), CanonicalJson.policyDigest(second)),
				List.copyOf(resolved.policies().keySet()));
		assertEquals(List.of(UID, UID), resolved.labels());
	}

	private static Map<String, Object> withOperand(Object rightOperand, Map<String, Object> constraintLevel) {
		Map<String, Object> constraint = new HashMap<>(constraintLevel);
		constraint.put("leftOperand", "vc:country");
		constraint.put("rightOperand", rightOperand);
		Map<String, Object> rule = new HashMap<>(Map.of("action", "read", "constraint", constraint));
		return new HashMap<>(Map.of("odrl:uid", UID, "permission", new ArrayList<>(List.of(rule))));
	}

	private static Map<String, Object> withOperand(Object rightOperand) {
		return withOperand(rightOperand, Map.of());
	}

	private static Map<String, Object> nullValued(String key) {
		Map<String, Object> entry = new HashMap<>();
		entry.put(key, null);
		return entry;
	}

	private static Stream<Arguments> bodyPairs() {
		return Stream.of(
				Arguments.of("Integer and Long", withOperand(5), withOperand(5L), 1),
				Arguments.of("Integer and BigDecimal", withOperand(5), withOperand(BigDecimal.valueOf(5)), 1),
				Arguments.of("list and array", withOperand(List.of("DE", "AT")),
						withOperand(new String[]{"DE", "AT"}), 1),
				Arguments.of("a nested null key and its absence", withOperand("DE", nullValued("unit")),
						withOperand("DE"), 1),
				Arguments.of("a different value", withOperand(5), withOperand(6), 2),
				Arguments.of("a different list order", withOperand(List.of("DE", "AT")),
						withOperand(List.of("AT", "DE")), 2),
				Arguments.of("an empty list and an absent key", withOperand("DE", Map.of("unit", List.of())),
						withOperand("DE"), 2),
				Arguments.of("a null list element and a missing one", withOperand(Arrays.asList("DE", null)),
						withOperand(List.of("DE")), 2));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("bodyPairs")
	void onlyCanonicallyEqualBodiesCollapse(String name, Map<String, Object> body, Map<String, Object> other,
			int entries) {
		ResolvedPolicies resolved = resolve(READ, carried(LOCATION, body, PolicyBinding.ACCESS_POLICY),
				carried(OTHER_LOCATION, other, PolicyBinding.ACCESS_POLICY));

		assertEquals(List.of(), resolved.unreadable());
		assertEquals(entries, resolved.policies().size());
	}

	private static Stream<Arguments> bindings() {
		return Stream.of(
				Arguments.of(READ, true, 2),
				Arguments.of(READ, false, 1),
				Arguments.of(USE, true, 1),
				Arguments.of(USE, false, 1));
	}

	@ParameterizedTest(name = "{0}, legacy-bindings={1}")
	@MethodSource("bindings")
	void aLegacyBindingIsReadOnlyAtReadWhileLegacyBindingsAreOn(PolicyAction action, boolean legacyBindings,
			int expected) {
		List<CarriedPolicy> carried = List.of(
				carried(LOCATION, permissions("{\"action\": \"use\"}"), PolicyBinding.ACCESS_POLICY),
				carried(OTHER_LOCATION, permissions("{\"action\": \"read\"}"), PolicyBinding.LEGACY_VISIBILITY));

		assertEquals(expected, PolicyResolution.resolve(carried, action, legacyBindings).policies().size());
	}

	private static Stream<Arguments> sameBodyUnderBothBindings() {
		return Stream.of(
				Arguments.of(USE, true, true),
				Arguments.of(USE, true, false),
				Arguments.of(READ, false, true),
				Arguments.of(READ, false, false),
				Arguments.of(READ, true, true),
				Arguments.of(READ, true, false));
	}

	@ParameterizedTest(name = "{0}, legacy-bindings={1}, legacy first={2}")
	@MethodSource("sameBodyUnderBothBindings")
	void aBodyUnderBothBindingsIsOneEntryWithTheAccessPolicyLocation(PolicyAction action, boolean legacyBindings,
			boolean legacyFirst) {
		Map<String, Object> body = permissions("{\"action\": \"read\"}", "{\"action\": \"use\"}");
		CarriedPolicy legacy = carried(OTHER_LOCATION, body, PolicyBinding.LEGACY_VISIBILITY);
		CarriedPolicy access = carried(LOCATION, body, PolicyBinding.ACCESS_POLICY);

		ResolvedPolicies resolved = PolicyResolution.resolve(
				legacyFirst ? List.of(legacy, access) : List.of(access, legacy), action, legacyBindings);

		assertEquals(1, resolved.policies().size());
		assertEquals(LOCATION, resolved.policies().values().iterator().next().location());
	}

	@Test
	void emptiness() {
		assertTrue(resolve(READ).isEmpty());
		assertTrue(ResolvedPolicies.NONE.isEmpty());
		assertFalse(resolve(READ, carried("not a policy")).isEmpty(), "An unreadable policy is never empty.");
	}

	@Test
	void theResultIsUnmodifiable() {
		ResolvedPolicies resolved = resolve(READ, carried(permissions("{\"action\": \"read\"}")));

		assertThrows(UnsupportedOperationException.class, () -> resolved.policies().clear());
		assertThrows(UnsupportedOperationException.class,
				() -> resolved.policies().values().iterator().next().body().clear());
	}
}
