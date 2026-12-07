package org.fiware.tmforum.accesspolicy;

/**
 * An order or quote write referencing more distinct offerings than {@code max-contract-offerings}, refused before any
 * storage read or PDP call; {@code common} maps it to {@code 400}.
 */
public class ContractOfferingLimitExceededException extends RuntimeException {

	private static final String MESSAGE = "The order or quote references %d distinct product offerings, more than the "
			+ "%d this API checks per write. Split it into smaller orders or quotes.";

	private final int referenced;
	private final int limit;

	public ContractOfferingLimitExceededException(int referenced, int limit) {
		super(String.format(MESSAGE, referenced, limit));
		this.referenced = referenced;
		this.limit = limit;
	}

	public int referenced() {
		return referenced;
	}

	public int limit() {
		return limit;
	}
}
