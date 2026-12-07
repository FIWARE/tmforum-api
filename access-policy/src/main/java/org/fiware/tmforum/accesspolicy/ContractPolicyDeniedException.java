package org.fiware.tmforum.accesspolicy;

import java.net.URI;

/**
 * A write referencing an entity whose contract policy does not permit it. The message names the entity and the policy
 * uid only, never claims, token, PDP reason or rendered resource; {@code common} maps it to {@code 403}.
 */
public class ContractPolicyDeniedException extends RuntimeException {

	private static final String POLICY_MESSAGE =
			"Product offering %s may not be contracted: contract policy %s denies it.";
	// the default decision, or a resource the server could not render: no policy denied anything
	private static final String NO_POLICY_MESSAGE =
			"Product offering %s may not be contracted: no contract policy permits it.";

	private final URI entityId;
	private final String policyUid;
	private final AccessDecision.Source source;

	public ContractPolicyDeniedException(URI entityId, String policyUid, AccessDecision.Source source) {
		super(policyUid == null ? String.format(NO_POLICY_MESSAGE, entityId)
				: String.format(POLICY_MESSAGE, entityId, policyUid));
		this.entityId = entityId;
		this.policyUid = policyUid;
		this.source = source;
	}

	public URI entityId() {
		return entityId;
	}

	/** The denying policy's uid; null for the default decision or an unrenderable resource. */
	public String policyUid() {
		return policyUid;
	}

	public AccessDecision.Source source() {
		return source;
	}
}
