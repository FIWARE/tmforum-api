package org.fiware.tmforum.migration.postgresql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A frozen port of the previous release's reader of one carried policy ({@code ScopedPolicyResolution.read} and its
 * {@code JsonLdKeys}), so the dry run can say how the previous release treated a body that is now forwarded whole.
 * Uses that release's fixed vocabulary, never the configured one, and never feeds an access decision. Not reproduced:
 * {@code CONFLICTING_UID}, which depends on the other policies of the entity's composition.
 */
final class LegacyPolicyReader {

	private static final String DSPACE_NAMESPACE = "https://w3id.org/dspace/2024/1/";
	private static final String VC_NAMESPACE = "https://w3id.org/fiware/dsc/vc#";
	private static final String ODRL_NAMESPACE = "http://www.w3.org/ns/odrl/2/";
	private static final String ODRL_CONTEXT = "http://www.w3.org/ns/odrl.jsonld";
	private static final String DSPACE_CONTEXT = DSPACE_NAMESPACE + "context.json";
	private static final Map<String, String> DEFAULT_PREFIXES = Map.of(
			"vc", VC_NAMESPACE,
			"dspace", DSPACE_NAMESPACE,
			"odrl", ODRL_NAMESPACE);
	private static final Set<String> TRUSTED_REMOTE_CONTEXTS = Set.of(ODRL_CONTEXT, DSPACE_CONTEXT);

	private static final String CONTEXT = "@context";
	private static final String ID = "@id";
	private static final String TYPE = "@type";
	private static final String VALUE = "@value";
	private static final String IMPORT = "@import";
	private static final String VOCAB = "@vocab";
	private static final String REVERSE = "@reverse";
	private static final String KEYWORD_MARKER = "@";
	private static final List<String> ABSOLUTE_IRI_SCHEMES = List.of("http://", "https://");
	private static final int MAX_EXPANSION_DEPTH = 8;
	private static final char COMPACT_IRI_SEPARATOR = ':';
	private static final String LOCAL_NAME_SEPARATORS = "#/:";

	private static final String ODRL_UID = ODRL_NAMESPACE + "uid";
	private static final Set<String> RULE_IRIS = Set.of(
			ODRL_NAMESPACE + "permission",
			ODRL_NAMESPACE + "prohibition",
			ODRL_NAMESPACE + "obligation");
	private static final String ODRL_INHERIT_FROM = ODRL_NAMESPACE + "inheritFrom";
	private static final String DSPACE_SCOPE = DSPACE_NAMESPACE + "scope";
	private static final String SCOPE = "scope";
	private static final String CATALOG_SCOPE = "catalog";
	private static final Set<String> KNOWN_SCOPES = Set.of(CATALOG_SCOPE, "contract.negotiation", "transfer.process");
	private static final String LEFT_OPERAND = "leftOperand";
	private static final Set<String> POLICY_KEYWORDS = Set.of(CONTEXT, ID, TYPE);
	private static final Set<String> RULE_KEYWORDS = Set.of(ID, TYPE);
	// the property terms of odrl.jsonld the previous release bound to odrl:<term>
	private static final Set<String> ODRL_PROPERTY_TERMS = Set.of(
			"profile", "inheritFrom", "conflict", "relation", "hasPolicy", "target", "output", "partOf", "source",
			"function", "assignee", "assigner", "assigneeOf", "assignerOf", "attributedParty", "attributingParty",
			"compensatedParty", "compensatingParty", "consentingParty", "consentedParty", "informedParty",
			"informingParty", "trackingParty", "trackedParty", "contractingParty", "contractedParty", "action",
			"includedIn", "implies", "permission", "prohibition", "obligation", "duty", "consequence", "remedy",
			"constraint", "refinement", "operator", "rightOperand", "rightOperandReference", "leftOperand", "unit",
			"status", "and", "or", "xone", "andSequence");
	private static final Map<String, String> ODRL_CONTEXT_ALIASES = Map.of(
			"uid", ID,
			"type", TYPE,
			"dataType", ODRL_NAMESPACE + "datatype");
	private static final Map<String, String> ODRL_CONTEXT_TERMS = Stream.concat(
					ODRL_PROPERTY_TERMS.stream().map(term -> Map.entry(term, ODRL_NAMESPACE + term)),
					ODRL_CONTEXT_ALIASES.entrySet().stream())
			.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

	static final String NO_UID = "the policy has no odrl:uid";
	static final String UNREADABLE_UID = "the policy's odrl:uid is not a single IRI";
	static final String UNTRUSTED_CONTEXT = "the policy names an untrusted remote @context";
	static final String VOCAB_CONTEXT = "the policy's @context sets @vocab";
	static final String UNINTERPRETED_KEY = "uninterpreted key '%s'";
	static final String KEYWORD_NOT_ALLOWED = "keyword '%s' is not allowed here";
	static final String RULE_NOT_OBJECT = "a rule is neither an object nor a list of objects";
	static final String KEYWORD_ONLY_RULE = "a rule holds nothing but keywords";
	static final String WRONG_SCOPE_IRI = "a rule's scope key '%s' is not " + DSPACE_SCOPE;
	static final String INHERITED_RULES = "the policy inherits rules through odrl:inheritFrom";
	static final String SCOPE_GIVEN_TWICE = "a rule declares its scope twice";
	static final String UNREADABLE_SCOPE = "a rule's scope is not a single string";
	static final String UNKNOWN_SCOPE = "unknown scope value '%s'";
	static final String MISPLACED_SCOPE = "scope key '%s' outside a top-level rule";
	static final String UNREADABLE_LEFT_OPERAND = "a leftOperand is not a single IRI";
	static final String SCOPE_LEFT_OPERAND = "scope used as a leftOperand";
	static final String UNEXPECTED = "unexpected failure: ";
	static final String UNSCOPED = "unscoped";
	static final String IGNORED_RULES = "%d of %d rules not scoped catalog (%s)";
	static final String WHOLE_BODY_IGNORED = "; the body had no effect at read";

	private LegacyPolicyReader() {
	}

	/** Why the previous release failed closed on {@code policy}; empty when it could read it. */
	static Optional<String> unreadable(Map<?, ?> policy) {
		try {
			read(policy);
			return Optional.empty();
		} catch (Unreadable e) {
			return Optional.of(e.getMessage());
		} catch (RuntimeException e) {
			return Optional.of(UNEXPECTED + e);
		}
	}

	/**
	 * Which rules of a readable {@code policy} the previous release dropped at {@code catalog} ({@code read}): unscoped
	 * ones and those of another scope, which now reach the PDP. Empty when every rule was {@code catalog}-scoped, and
	 * for a body {@link #unreadable} rejects.
	 */
	static Optional<String> ignoredRules(Map<?, ?> policy) {
		List<String> scopes;
		try {
			scopes = read(policy);
		} catch (RuntimeException e) {
			return Optional.empty();
		}
		List<String> ignored = scopes.stream().filter(scope -> !CATALOG_SCOPE.equals(scope)).toList();
		if (ignored.isEmpty()) {
			return Optional.empty();
		}
		String reason = IGNORED_RULES.formatted(ignored.size(), scopes.size(),
				String.join(", ", new LinkedHashSet<>(ignored)));
		return Optional.of(ignored.size() == scopes.size() ? reason + WHOLE_BODY_IGNORED : reason);
	}

	/** The scope of every rule, {@link #UNSCOPED} for none; throws {@link Unreadable} where the old reader failed. */
	private static List<String> read(Map<?, ?> policy) {
		Bindings bindings = collectContexts(policy);
		if (uid(policy, bindings) == null) {
			throw new Unreadable(NO_UID);
		}
		// Such a context could alias any key, even a bare one, to a rule or to dspace:scope.
		if (bindings.untrustedRemoteContext) {
			throw new Unreadable(UNTRUSTED_CONTEXT);
		}
		if (bindings.vocab) {
			throw new Unreadable(VOCAB_CONTEXT);
		}
		List<String> scopes = new ArrayList<>();
		for (Map.Entry<?, ?> entry : policy.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (CONTEXT.equals(key)) {
				continue;
			}
			String iri = interpretedKey(key, bindings);
			if (isKeyword(iri)) {
				requireAllowed(iri, POLICY_KEYWORDS);
			} else if (RULE_IRIS.contains(iri)) {
				scopes.addAll(ruleScopes(entry.getValue(), bindings));
			} else if (ODRL_INHERIT_FROM.equals(iri)) {
				throw new Unreadable(INHERITED_RULES);
			} else {
				checkNested(key, entry.getValue(), bindings);
			}
		}
		return scopes;
	}

	// odrl:uid first, else @id (which odrl.jsonld's bare uid aliases); several keys must agree.
	private static String uid(Map<?, ?> policy, Bindings bindings) {
		List<String> uids = new ArrayList<>();
		List<String> ids = new ArrayList<>();
		policy.forEach((key, value) -> {
			String iri = interpret(String.valueOf(key), bindings);
			if (ODRL_UID.equals(iri)) {
				uids.add(operandIri(value));
			} else if (ID.equals(iri)) {
				ids.add(operandIri(value));
			}
		});
		List<String> chosen = uids.isEmpty() ? ids : uids;
		if (chosen.isEmpty()) {
			return null;
		}
		if (chosen.contains(null) || new HashSet<>(chosen).size() > 1) {
			throw new Unreadable(UNREADABLE_UID);
		}
		return chosen.getFirst();
	}

	private static List<String> ruleScopes(Object value, Bindings bindings) {
		List<?> elements = value instanceof Map<?, ?> ? List.of(value) : value instanceof List<?> list ? list : null;
		if (elements == null) {
			throw new Unreadable(RULE_NOT_OBJECT);
		}
		List<String> scopes = new ArrayList<>();
		for (Object element : elements) {
			if (!(element instanceof Map<?, ?> rule)) {
				throw new Unreadable(RULE_NOT_OBJECT);
			}
			scopes.add(scope(rule, bindings));
		}
		return scopes;
	}

	private static String scope(Map<?, ?> rule, Bindings bindings) {
		String scope = UNSCOPED;
		boolean scoped = false;
		boolean holdsTerm = false;
		for (Map.Entry<?, ?> entry : rule.entrySet()) {
			String key = String.valueOf(entry.getKey());
			String iri = interpretedKey(key, bindings);
			if (isKeyword(iri)) {
				requireAllowed(iri, RULE_KEYWORDS);
				continue;
			}
			holdsTerm = true;
			if (!SCOPE.equals(localName(key, iri))) {
				checkNested(key, entry.getValue(), bindings);
				continue;
			}
			if (!DSPACE_SCOPE.equals(iri)) {
				throw new Unreadable(WRONG_SCOPE_IRI.formatted(key));
			}
			if (scoped) {
				throw new Unreadable(SCOPE_GIVEN_TWICE);
			}
			scoped = true;
			scope = scopeValue(entry.getValue());
			if (!KNOWN_SCOPES.contains(scope)) {
				throw new Unreadable(UNKNOWN_SCOPE.formatted(scope));
			}
		}
		if (!holdsTerm) {
			throw new Unreadable(KEYWORD_ONLY_RULE);
		}
		return scope;
	}

	private static String scopeValue(Object value) {
		if (value instanceof List<?> list && list.size() == 1) {
			return scopeValue(list.getFirst());
		}
		if (value instanceof String scope) {
			return scope;
		}
		if (value instanceof Map<?, ?> literal && literal.get(VALUE) instanceof String scope) {
			return scope;
		}
		throw new Unreadable(UNREADABLE_SCOPE);
	}

	// anything below a top-level rule
	private static void checkNested(String key, Object value, Bindings bindings) {
		if (CONTEXT.equals(key)) {
			return;
		}
		String name = localName(key, expandKey(key, bindings, 0));
		if (SCOPE.equals(name)) {
			throw new Unreadable(MISPLACED_SCOPE.formatted(key));
		}
		if (LEFT_OPERAND.equals(name)) {
			String operand = operandIri(value);
			if (operand == null) {
				throw new Unreadable(UNREADABLE_LEFT_OPERAND);
			}
			if (SCOPE.equals(localName(operand, expand(operand, bindings)))) {
				throw new Unreadable(SCOPE_LEFT_OPERAND);
			}
		}
		checkNested(value, bindings);
	}

	private static void checkNested(Object node, Bindings bindings) {
		if (node instanceof List<?> list) {
			list.forEach(element -> checkNested(element, bindings));
		} else if (node instanceof Map<?, ?> map) {
			map.forEach((key, value) -> checkNested(String.valueOf(key), value, bindings));
		}
	}

	private static String interpretedKey(String key, Bindings bindings) {
		String iri = interpret(key, bindings);
		if (iri == null) {
			throw new Unreadable(UNINTERPRETED_KEY.formatted(key));
		}
		return iri;
	}

	// the key's IRI or keyword; null unless an inline binding, a prefix or odrl.jsonld's term defines it
	private static String interpret(String key, Bindings bindings) {
		String expanded = expandKey(key, bindings, 0);
		if (expanded == null || isKeyword(expanded) || isAbsolute(expanded)) {
			return expanded;
		}
		return bindings.trustedRemoteContexts.contains(ODRL_CONTEXT) ? ODRL_CONTEXT_TERMS.get(expanded) : null;
	}

	private static void requireAllowed(String keyword, Set<String> allowed) {
		if (!allowed.contains(keyword)) {
			throw new Unreadable(KEYWORD_NOT_ALLOWED.formatted(keyword));
		}
	}

	private static Bindings collectContexts(Object node) {
		Bindings bindings = new Bindings();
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
			if (TRUSTED_REMOTE_CONTEXTS.contains(remote)) {
				bindings.trustedRemoteContexts.add(remote);
			} else {
				bindings.untrustedRemoteContext = true;
			}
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

	private static String operandIri(Object operand) {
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

	private static String expand(String iri, Bindings bindings) {
		if (iri == null || ABSOLUTE_IRI_SCHEMES.stream().anyMatch(iri::startsWith)) {
			return iri;
		}
		int separator = iri.indexOf(COMPACT_IRI_SEPARATOR);
		if (separator < 0 || bindings.untrustedRemoteContext || bindings.isBound(iri)) {
			return null;
		}
		String namespace = bindings.resolvePrefix(iri.substring(0, separator));
		return namespace == null ? null : namespace + iri.substring(separator + 1);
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
		String namespace = DEFAULT_PREFIXES.get(prefix);
		// an unbound, non-default prefix is an IRI scheme (urn:, did:), so the key is already absolute
		return namespace == null ? key : namespace + suffix;
	}

	private static boolean isAbsolute(String iri) {
		return iri.indexOf(COMPACT_IRI_SEPARATOR) > 0;
	}

	private static boolean isKeyword(String key) {
		return key.startsWith(KEYWORD_MARKER);
	}

	// a string that does not expand still has a local name, so a bare "scope" is caught too
	private static String localName(String raw, String expanded) {
		String key = expanded != null ? expanded : raw;
		int lastSeparator = -1;
		for (char separator : LOCAL_NAME_SEPARATORS.toCharArray()) {
			lastSeparator = Math.max(lastSeparator, key.lastIndexOf(separator));
		}
		return key.substring(lastSeparator + 1);
	}

	/** The term bindings of every inline context in one policy, merged regardless of scope. */
	private static final class Bindings {
		private final Map<String, String> terms = new HashMap<>();
		private final Set<String> unresolvable = new HashSet<>();
		private final Set<String> trustedRemoteContexts = new HashSet<>();
		private boolean untrustedRemoteContext;
		private boolean vocab;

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
			return terms.getOrDefault(prefix, DEFAULT_PREFIXES.get(prefix));
		}
	}

	private static final class Unreadable extends RuntimeException {

		Unreadable(String reason) {
			super(reason, null, false, false);
		}
	}
}
