package org.fiware.tmforum.accesspolicy;

/**
 * Destination of the access audit log, the extension point for sinks other than {@link LoggingAccessAuditSink}.
 * Called on the publisher's single worker thread only; it may block or throw, and the publisher isolates both.
 */
public interface AccessAuditSink {

	void write(AccessAuditRecord record);
}
