package org.fiware.tmforum.accesspolicy;

/** Where a {@link CarriedPolicy} was found, which decides the actions it is consulted for (AP-11). */
public enum PolicyBinding {
	/** The top-level {@code accessPolicy} extension; consulted for every action. */
	ACCESS_POLICY,
	/** A pre-AP-24 binding: a term's {@code accessPolicy} or an {@code authorizationPolicy} characteristic. */
	LEGACY_VISIBILITY
}
