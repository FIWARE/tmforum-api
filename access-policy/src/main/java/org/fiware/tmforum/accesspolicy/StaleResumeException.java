package org.fiware.tmforum.accesspolicy;

/**
 * A resumed refill found its boundary moved, gone or no longer admitted; the caller rescans from storage offset 0.
 * Flow control, so it carries no stack trace.
 */
final class StaleResumeException extends RuntimeException {

	private static final String MESSAGE = "Resume of filtered offset %d at storage offset %d is stale.";

	StaleResumeException(PageRefill.Resume resume) {
		super(String.format(MESSAGE, resume.filteredOffset(), resume.storageOffset()), null, false, false);
	}
}
