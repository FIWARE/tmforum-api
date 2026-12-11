package org.fiware.tmforum.accesspolicy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collects carried policies whole, opaque, keyed by their canonical digest: equal bodies collapse, different ones are
 * all kept. Only a null or non-object entry is unreadable; interpreting the body is the PDP's job.
 */
final class PolicyResolution {

	static final String NO_CARRIED_POLICIES = "the carrier returned no policy list";
	static final String CARRIER_FAILED = "the carrier failed: ";

	private static final String UNKNOWN_LOCATION = "<unknown>";
	static final String NULL_CARRIED_POLICY = "the carrier returned a null policy";
	static final String NOT_AN_OBJECT = "the policy is not a JSON object";
	private static final String UNEXPECTED = "unexpected failure: ";

	private PolicyResolution() {
	}

	/**
	 * Drops the bindings {@code action} does not consult, then keeps every remaining policy in carried order.
	 * {@code legacyBindings}: whether {@link PolicyBinding#LEGACY_VISIBILITY} policies are still read (at {@code read}
	 * only). A body carried under both bindings keeps its {@link PolicyBinding#ACCESS_POLICY} location.
	 */
	static ResolvedPolicies resolve(List<CarriedPolicy> carried, PolicyAction action, boolean legacyBindings) {
		boolean readsLegacy = legacyBindings && action == PolicyAction.READ;
		Map<String, Kept> policies = new LinkedHashMap<>();
		List<UnreadablePolicy> unreadable = new ArrayList<>();
		// before the collapse, so a dropped binding cannot stand in for a consulted one
		for (CarriedPolicy policy : carried) {
			if (policy == null) {
				unreadable.add(new UnreadablePolicy(UNKNOWN_LOCATION, null, NULL_CARRIED_POLICY));
			} else if (readsLegacy || policy.binding() != PolicyBinding.LEGACY_VISIBILITY) {
				keep(policy, policies, unreadable);
			}
		}
		Map<String, ResolvedPolicy> resolved = new LinkedHashMap<>();
		policies.forEach((digest, kept) -> resolved.put(digest, kept.policy()));
		return new ResolvedPolicies(resolved, unreadable);
	}

	private static void keep(CarriedPolicy carried, Map<String, Kept> policies, List<UnreadablePolicy> unreadable) {
		if (!(carried.value() instanceof Map<?, ?> raw)) {
			unreadable.add(new UnreadablePolicy(carried.location(), null, NOT_AN_OBJECT));
			return;
		}
		try {
			Map<String, Object> body = new LinkedHashMap<>();
			raw.forEach((key, value) -> body.put(String.valueOf(key), value));
			String digest = CanonicalJson.policyDigest(body);
			Kept kept = new Kept(new ResolvedPolicy(ResolvedPolicy.labelOf(body, digest), carried.location(), body),
					carried.binding());
			// put on a present key keeps its carried position, so only the location and label are replaced
			Kept present = policies.get(digest);
			if (present == null || (present.binding() == PolicyBinding.LEGACY_VISIBILITY
					&& kept.binding() == PolicyBinding.ACCESS_POLICY)) {
				policies.put(digest, kept);
			}
		} catch (RuntimeException e) {
			unreadable.add(new UnreadablePolicy(carried.location(), null, UNEXPECTED + e));
		}
	}

	private record Kept(ResolvedPolicy policy, PolicyBinding binding) {
	}
}
