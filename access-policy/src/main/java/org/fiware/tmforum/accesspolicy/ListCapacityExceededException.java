package org.fiware.tmforum.accesspolicy;

/**
 * A decided list rejected because {@code access-policy.max-concurrent-lists}, or the caller's
 * {@code max-concurrent-lists-per-subject}, are already in flight. Rejected rather than queued, so deep pages cannot
 * saturate the PDP, the storage and the shared workers for every other request.
 */
public class ListCapacityExceededException extends RuntimeException {

	private static final String MESSAGE = "%d decided lists are already in flight (%s).";

	private final String property;
	private final int capacity;

	public ListCapacityExceededException(String property, int capacity) {
		super(String.format(MESSAGE, capacity, property));
		this.property = property;
		this.capacity = capacity;
	}

	/** The full key of the cap that was reached. */
	public String property() {
		return property;
	}

	/** The configured value of {@link #property()}. */
	public int capacity() {
		return capacity;
	}
}
