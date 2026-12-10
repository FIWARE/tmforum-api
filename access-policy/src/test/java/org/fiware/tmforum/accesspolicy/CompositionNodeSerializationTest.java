package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.serialize.ObjectSerializer;
import io.micronaut.core.type.Argument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trips {@link CompositionNode} through {@link DecisionCache#VALUE_SERIALIZER} with the deployed Jackson settings,
 * and checks the copy still unions with the original: on Redis a composed node has been through JSON, the root has not.
 */
class CompositionNodeSerializationTest {

	private static final Argument<CompositionNode> COMPOSITION_NODE = Argument.of(CompositionNode.class);
	private static final String POLICY_UID = "urn:uuid:3a1f9c2e-6b7d-4e8f-a0b1-c2d3e4f5a6b7";
	private static final String LOCATION = "accessPolicy[0]";
	private static final String COMPOSED_ID = "urn:ngsi-ld:ServiceSpecification:spec-1";
	private static final String EMPTY_LIST_KEY = "dspace:emptyList";
	private static final String EMPTY_MAP_KEY = "dspace:emptyMap";
	private static final int INTEGER = 42;
	private static final long LONG = 9_007_199_254_740_993L;
	private static final BigDecimal DECIMAL = new BigDecimal("12.75");

	private static ApplicationContext context;
	private static ObjectSerializer serializer;

	@BeforeAll
	static void startContext() throws ClassNotFoundException {
		context = ApplicationContext.run(CachedDecisionSerializationTest.DEPLOYED_JACKSON_CONFIGURATION);
		serializer = context.findOrInstantiateBean(
				Class.forName(DecisionCache.VALUE_SERIALIZER).asSubclass(ObjectSerializer.class)).orElseThrow();
	}

	@AfterAll
	static void stopContext() {
		context.close();
	}

	/** Every JSON value kind a policy may carry, plus null-valued keys at two depths and empty containers. */
	private static Map<String, Object> policy() {
		Map<String, Object> refinement = new LinkedHashMap<>();
		refinement.put("leftOperand", "dspace:amount");
		refinement.put("operator", "lteq");
		refinement.put("rightOperand", DECIMAL);
		refinement.put("dspace:unit", null);
		Map<String, Object> constraint = new LinkedHashMap<>();
		constraint.put("leftOperand", "vc:level");
		constraint.put("operator", "isAnyOf");
		constraint.put("rightOperand", List.of(INTEGER, LONG, true, List.of("gold", INTEGER)));
		constraint.put("refinement", refinement);
		constraint.put(EMPTY_LIST_KEY, List.of());
		constraint.put(EMPTY_MAP_KEY, Map.of());
		Map<String, Object> policy = new LinkedHashMap<>();
		policy.put("@context", "http://www.w3.org/ns/odrl.jsonld");
		policy.put("odrl:uid", POLICY_UID);
		policy.put("dspace:comment", null);
		policy.put("permission", List.of(Map.of("action", "read", "dspace:scope", "catalog",
				"constraint", constraint)));
		return policy;
	}

	private static CompositionNode node() {
		return node(PolicyBinding.ACCESS_POLICY);
	}

	private static CompositionNode node(PolicyBinding binding) {
		return new CompositionNode(List.of(new CarriedPolicy(LOCATION, policy(), binding)),
				List.of(new UnreadablePolicy(LOCATION, null, "not an object")),
				List.of(new CompositionNode.Reference(COMPOSED_ID, CompositionNode.class.getName())));
	}

	private static CompositionNode roundTripped() {
		return roundTripped(node());
	}

	private static CompositionNode roundTripped(CompositionNode node) {
		return serializer.deserialize(serializer.serialize(node).orElseThrow(), COMPOSITION_NODE).orElseThrow();
	}

	@ParameterizedTest
	@EnumSource(PolicyBinding.class)
	void keepsTheBinding(PolicyBinding binding) {
		assertEquals(binding, roundTripped(node(binding)).carried().getFirst().binding());
	}

	@Test
	void aNodeWithoutBindingFailsToBind() {
		String current = new String(serializer.serialize(node()).orElseThrow(), StandardCharsets.UTF_8);
		String bindingField = ",\"binding\":\"" + PolicyBinding.ACCESS_POLICY + "\"";
		assertTrue(current.contains(bindingField), current);
		byte[] previousRelease = current.replace(bindingField, "").getBytes(StandardCharsets.UTF_8);

		assertThrows(RuntimeException.class, () -> serializer.deserialize(previousRelease, COMPOSITION_NODE));
	}

	@Test
	void roundTripsCanonicallyEqual() {
		CompositionNode original = node();

		CompositionNode copy = roundTripped();

		assertEquals(original.unreadable(), copy.unreadable());
		assertEquals(original.composedOf(), copy.composedOf());
		assertEquals(original.carried().size(), copy.carried().size());
		for (int i = 0; i < original.carried().size(); i++) {
			assertEquals(original.carried().get(i).location(), copy.carried().get(i).location());
			assertEquals(CanonicalJson.canonicalPolicy((Map<?, ?>) original.carried().get(i).value()),
					CanonicalJson.canonicalPolicy(assertInstanceOf(Map.class, copy.carried().get(i).value())));
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void keepsEmptyContainers() {
		Map<String, Object> copy = (Map<String, Object>) roundTripped().carried().getFirst().value();
		Map<String, Object> permission = ((List<Map<String, Object>>) copy.get("permission")).getFirst();
		Map<String, Object> constraint = (Map<String, Object>) permission.get("constraint");

		assertEquals(List.of(), constraint.get(EMPTY_LIST_KEY));
		assertEquals(Map.of(), constraint.get(EMPTY_MAP_KEY));
	}

	@Test
	void theCopyUnionsWithTheOriginalWithoutACollision() {
		CarriedPolicy root = node().carried().getFirst();
		CarriedPolicy composed = roundTripped().carried().getFirst();

		ResolvedPolicies resolved = ScopedPolicyResolution.resolve(
				List.of(root, new CarriedPolicy(COMPOSED_ID + "#" + composed.location(), composed.value(),
						composed.binding())),
				PolicyAction.READ, true);

		assertEquals(List.of(POLICY_UID), List.copyOf(resolved.policies().keySet()));
		assertTrue(resolved.unreadable().isEmpty(), resolved.unreadable().toString());
	}
}
