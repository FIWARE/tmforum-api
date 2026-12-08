package org.fiware.tmforum.accesspolicy;

/**
 * A request whose reference lookups name more ids, summed over all of them, than {@code max-references}; refused
 * before the lookup that passes it reads anything. {@code common} maps it to {@code 400}.
 */
public class ReferenceLimitExceededException extends RuntimeException {

	// referenced is the running total when the limit was passed, not the body's full count, so it stays out of the body
	private static final String MESSAGE = "The request names more than %d referenced entities, the most this API "
			+ "checks per request. Send fewer references in one request, or ask the operator of this API to raise the "
			+ "limit.";

	private final int referenced;
	private final int limit;

	public ReferenceLimitExceededException(int referenced, int limit) {
		super(String.format(MESSAGE, limit));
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
