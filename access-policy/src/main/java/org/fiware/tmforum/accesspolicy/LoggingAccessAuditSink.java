package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Secondary;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Writes each audit record as one {@code INFO} event on {@value #LOGGER_NAME}, every field a key-value pair prefixed
 * {@value #KEY_PREFIX} (an OTEL agent exports them as log attributes), plus a readable message for the console.
 * The default sink: any other {@link AccessAuditSink} bean takes its place.
 */
@Singleton
@Secondary
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class LoggingAccessAuditSink implements AccessAuditSink {

	public static final String LOGGER_NAME = "org.fiware.tmforum.accesspolicy.audit";
	public static final String KEY_PREFIX = "audit.";
	// Unprefixed field names: log() adds KEY_PREFIX, and the public keys below derive from the same names.
	private static final String KIND = "kind";
	private static final String DENIED_BY_REASON = "deniedByReason.";
	private static final String DENIED_BY_POLICY = "deniedByPolicy.";
	/** Key telling a {@value #KIND_DECISION} from a {@value #KIND_LIST_SUMMARY} record. */
	public static final String KIND_KEY = KEY_PREFIX + KIND;
	public static final String KIND_DECISION = "decision";
	public static final String KIND_LIST_SUMMARY = "list-summary";
	/** Prefix of one key per denial reason of a list summary, followed by the reason's name. */
	public static final String DENIED_BY_REASON_PREFIX = KEY_PREFIX + DENIED_BY_REASON;
	/** Prefix of one key per denying policy of a list summary, followed by the policy's uid. */
	public static final String DENIED_BY_POLICY_PREFIX = KEY_PREFIX + DENIED_BY_POLICY;

	private static final Logger AUDIT_LOG = LoggerFactory.getLogger(LOGGER_NAME);
	private static final String PERMIT = "permit";
	private static final String DENY = "deny";
	private static final String DECISION_MESSAGE = "access {} on {} {} {} for {}: {}";
	private static final String SUMMARY_MESSAGE = "access list on {} {} for {}: {}, decided {}, permitted {}, "
			+ "denied {}, undecided {}";

	@Override
	public void write(AccessAuditRecord record) {
		switch (record) {
			case AccessAuditRecord.Decision decision -> writeDecision(decision);
			case AccessAuditRecord.ListSummary summary -> writeSummary(summary);
		}
	}

	private static void writeDecision(AccessAuditRecord.Decision decision) {
		Map<String, Object> fields = common(KIND_DECISION, decision);
		fields.put("permitted", decision.permitted());
		fields.put("reason", decision.reason().name());
		fields.put("detail", decision.detail());
		fields.put("policyUid", decision.policyUid());
		fields.put("resourceType", decision.resourceType());
		fields.put("resourceId", decision.resourceId());
		fields.put("writtenType", decision.writtenType());
		fields.put("writtenId", decision.writtenId());
		log(fields, DECISION_MESSAGE, decision.permitted() ? PERMIT : DENY, decision.scope(), decision.resourceType(),
				decision.resourceId(), decision.subject(), decision.reason());
	}

	private static void writeSummary(AccessAuditRecord.ListSummary summary) {
		Map<String, Object> fields = common(KIND_LIST_SUMMARY, summary);
		fields.put("resourceTypes", summary.resourceTypes());
		fields.put("decided", summary.decided());
		fields.put("permitted", summary.permitted());
		fields.put("denied", summary.denied());
		fields.put("undecided", summary.undecided());
		fields.put("policiesTruncated", summary.policiesTruncated());
		fields.put("outcome", summary.outcome().name());
		summary.deniedByReason().forEach((reason, count) -> fields.put(DENIED_BY_REASON + reason.name(), count));
		summary.deniedByPolicy().forEach((uid, count) -> fields.put(DENIED_BY_POLICY + uid, count));
		log(fields, SUMMARY_MESSAGE, summary.scope(), summary.resourceTypes(), summary.subject(), summary.outcome(),
				summary.decided(), summary.permitted(), summary.denied(), summary.undecided());
	}

	private static Map<String, Object> common(String kind, AccessAuditRecord record) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put(KIND, kind);
		fields.put("timestamp", record.timestamp().toString());
		fields.put("scope", record.scope());
		fields.put("subject", record.subject());
		fields.put("method", record.method());
		fields.put("path", record.path());
		fields.put("requestId", record.requestId());
		return fields;
	}

	private static void log(Map<String, Object> fields, String message, Object... arguments) {
		var event = AUDIT_LOG.atInfo();
		for (Map.Entry<String, Object> field : fields.entrySet()) {
			if (field.getValue() != null) {
				event = event.addKeyValue(KEY_PREFIX + field.getKey(), field.getValue());
			}
		}
		event.log(message, arguments);
	}
}
