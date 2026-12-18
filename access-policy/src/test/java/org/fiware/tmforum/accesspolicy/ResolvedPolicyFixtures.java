package org.fiware.tmforum.accesspolicy;

import java.util.Map;

/** Builds {@link ResolvedPolicies} entries keyed by label, so tests can stub decisions by label. */
final class ResolvedPolicyFixtures {

	static final String LOCATION = "test";

	private ResolvedPolicyFixtures() {
	}

	static ResolvedPolicy labelled(String label, Map<String, Object> body) {
		return new ResolvedPolicy(label, LOCATION, body);
	}

	static Map<String, ResolvedPolicy> one(String label, Map<String, Object> body) {
		return Map.of(label, labelled(label, body));
	}
}
