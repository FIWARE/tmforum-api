package org.fiware.tmforum.accesspolicy;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An {@link AccessAuditPublisher} whose sink is {@link #records}, written on the publishing thread, so a test can assert
 * right after the decision. Honours {@code audit.enabled} like the real one.
 */
class RecordingAuditPublisher extends AccessAuditPublisher {

	final List<AccessAuditRecord> records = new CopyOnWriteArrayList<>();

	RecordingAuditPublisher(AccessPolicyProperties properties) {
		super(properties, record -> {
		}, null);
	}

	@Override
	public void publish(AccessAuditRecord record) {
		if (isEnabled()) {
			records.add(record);
		}
	}

	/** The single published record, failing when there is none or more than one. */
	AccessAuditRecord.Decision single() {
		if (records.size() != 1) {
			throw new AssertionError("Expected exactly one audit record, got " + records);
		}
		return (AccessAuditRecord.Decision) records.getFirst();
	}

	/** {@code record} with its timestamp cleared, so records of two runs compare equal. */
	static AccessAuditRecord.Decision untimed(AccessAuditRecord.Decision record) {
		return new AccessAuditRecord.Decision(Instant.EPOCH, record.permitted(), record.reason(), record.detail(),
				record.policyUid(), record.action(), record.resourceType(), record.resourceId(), record.subject(),
				record.method(), record.path(), record.requestId(), record.writtenType(), record.writtenId());
	}
}
