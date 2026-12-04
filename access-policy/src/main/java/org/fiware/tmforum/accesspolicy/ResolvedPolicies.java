package org.fiware.tmforum.accesspolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The policies an entity carries at one scope, keyed by {@code odrl:uid} in carried order, plus the ones that could
 * not be read. Not empty while anything is unreadable, so such an entity is never served unchecked.
 * {@code containerHeldOnly}: every policy came over a link a container holds, which the entity never agreed to.
 */
public record ResolvedPolicies(Map<String, Map<String, Object>> policies, List<UnreadablePolicy> unreadable,
		boolean containerHeldOnly) {

	public static final ResolvedPolicies NONE = new ResolvedPolicies(Map.of(), List.of());

	public ResolvedPolicies {
		policies = Collections.unmodifiableMap(new LinkedHashMap<>(policies));
		unreadable = List.copyOf(unreadable);
	}

	public ResolvedPolicies(Map<String, Map<String, Object>> policies, List<UnreadablePolicy> unreadable) {
		this(policies, unreadable, false);
	}

	static ResolvedPolicies unreadable(UnreadablePolicy policy) {
		return new ResolvedPolicies(Map.of(), List.of(policy));
	}

	ResolvedPolicies withUnreadable(List<UnreadablePolicy> more) {
		return more.isEmpty() ? this
				: new ResolvedPolicies(policies, Stream.concat(unreadable.stream(), more.stream()).toList(),
						containerHeldOnly);
	}

	ResolvedPolicies asContainerHeldOnly() {
		return new ResolvedPolicies(policies, unreadable, true);
	}

	public boolean isEmpty() {
		return policies.isEmpty() && unreadable.isEmpty();
	}
}
