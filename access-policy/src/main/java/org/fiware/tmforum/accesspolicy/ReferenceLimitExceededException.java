package org.fiware.tmforum.accesspolicy;

/**
 * A request whose reference lookups name more ids, summed over all of them, than {@code max-references}; refused
 * before the lookup that passes it reads anything. {@code common} maps it to {@code 400}.
 */
public class ReferenceLimitExceededException extends RuntimeException {

	private static final String MESSAGE = "The request references at least %d entities, more than the %d this API "
			+ "checks per request.";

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
