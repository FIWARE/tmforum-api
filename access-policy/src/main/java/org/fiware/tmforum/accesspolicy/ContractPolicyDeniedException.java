package org.fiware.tmforum.accesspolicy;

import java.net.URI;

/**
 * A write referencing an entity whose contract policy does not permit it. The message names the entity and the policy
 * uid only, never claims, token, PDP reason or rendered resource; {@code common} maps it to {@code 403}.
 */
public class ContractPolicyDeniedException extends RuntimeException {

	private static final String POLICY_MESSAGE = "%s may not be contracted: contract policy %s denies it. "
			+ "Present a credential that this policy accepts, or ask the offering's provider which one it requires.";
	// a policy the server refuses to evaluate: no credential satisfies it, only its provider can fix it
	private static final String UNREADABLE_POLICY_MESSAGE =
			"%s may not be contracted: its contract policy %s cannot be evaluated. Contact the offering's provider.";
	// e.g. a policy without odrl:uid: still the provider's to fix, never "no policy"
	private static final String UNREADABLE_NO_UID_MESSAGE =
			"%s may not be contracted: one of its policies cannot be evaluated. Contact the offering's provider.";
	// a server defect, not the caller's
	private static final String UNRENDERABLE_MESSAGE = "%s may not be contracted: the order or quote could not be "
			+ "checked against its contract policy. Contact the operator of this API.";
	private static final String NO_POLICY_MESSAGE = "%s may not be contracted: no contract policy permits it. "
			+ "Contact the offering's provider.";

	private final URI entityId;
	private final String policyUid;
	private final AccessDecision.Source source;

	public ContractPolicyDeniedException(URI entityId, String policyUid, AccessDecision.Source source) {
		super(message(entityId, policyUid, source));
		this.entityId = entityId;
		this.policyUid = policyUid;
		this.source = source;
	}

	private static String message(URI entityId, String policyUid, AccessDecision.Source source) {
		if (source == AccessDecision.Source.ENTITY_UNRENDERABLE) {
			return String.format(UNRENDERABLE_MESSAGE, entityId);
		}
		if (source == AccessDecision.Source.UNREADABLE_POLICY) {
			return policyUid == null ? String.format(UNREADABLE_NO_UID_MESSAGE, entityId)
					: String.format(UNREADABLE_POLICY_MESSAGE, entityId, policyUid);
		}
		if (policyUid == null) {
			return String.format(NO_POLICY_MESSAGE, entityId);
		}
		return String.format(POLICY_MESSAGE, entityId, policyUid);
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
