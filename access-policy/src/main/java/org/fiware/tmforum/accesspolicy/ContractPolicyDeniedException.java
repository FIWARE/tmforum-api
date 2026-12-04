package org.fiware.tmforum.accesspolicy;

import java.net.URI;

/**
 * A create referencing an entity whose contract policy does not permit it. The message names the entity and the policy
 * uid only, never claims, token, PDP reason or rendered resource; the controller maps it to {@code 403}.
 */
public class ContractPolicyDeniedException extends RuntimeException {

	private static final String POLICY_MESSAGE = "The contract policy %s of %s does not permit this request.";
	private static final String NO_POLICY_MESSAGE = "The contract check of %s does not permit this request.";

	private final URI entityId;
	private final String policyUid;
	private final AccessDecision.Source source;

	public ContractPolicyDeniedException(URI entityId, String policyUid, AccessDecision.Source source) {
		super(policyUid == null ? String.format(NO_POLICY_MESSAGE, entityId)
				: String.format(POLICY_MESSAGE, policyUid, entityId));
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
