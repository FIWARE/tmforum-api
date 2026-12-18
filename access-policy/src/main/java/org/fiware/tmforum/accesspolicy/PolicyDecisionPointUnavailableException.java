package org.fiware.tmforum.accesspolicy;

/**
 * An enforced list or contract check ended at its first PDP call without a verdict, under {@code fail-open: false}.
 * A list throws it instead of scanning on, which would ask a failing PDP once per entity and end in a misleading
 * scan-budget {@code 400}.
 */
public class PolicyDecisionPointUnavailableException extends RuntimeException {

	private static final String MESSAGE = "The PDP gave no verdict on policy %s: %s";

	public PolicyDecisionPointUnavailableException(String policyUid, String reason) {
		super(String.format(MESSAGE, policyUid, reason));
	}
}
