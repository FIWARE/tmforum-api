package org.fiware.tmforum.accesspolicy;

/**
 * A carried policy resolution could not interpret; {@code policyUid} is null when none could be read.
 * {@code failClosed} marks one a catalog or category writer can cause, which denies even under {@code fail-open}.
 */
public record UnreadablePolicy(String location, String policyUid, String reason, boolean failClosed) {

	public UnreadablePolicy(String location, String policyUid, String reason) {
		this(location, policyUid, reason, false);
	}

	/** The decision standing in for a PDP verdict; {@code failOpen} decides whether it permits, unless fail-closed. */
	public AccessDecision decision(boolean failOpen) {
		return AccessDecision.unreadable(policyUid, location + ": " + reason, failOpen && !failClosed);
	}
}
