package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Decides whether a policy's verdict may depend on the resource, so a cached decision is only shared across resources
 * for policies proven subject-only. Fail-safe: whatever this cannot prove subject-side counts as resource-side. Its
 * vocabulary is {@code access-policy.resource-constraints}, read once at startup.
 */
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public final class ResourceConstraintDetector {

	static final String ODRL_NAMESPACE = "http://www.w3.org/ns/odrl/2/";

	private static final String TARGET = "target";
	private static final String RIGHT_OPERAND_REFERENCE = "rightOperandReference";
	// The parent policy named by inheritFrom may carry a target this detector never sees.
	private static final String INHERIT_FROM = "inheritFrom";
	private static final Set<String> RESOURCE_KEYS = Set.of(TARGET, RIGHT_OPERAND_REFERENCE, INHERIT_FROM);
	private static final String LEFT_OPERAND = "leftOperand";
	private static final Set<String> RULE_TYPES = Set.of("permission", "prohibition", "obligation");
	private static final String ACTION = "action";

	private final Vocabulary vocabulary;

	@Inject
	public ResourceConstraintDetector(AccessPolicyProperties properties) {
		this(Vocabulary.of(properties.getResourceConstraints()));
	}

	ResourceConstraintDetector(Vocabulary vocabulary) {
		this.vocabulary = Objects.requireNonNull(vocabulary, "vocabulary");
	}

	/** True unless {@code policy} provably constrains only the subject, whatever the action; never throws. */
	boolean constrainsResource(Map<String, Object> policy) {
		if (policy == null) {
			return true;
		}
		try {
			JsonLdKeys.Bindings bindings = collectContexts(policy, vocabulary);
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
	boolean constrainsResourceFor(Map<String, Object> policy, PolicyAction action) {
		if (policy == null) {
			return true;
		}
		try {
			JsonLdKeys.Bindings bindings = collectContexts(policy, vocabulary);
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
	 * Whether the {@code use} check refuses {@code policy} as resource-side: only its {@code use}-applicable rules
	 * count under {@code pdp.matches-action}, else every rule; never throws.
	 */
	boolean refusedAtUse(Map<String, Object> policy, boolean matchesAction) {
		return matchesAction ? constrainsResourceFor(policy, PolicyAction.USE) : constrainsResource(policy);
	}

	/** {@link #refusedAtUse(Map, boolean)} over {@code vocabulary}, for callers outside the API (the migrator). */
	public static boolean refusedAtUse(Map<String, Object> policy, boolean matchesAction, Vocabulary vocabulary) {
		return new ResourceConstraintDetector(vocabulary).refusedAtUse(policy, matchesAction);
	}

	/**
	 * The top-level permission, prohibition and obligation rules that can apply to {@code action}: those whose
	 * {@code action} is absent, not a plain string, or {@code action} in compact, prefixed or expanded form. Under a
	 * context this cannot read every rule is kept. Throws on a body it cannot walk.
	 */
	public static List<Rule> applicableRules(Map<String, Object> policy, PolicyAction action, Vocabulary vocabulary) {
		return applicableRules(policy, action, collectContexts(policy, vocabulary));
	}

	private static JsonLdKeys.Bindings collectContexts(Map<String, Object> policy, Vocabulary vocabulary) {
		return JsonLdKeys.collectContexts(policy, vocabulary.prefixes(), vocabulary.trustedRemoteContexts());
	}

	private static List<Rule> applicableRules(Map<String, Object> policy, PolicyAction action,
			JsonLdKeys.Bindings bindings) {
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

	private static boolean applies(Object rule, PolicyAction action, JsonLdKeys.Bindings bindings) {
		if (!(rule instanceof Map<?, ?> map)) {
			return true;
		}
		List<Object> actions = new ArrayList<>();
		map.forEach((key, value) -> {
			String iri = JsonLdKeys.expandKey(String.valueOf(key), bindings);
			if (ACTION.equals(iri) || (ODRL_NAMESPACE + ACTION).equals(iri)) {
				actions.add(value);
			}
		});
		return actions.isEmpty() || actions.stream().anyMatch(value -> !(value instanceof String name)
				|| names(JsonLdKeys.expandKey(name, bindings), action));
	}

	// An action name that cannot be expanded may be any action: an unresolvable term, or a compact IRI whose prefix
	// nothing binds (odrl:use once a configured prefix table has dropped odrl), which expandKey returns unchanged.
	private static boolean names(String iri, PolicyAction action) {
		return iri == null || JsonLdKeys.isUnexpandedCompactIri(iri) || iri.equals(action.value())
				|| iri.equals(ODRL_NAMESPACE + action.value());
	}

	private static boolean isRuleKey(String key, JsonLdKeys.Bindings bindings) {
		return ruleType(key, bindings) != null;
	}

	/** The ODRL rule type a top-level key names, bare or in the ODRL namespace; null for any other key. */
	private static String ruleType(String key, JsonLdKeys.Bindings bindings) {
		String iri = JsonLdKeys.expandKey(key, bindings);
		if (iri == null) {
			return null;
		}
		String name = JsonLdKeys.localName(iri);
		return RULE_TYPES.contains(name) && (iri.equals(name) || iri.equals(ODRL_NAMESPACE + name)) ? name : null;
	}

	private static boolean opaque(JsonLdKeys.Bindings bindings) {
		return bindings.untrustedRemoteContext() || bindings.vocab();
	}

	private boolean constrainsResource(Object node, JsonLdKeys.Bindings bindings) {
		if (node instanceof List<?> list) {
			return list.stream().anyMatch(element -> constrainsResource(element, bindings));
		}
		if (!(node instanceof Map<?, ?> map)) {
			return false;
		}
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (JsonLdKeys.CONTEXT.equals(key)) {
				continue;
			}
			String iri = JsonLdKeys.expandKey(key, bindings);
			if (iri == null) {
				return true;
			}
			String localName = JsonLdKeys.localName(iri);
			if (RESOURCE_KEYS.contains(localName)) {
				return true;
			}
			if (LEFT_OPERAND.equals(localName) && !vocabulary.isSubjectSide(
					JsonLdKeys.expand(JsonLdKeys.operandIri(entry.getValue()), bindings))) {
				return true;
			}
			if (constrainsResource(entry.getValue(), bindings)) {
				return true;
			}
		}
		return false;
	}

	/** One top-level rule: {@code type} is {@code permission}, {@code prohibition} or {@code obligation}. */
	public record Rule(String type, Object body) {
	}

	/**
	 * The vocabulary a policy is read with: default prefixes, the remote contexts read as harmless, and the left
	 * operands (single IRIs or whole namespaces) that constrain only the subject.
	 */
	public record Vocabulary(Map<String, String> prefixes, Set<String> trustedRemoteContexts,
			Set<String> subjectSideOperands, Set<String> subjectSideNamespaces) {

		public static final Vocabulary DEFAULTS = of(new AccessPolicyProperties.ResourceConstraints());

		public Vocabulary {
			prefixes = Map.copyOf(prefixes);
			trustedRemoteContexts = Set.copyOf(trustedRemoteContexts);
			subjectSideOperands = Set.copyOf(subjectSideOperands);
			subjectSideNamespaces = Set.copyOf(subjectSideNamespaces);
		}

		/** The vocabulary {@code access-policy.resource-constraints} configures. */
		public static Vocabulary of(AccessPolicyProperties.ResourceConstraints configuration) {
			return new Vocabulary(configuration.getPrefixes(), configuration.getTrustedRemoteContexts(),
					configuration.getSubjectSideOperands(), configuration.getSubjectSideNamespaces());
		}

		private boolean isSubjectSide(String iri) {
			return iri != null && (subjectSideOperands.contains(iri) || subjectSideNamespaces.stream()
					.anyMatch(namespace -> iri.startsWith(namespace) && iri.length() > namespace.length()));
		}
	}

	/**
	 * The JSON-LD key expansion the policy readers share: inline contexts merged per policy, compact IRIs and the
	 * configured prefixes. Never fetches a remote context; it only records whether one is trusted.
	 */
	private static final class JsonLdKeys {

		static final String CONTEXT = "@context";
		static final String ID = "@id";
		static final String KEYWORD_MARKER = "@";

		private static final List<String> ABSOLUTE_IRI_SCHEMES = List.of("http://", "https://");
		private static final String IMPORT = "@import";
		private static final String VOCAB = "@vocab";
		private static final String REVERSE = "@reverse";
		// Bounds term-to-term chains, which also stops a cyclic context.
		private static final int MAX_EXPANSION_DEPTH = 8;
		private static final char COMPACT_IRI_SEPARATOR = ':';
		private static final String LOCAL_NAME_SEPARATORS = "#/:";

		private JsonLdKeys() {
		}

		/**
		 * The bindings of every inline context anywhere in {@code node}, merged regardless of scope, over the default
		 * {@code prefixes}; a remote context outside {@code trustedRemoteContexts} makes them opaque.
		 */
		static Bindings collectContexts(Object node, Map<String, String> prefixes, Set<String> trustedRemoteContexts) {
			Bindings bindings = new Bindings(prefixes, trustedRemoteContexts);
			collectContexts(node, bindings);
			return bindings;
		}

		private static void collectContexts(Object node, Bindings bindings) {
			if (node instanceof List<?> list) {
				list.forEach(element -> collectContexts(element, bindings));
			} else if (node instanceof Map<?, ?> map) {
				map.forEach((key, value) -> {
					if (CONTEXT.equals(key)) {
						readContext(value, bindings);
					} else {
						collectContexts(value, bindings);
					}
				});
			}
		}

		private static void readContext(Object context, Bindings bindings) {
			if (context instanceof String remote) {
				bindings.untrustedRemoteContext |= !bindings.trustedRemoteContexts.contains(remote);
			} else if (context instanceof List<?> list) {
				list.forEach(element -> readContext(element, bindings));
			} else if (context instanceof Map<?, ?> definitions) {
				definitions.forEach((key, definition) -> {
					String term = String.valueOf(key);
					if (IMPORT.equals(term)) {
						readContext(definition, bindings);
					} else if (VOCAB.equals(term)) {
						bindings.vocab |= definition != null;
					} else if (!term.startsWith(KEYWORD_MARKER)) {
						if (!onlyTypesCompactIri(term, definition)) {
							bindings.bind(term, definitionIri(definition));
						}
						if (definition instanceof Map<?, ?> expanded) {
							readContext(expanded.get(CONTEXT), bindings);
						}
					}
				});
			}
		}

		// {"odrl:target": {"@type": "@id"}} keeps the compact IRI's own expansion, so it binds nothing.
		private static boolean onlyTypesCompactIri(String term, Object definition) {
			return term.indexOf(COMPACT_IRI_SEPARATOR) > 0 && definition instanceof Map<?, ?> expanded
					&& !expanded.containsKey(ID) && !expanded.containsKey(REVERSE);
		}

		private static String definitionIri(Object definition) {
			if (definition instanceof String iri) {
				return iri;
			}
			if (definition instanceof Map<?, ?> expanded && expanded.get(ID) instanceof String iri) {
				return iri;
			}
			return null;
		}

		/**
		 * An IRI-valued operand: a string, {@code {"@id": …}} or a single-element list of either, since expanded JSON-LD
		 * wraps every value in a list. Null for any other shape.
		 */
		static String operandIri(Object operand) {
			if (operand instanceof List<?> list && list.size() == 1) {
				return operandIri(list.getFirst());
			}
			if (operand instanceof String iri) {
				return iri;
			}
			if (operand instanceof Map<?, ?> reference && reference.get(ID) instanceof String iri) {
				return iri;
			}
			return null;
		}

		/** True for a name with a colon that is no absolute http(s) IRI, such as a compact IRI with an unbound prefix. */
		static boolean isUnexpandedCompactIri(String iri) {
			return iri.indexOf(COMPACT_IRI_SEPARATOR) >= 0 && ABSOLUTE_IRI_SCHEMES.stream().noneMatch(iri::startsWith);
		}

		/** Expands an IRI-valued operand; null for anything without a colon or under an untrusted context. */
		static String expand(String iri, Bindings bindings) {
			if (iri == null || ABSOLUTE_IRI_SCHEMES.stream().anyMatch(iri::startsWith)) {
				return iri;
			}
			int separator = iri.indexOf(COMPACT_IRI_SEPARATOR);
			// A context term named like the compact IRI itself would override the prefix expansion.
			if (separator < 0 || bindings.untrustedRemoteContext || bindings.isBound(iri)) {
				return null;
			}
			String namespace = bindings.resolvePrefix(iri.substring(0, separator));
			return namespace == null ? null : namespace + iri.substring(separator + 1);
		}

		/**
		 * Expands a key the way a JSON-LD processor would, so a prefix that splits a key's IRI cannot hide it. An unbound
		 * bare term comes back unchanged; null when the key cannot be expanded (an unresolvable term, or a long chain).
		 */
		static String expandKey(String key, Bindings bindings) {
			return expandKey(key, bindings, 0);
		}

		private static String expandKey(String key, Bindings bindings, int depth) {
			if (key == null || depth > MAX_EXPANSION_DEPTH) {
				return null;
			}
			if (key.startsWith(KEYWORD_MARKER) || ABSOLUTE_IRI_SCHEMES.stream().anyMatch(key::startsWith)) {
				return key;
			}
			if (bindings.isBound(key)) {
				return expandKey(bindings.definition(key), bindings, depth + 1);
			}
			int separator = key.indexOf(COMPACT_IRI_SEPARATOR);
			if (separator < 0) {
				return key;
			}
			String prefix = key.substring(0, separator);
			String suffix = key.substring(separator + 1);
			if (bindings.isBound(prefix)) {
				String namespace = expandKey(bindings.definition(prefix), bindings, depth + 1);
				return namespace == null ? null : namespace + suffix;
			}
			String namespace = bindings.prefixes.get(prefix);
			// An unbound, non-default prefix is an IRI scheme (urn:, did:), so the key is already absolute.
			return namespace == null ? key : namespace + suffix;
		}

		static String localName(String key) {
			int lastSeparator = -1;
			for (char separator : LOCAL_NAME_SEPARATORS.toCharArray()) {
				lastSeparator = Math.max(lastSeparator, key.lastIndexOf(separator));
			}
			return key.substring(lastSeparator + 1);
		}

		/** The term bindings of every inline context in one policy, merged regardless of scope. */
		static final class Bindings {
			private final Map<String, String> terms = new HashMap<>();
			private final Set<String> unresolvable = new HashSet<>();
			private final Map<String, String> prefixes;
			private final Set<String> trustedRemoteContexts;
			private boolean untrustedRemoteContext;
			private boolean vocab;

			private Bindings(Map<String, String> prefixes, Set<String> trustedRemoteContexts) {
				this.prefixes = prefixes;
				this.trustedRemoteContexts = trustedRemoteContexts;
			}

			void bind(String term, String iri) {
				if (iri == null) {
					unresolvable.add(term);
					return;
				}
				String previous = terms.putIfAbsent(term, iri);
				if (previous != null && !previous.equals(iri)) {
					unresolvable.add(term);
				}
			}

			/** The IRI a term is bound to; null if unbound or unresolvable. */
			String definition(String term) {
				return unresolvable.contains(term) ? null : terms.get(term);
			}

			boolean isBound(String term) {
				return terms.containsKey(term) || unresolvable.contains(term);
			}

			String resolvePrefix(String prefix) {
				if (unresolvable.contains(prefix)) {
					return null;
				}
				return terms.getOrDefault(prefix, prefixes.get(prefix));
			}

			boolean untrustedRemoteContext() {
				return untrustedRemoteContext;
			}

			boolean vocab() {
				return vocab;
			}
		}
	}
}
