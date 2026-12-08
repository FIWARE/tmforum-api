package org.fiware.tmforum.accesspolicy;

/**
 * A reference list naming more distinct ids than {@code max-references}, refused before any storage read or PDP call;
 * {@code common} maps it to {@code 400}.
 */
public class ReferenceLimitExceededException extends RuntimeException {

	private static final String MESSAGE = "A reference list names %d distinct entities, more than the %d this API "
			+ "checks per list.";

	private final int referenced;
	private final int limit;

	public ReferenceLimitExceededException(int referenced, int limit) {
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
