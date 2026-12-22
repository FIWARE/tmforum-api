package org.fiware.tmforum.accesspolicy;

/** Where a {@link CarriedPolicy} was found, which decides the actions it is consulted for (AP-11). */
public enum PolicyBinding {
	/** The top-level {@code accessPolicy} extension; consulted for every action. */
	ACCESS_POLICY,
	/** A legacy binding, read before the top-level {@code accessPolicy}: a term's {@code accessPolicy} or an {@code authorizationPolicy} characteristic. */
	LEGACY_VISIBILITY
}
