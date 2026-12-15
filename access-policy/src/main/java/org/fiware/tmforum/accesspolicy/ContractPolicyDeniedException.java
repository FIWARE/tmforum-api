package org.fiware.tmforum.accesspolicy;

import java.net.URI;

/**
 * A write referencing an entity whose access policies do not grant it {@code use}. The message names the entity and the
 * policy label only, never claims, token, PDP reason or rendered resource; {@code common} maps it to {@code 403}.
 */
public class ContractPolicyDeniedException extends RuntimeException {

	private static final String POLICY_MESSAGE = "%s may not be ordered: its access policy %s does not grant use to "
			+ "this caller. Present a credential that this policy accepts, or ask the offering's provider which one it "
			+ "requires.";
	// a policy the server refuses to evaluate: no credential satisfies it, only its provider can fix it
	private static final String UNREADABLE_POLICY_MESSAGE =
			"%s may not be ordered: its access policy %s cannot be evaluated for use. Contact the offering's provider.";
	// no label to name: still the provider's to fix, never "no policy"
	private static final String UNREADABLE_NO_UID_MESSAGE = "%s may not be ordered: one of its access policies cannot "
			+ "be evaluated for use. Contact the offering's provider.";
	// a server defect, not the caller's
	private static final String UNRENDERABLE_MESSAGE = "%s may not be ordered: the order or quote could not be "
			+ "checked against its access policy. Contact the operator of this API.";
	private static final String NO_POLICY_MESSAGE = "%s may not be ordered: no access policy grants use. "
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

	/** The denying policy's label (uid, else digest); null for the default decision or an unrenderable resource. */
	public String policyUid() {
		return policyUid;
	}

	public AccessDecision.Source source() {
		return source;
	}
}
