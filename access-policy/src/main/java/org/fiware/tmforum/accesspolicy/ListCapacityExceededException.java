package org.fiware.tmforum.accesspolicy;

/**
 * A decided list rejected because {@code access-policy.max-concurrent-lists} are already in flight. Rejected rather
 * than queued, so deep pages cannot saturate the PDP, the storage and the shared workers for every other request.
 */
public class ListCapacityExceededException extends RuntimeException {

	private static final String MESSAGE = "%d decided lists are already in flight.";

	private final int capacity;

	public ListCapacityExceededException(int capacity) {
		super(String.format(MESSAGE, capacity));
		this.capacity = capacity;
	}

	/** The configured {@code max-concurrent-lists}. */
	public int capacity() {
		return capacity;
	}
}
