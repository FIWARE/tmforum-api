package org.fiware.tmforum.migration.postgresql;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Recognises the {@code dspace:scope} inputs the pre-AP-24 scope reader failed closed on, and the rules it dropped at
 * {@code catalog}, so the dry run can flag bodies that are now forwarded whole. A heuristic over the raw keys that
 * never feeds an access decision; it does not resolve {@code @context}s.
 */
final class LegacyScopeClassifier {

	static final String DSPACE_NAMESPACE = "https://w3id.org/dspace/2024/1/";
	private static final String SCOPE = "scope";
	private static final Set<String> SCOPE_KEYS = Set.of(SCOPE, "dspace:" + SCOPE, DSPACE_NAMESPACE + SCOPE);
	private static final String CATALOG_SCOPE = "catalog";
	private static final Set<String> KNOWN_SCOPES = Set.of(CATALOG_SCOPE, "contract.negotiation", "transfer.process");
	private static final Set<String> RULE_TYPES = Set.of("permission", "prohibition", "obligation");
	private static final String LEFT_OPERAND = "leftOperand";
	private static final String VALUE = "@value";
	private static final String CONTEXT = "@context";
	private static final String ID = "@id";

	static final String NOT_DSPACE_SCOPE = "a rule's scope key '%s' is not dspace:scope";
	static final String SCOPE_GIVEN_TWICE = "a rule declares its scope twice";
	static final String NOT_A_STRING = "a rule's scope is not a single string";
	static final String UNKNOWN_SCOPE = "unknown scope value '%s'";
	static final String MISPLACED_SCOPE = "scope key '%s' outside a top-level rule";
	static final String SCOPE_LEFT_OPERAND = "scope used as a leftOperand";
	static final String UNSCOPED = "unscoped";
	static final String IGNORED_RULES = "%d of %d rules not scoped catalog (%s)";
	static final String WHOLE_BODY_IGNORED = "; the body had no effect at read";

	private LegacyScopeClassifier() {
	}

	/** Why the previous release could not read {@code policy}'s scopes; empty when its scope input was valid. */
	static Optional<String> unreadableScope(Map<?, ?> policy) {
		for (Map.Entry<?, ?> entry : policy.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (CONTEXT.equals(key)) {
				continue;
			}
			Optional<String> reason = RULE_TYPES.contains(localName(key))
					? rules(entry.getValue())
					: nested(key, entry.getValue());
			if (reason.isPresent()) {
				return reason;
			}
		}
		return Optional.empty();
	}

	/**
	 * Which rules the previous release dropped at {@code catalog} ({@code read}): unscoped ones and those of another
	 * scope, which now reach the PDP. Empty when every rule was {@code catalog}-scoped; meaningful only for a body
	 * {@link #unreadableScope} accepts.
	 */
	static Optional<String> ignoredRules(Map<?, ?> policy) {
		int total = 0;
		List<String> ignored = new ArrayList<>();
		for (Map.Entry<?, ?> entry : policy.entrySet()) {
			if (!RULE_TYPES.contains(localName(String.valueOf(entry.getKey())))) {
				continue;
			}
			Object value = entry.getValue();
			for (Object rule : value instanceof List<?> list ? list : List.of(value)) {
				if (!(rule instanceof Map<?, ?> map)) {
					continue;
				}
				total++;
				String scope = declaredScope(map).orElse(UNSCOPED);
				if (!CATALOG_SCOPE.equals(scope)) {
					ignored.add(scope);
				}
			}
		}
		if (ignored.isEmpty()) {
			return Optional.empty();
		}
		String reason = IGNORED_RULES.formatted(ignored.size(), total,
				String.join(", ", new LinkedHashSet<>(ignored)));
		return Optional.of(ignored.size() == total ? reason + WHOLE_BODY_IGNORED : reason);
	}

	private static Optional<String> declaredScope(Map<?, ?> rule) {
		return rule.entrySet().stream()
				.filter(entry -> SCOPE_KEYS.contains(String.valueOf(entry.getKey())))
				.findFirst()
				.flatMap(entry -> scopeValue(entry.getValue()));
	}

	private static Optional<String> rules(Object value) {
		for (Object rule : value instanceof List<?> list ? list : List.of(value)) {
			if (rule instanceof Map<?, ?> map) {
				Optional<String> reason = rule(map);
				if (reason.isPresent()) {
					return reason;
				}
			}
		}
		return Optional.empty();
	}

	private static Optional<String> rule(Map<?, ?> rule) {
		boolean scoped = false;
		for (Map.Entry<?, ?> entry : rule.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (!SCOPE.equals(localName(key))) {
				Optional<String> reason = below(entry.getValue());
				if (reason.isPresent()) {
					return reason;
				}
				continue;
			}
			if (!SCOPE_KEYS.contains(key)) {
				return Optional.of(NOT_DSPACE_SCOPE.formatted(key));
			}
			if (scoped) {
				return Optional.of(SCOPE_GIVEN_TWICE);
			}
			scoped = true;
			Optional<String> scope = scopeValue(entry.getValue());
			if (scope.isEmpty()) {
				return Optional.of(NOT_A_STRING);
			}
			if (!KNOWN_SCOPES.contains(scope.get())) {
				return Optional.of(UNKNOWN_SCOPE.formatted(scope.get()));
			}
		}
		return Optional.empty();
	}

	private static Optional<String> scopeValue(Object value) {
		Object single = value instanceof List<?> list && list.size() == 1 ? list.getFirst() : value;
		if (single instanceof String scope) {
			return Optional.of(scope);
		}
		if (single instanceof Map<?, ?> literal && literal.size() == 1 && literal.get(VALUE) instanceof String scope) {
			return Optional.of(scope);
		}
		return Optional.empty();
	}

	// anything that is not a top-level rule's own key
	private static Optional<String> below(Object node) {
		if (node instanceof List<?> list) {
			for (Object element : list) {
				Optional<String> reason = below(element);
				if (reason.isPresent()) {
					return reason;
				}
			}
			return Optional.empty();
		}
		if (!(node instanceof Map<?, ?> map)) {
			return Optional.empty();
		}
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			String key = String.valueOf(entry.getKey());
			if (CONTEXT.equals(key)) {
				continue;
			}
			Optional<String> reason = nested(key, entry.getValue());
			if (reason.isPresent()) {
				return reason;
			}
		}
		return Optional.empty();
	}

	private static Optional<String> nested(String key, Object value) {
		if (SCOPE.equals(localName(key))) {
			return Optional.of(MISPLACED_SCOPE.formatted(key));
		}
		if (LEFT_OPERAND.equals(localName(key)) && SCOPE.equals(localName(operandIri(value)))) {
			return Optional.of(SCOPE_LEFT_OPERAND);
		}
		return below(value);
	}

	private static String operandIri(Object operand) {
		if (operand instanceof Map<?, ?> node && node.get(ID) instanceof String id) {
			return id;
		}
		return operand instanceof String iri ? iri : "";
	}

	private static String localName(String key) {
		int cut = Math.max(key.lastIndexOf(':'), Math.max(key.lastIndexOf('/'), key.lastIndexOf('#')));
		return key.substring(cut + 1);
	}
}
