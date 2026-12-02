package org.fiware.tmforum.accesspolicy;

/**
 * A refilled list page that could not be filled within the scan budget although the collection continues. Thrown
 * instead of returning a short page, which a client could not tell apart from the last one.
 */
public class ScanBudgetExhaustedException extends RuntimeException {

	private static final String MESSAGE = "Read %d entities without filling the page at offset %d, limit %d.";

	private final int offset;
	private final int limit;
	private final int budget;

	public ScanBudgetExhaustedException(int offset, int limit, int budget) {
		super(String.format(MESSAGE, budget, offset, limit));
		this.offset = offset;
		this.limit = limit;
		this.budget = budget;
	}

	/** The client's offset. */
	public int offset() {
		return offset;
	}

	/** The client's limit. */
	public int limit() {
		return limit;
	}

	/** The effective budget, {@code max(max-scan, limit)} entities read from storage. */
	public int budget() {
		return budget;
	}
}
