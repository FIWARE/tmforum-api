package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.accesspolicy.JsonLdKeys.Bindings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.fiware.tmforum.accesspolicy.JsonLdKeys.CONTEXT;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.DSPACE_NAMESPACE;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.ODRL_NAMESPACE;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.collectContexts;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.expand;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.expandKey;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.localName;
import static org.fiware.tmforum.accesspolicy.JsonLdKeys.operandIri;

/**
 * Decides whether a policy's verdict may depend on the resource, so a cached decision is only shared across resources
 * for policies proven subject-only. Fail-safe: whatever this cannot prove subject-side counts as resource-side.
 */
public final class ResourceConstraintDetector {

	static final String VC_NAMESPACE = JsonLdKeys.VC_NAMESPACE;

	// POLICY_EXAMPLES.md § Vocabulary; besides these, every IRI in VC_NAMESPACE is subject-side.
	private static final Set<String> SUBJECT_SIDE_IRIS = Set.of(
			DSPACE_NAMESPACE + "membershipType",
			DSPACE_NAMESPACE + "scope",
			ODRL_NAMESPACE + "spatial");

	private static final String TARGET = "target";
	private static final String RIGHT_OPERAND_REFERENCE = "rightOperandReference";
	// The parent policy named by inheritFrom may carry a target this detector never sees.
	private static final String INHERIT_FROM = "inheritFrom";
	private static final Set<String> RESOURCE_KEYS = Set.of(TARGET, RIGHT_OPERAND_REFERENCE, INHERIT_FROM);
	private static final String LEFT_OPERAND = "leftOperand";
	private static final Set<String> RULE_TYPES = Set.of("permission", "prohibition", "obligation");
	private static final String ACTION = "action";

	private ResourceConstraintDetector() {
	}

	/** True unless {@code policy} provably constrains only the subject, whatever the action; never throws. */
	static boolean constrainsResource(Map<String, Object> policy) {
		if (policy == null) {
			return true;
		}
		try {
			Bindings bindings = collectContexts(policy);
			// A context this code cannot read could alias any key, even a bare one, to a resource key.
			return opaque(bindings) || constrainsResource(policy, bindings);
		} catch (RuntimeException e) {
			return true;
		}
	}

	/**
	 * {@link #constrainsResource(Map)} over the policy-level keys and the rules {@link #applicableRules} keeps for
	 * {@code action}, so a rule for another action cannot make the policy resource-side; never throws.
	 */
	static boolean constrainsResourceFor(Map<String, Object> policy, PolicyAction action) {
		if (policy == null) {
			return true;
		}
		try {
			Bindings bindings = collectContexts(policy, Vocabulary.DEFAULTS.prefixes(),
					Vocabulary.DEFAULTS.trustedRemoteContexts());
			if (opaque(bindings)) {
				return true;
			}
			Map<Object, Object> policyLevel = new LinkedHashMap<>(policy);
			policyLevel.keySet().removeIf(key -> isRuleKey(String.valueOf(key), bindings));
			return constrainsResource(policyLevel, bindings) || applicableRules(policy, action, bindings).stream()
					.anyMatch(rule -> !(rule.body() instanceof Map<?, ?>) || constrainsResource(rule.body(), bindings));
		} catch (RuntimeException e) {
			return true;
		}
	}

	/**
	 * The top-level permission, prohibition and obligation rules that can apply to {@code action}: those whose
	 * {@code action} is absent, not a plain string, or {@code action} in compact, prefixed or expanded form. Under a
	 * context this cannot read every rule is kept. Throws on a body it cannot walk.
	 */
	public static List<Rule> applicableRules(Map<String, Object> policy, PolicyAction action, Vocabulary vocabulary) {
		return applicableRules(policy, action,
				collectContexts(policy, vocabulary.prefixes(), vocabulary.trustedRemoteContexts()));
	}

	private static List<Rule> applicableRules(Map<String, Object> policy, PolicyAction action, Bindings bindings) {
		List<Rule> rules = new ArrayList<>();
		policy.forEach((key, value) -> {
			String type = ruleType(key, bindings);
			if (type == null) {
				return;
			}
			List<?> elements = value instanceof List<?> list ? list : List.of(value);
			elements.stream()
					.filter(rule -> opaque(bindings) || applies(rule, action, bindings))
					.forEach(rule -> rules.add(new Rule(type, rule)));
		});
		return rules;
	}

	private static boolean applies(Object rule, PolicyAction action, Bindings bindings) {
		if (!(rule instanceof Map<?, ?> map)) {
			return true;
		}
		List<Object> actions = new ArrayList<>();
		map.forEach((key, value) -> {
			String iri = expandKey(String.valueOf(key), bindings);
			if (ACTION.equals(iri) || (ODRL_NAMESPACE + ACTION).equals(iri)) {
				actions.add(value);
			}
		});
		return actions.isEmpty() || actions.stream().anyMatch(value -> !(value instanceof String name)
				|| names(expandKey(name, bindings), action));
	}

	// an action name that cannot be expanded may be any action
	private static boolean names(String iri, PolicyAction action) {
		return iri == null || iri.equals(action.value()) || iri.equals(ODRL_NAMESPACE + action.value());
	}

	private static boolean isRuleKey(String key, Bindings bindings) {
		return ruleType(key, bindings) != null;
	}

	/** The ODRL rule type a top-level key names, bare or in the ODRL namespace; null for any other key. */
	private static String ruleType(String key, Bindings bindings) {
		String iri = expandKey(key, bindings);
		if (iri == null) {
			return null;
		}
		String name = localName(iri);
		return RULE_TYPES.contains(name) && (iri.equals(name) || iri.equals(ODRL_NAMESPACE + name)) ? name : null;
	}

	private static boolean opaque(Bindings bindings) {
		return bindings.untrustedRemoteContext() || bindings.vocab();
	}

	private static boolean constrainsResource(Object node, Bindings bindings) {
		if (node instanceof List<?> list) {
			return list.stream().anyMatch(element -> constrainsResource(element, bindings));
		}
		if (!(node instanceof Map<?, ?> map)) {
			return false;
		}
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (CONTEXT.equals(key)) {
				continue;
			}
			String iri = expandKey(key, bindings);
			if (iri == null) {
				return true;
			}
			String localName = localName(iri);
			if (RESOURCE_KEYS.contains(localName)) {
				return true;
			}
			if (LEFT_OPERAND.equals(localName) && !isSubjectSide(expand(operandIri(entry.getValue()), bindings))) {
				return true;
			}
			if (constrainsResource(entry.getValue(), bindings)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isSubjectSide(String iri) {
		return iri != null && ((iri.startsWith(VC_NAMESPACE) && iri.length() > VC_NAMESPACE.length())
				|| SUBJECT_SIDE_IRIS.contains(iri));
	}

	/** One top-level rule: {@code type} is {@code permission}, {@code prohibition} or {@code obligation}. */
	public record Rule(String type, Object body) {
	}

	/** The JSON-LD expansion vocabulary: default prefixes and the remote contexts read as harmless. */
	public record Vocabulary(Map<String, String> prefixes, Set<String> trustedRemoteContexts) {

		public static final Vocabulary DEFAULTS = new Vocabulary(JsonLdKeys.DEFAULT_PREFIXES,
				JsonLdKeys.TRUSTED_REMOTE_CONTEXTS);

		public Vocabulary {
			prefixes = Map.copyOf(prefixes);
			trustedRemoteContexts = Set.copyOf(trustedRemoteContexts);
		}
	}
}
