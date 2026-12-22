package org.fiware.tmforum.accesspolicy;

/** Why an audited decision came out as it did, one per {@link AccessDecision.Source}. */
public enum AccessAuditReason {
	POLICY,
	PDP_UNAVAILABLE,
	POLICY_UNREADABLE,
	ENTITY_UNRENDERABLE,
	DEFAULT_DECISION;

	/** The audit reason of a decision made by {@code source}. */
	public static AccessAuditReason of(AccessDecision.Source source) {
		return switch (source) {
			case POLICY -> POLICY;
			case PDP_FAILURE -> PDP_UNAVAILABLE;
			case UNREADABLE_POLICY -> POLICY_UNREADABLE;
			case ENTITY_UNRENDERABLE -> ENTITY_UNRENDERABLE;
			case DEFAULT -> DEFAULT_DECISION;
		};
	}
}
