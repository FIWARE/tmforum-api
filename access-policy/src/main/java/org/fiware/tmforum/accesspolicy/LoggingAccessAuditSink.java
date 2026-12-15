package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Secondary;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Writes each audit record as one {@code INFO} event on {@value #LOGGER_NAME}, every field a key-value pair prefixed
 * {@value #KEY_PREFIX} (an OTEL agent exports them as log attributes), plus a message carrying the identifying fields
 * as {@code key=value}, so a plain console pattern without {@code %kvp} still explains the decision.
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
	private static final String DENIED_BY_POLICY = "deniedByPolicy";
	/** Key telling a {@value #KIND_DECISION} from a {@value #KIND_LIST_SUMMARY} record. */
	public static final String KIND_KEY = KEY_PREFIX + KIND;
	public static final String KIND_DECISION = "decision";
	public static final String KIND_LIST_SUMMARY = "list-summary";
	/** Prefix of one key per denial reason of a list summary, followed by the reason's name. */
	public static final String DENIED_BY_REASON_PREFIX = KEY_PREFIX + DENIED_BY_REASON;
	/**
	 * One key holding a list summary's denials per policy as {@code uid=count} entries separated by a space, so policy
	 * uids never become attribute names. Absent when no policy denied.
	 */
	public static final String DENIED_BY_POLICY_KEY = KEY_PREFIX + DENIED_BY_POLICY;
	public static final String COUNT_SEPARATOR = " ";

	private static final Logger AUDIT_LOG = LoggerFactory.getLogger(LOGGER_NAME);
	private static final String PERMIT = "permit";
	private static final String DENY = "deny";
	private static final String DECISION_MESSAGE = "access %s to %s %s %s for %s: %s";
	private static final String SUMMARY_MESSAGE = "access list to %s %s for %s: %s, decided %d, permitted %d, "
			+ "denied %d, undecided %d";
	private static final String POLICY_UID = "policyUid";
	private static final String METHOD = "method";
	private static final String PATH = "path";
	private static final String REQUEST_ID = "requestId";
	private static final String DETAIL = "detail";
	private static final String WRITTEN_TYPE = "writtenType";
	private static final String WRITTEN_ID = "writtenId";
	private static final String POLICIES_TRUNCATED = "policiesTruncated";
	private static final String DENIED_BY_REASON_MESSAGE = "deniedByReason";
	// detail is free text, so it goes last and a reader takes the rest of the line
	private static final List<String> DECISION_MESSAGE_FIELDS = List.of(POLICY_UID, REQUEST_ID, METHOD, PATH,
			WRITTEN_TYPE, WRITTEN_ID, DETAIL);
	private static final String MESSAGE_FIELD = " %s=%s";
	private static final String MESSAGE_COUNTS = " %s=[%s]";
	private static final String COUNT = "%s=%d";
	// a decoded path or an identity may carry line breaks; the message must stay one line
	private static final Pattern CONTROL_CHARACTERS = Pattern.compile("\\p{Cntrl}");
	private static final String CONTROL_REPLACEMENT = "\uFFFD";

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
		fields.put(DETAIL, decision.detail());
		fields.put(POLICY_UID, decision.policyUid());
		fields.put("resourceType", decision.resourceType());
		fields.put("resourceId", decision.resourceId());
		fields.put(WRITTEN_TYPE, decision.writtenType());
		fields.put(WRITTEN_ID, decision.writtenId());
		StringBuilder message = new StringBuilder(String.format(DECISION_MESSAGE,
				decision.permitted() ? PERMIT : DENY, decision.action(), decision.resourceType(), decision.resourceId(),
				decision.subject(), decision.reason()));
		DECISION_MESSAGE_FIELDS.forEach(name -> appendField(message, name, fields.get(name)));
		log(fields, message);
	}

	private static void writeSummary(AccessAuditRecord.ListSummary summary) {
		Map<String, Object> fields = common(KIND_LIST_SUMMARY, summary);
		fields.put("resourceTypes", summary.resourceTypes());
		fields.put("decided", summary.decided());
		fields.put("permitted", summary.permitted());
		fields.put("denied", summary.denied());
		fields.put("undecided", summary.undecided());
		fields.put(POLICIES_TRUNCATED, summary.policiesTruncated());
		fields.put("outcome", summary.outcome().name());
		summary.deniedByReason().forEach((reason, count) -> fields.put(DENIED_BY_REASON + reason.name(), count));
		String deniedByPolicy = counts(summary.deniedByPolicy());
		fields.put(DENIED_BY_POLICY, deniedByPolicy.isEmpty() ? null : deniedByPolicy);
		StringBuilder message = new StringBuilder(String.format(SUMMARY_MESSAGE, summary.action(),
				summary.resourceTypes(), summary.subject(), summary.outcome(), summary.decided(), summary.permitted(),
				summary.denied(), summary.undecided()));
		List.of(REQUEST_ID, METHOD, PATH).forEach(name -> appendField(message, name, fields.get(name)));
		appendCounts(message, DENIED_BY_REASON_MESSAGE, counts(summary.deniedByReason()));
		appendCounts(message, DENIED_BY_POLICY, deniedByPolicy);
		if (summary.policiesTruncated()) {
			appendField(message, POLICIES_TRUNCATED, true);
		}
		log(fields, message);
	}

	private static Map<String, Object> common(String kind, AccessAuditRecord record) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put(KIND, kind);
		fields.put("timestamp", record.timestamp().toString());
		fields.put("action", record.action());
		fields.put("subject", record.subject());
		fields.put(METHOD, record.method());
		fields.put(PATH, record.path());
		fields.put(REQUEST_ID, record.requestId());
		return fields;
	}

	private static String counts(Map<?, Long> counts) {
		return counts.entrySet().stream()
				.map(count -> String.format(COUNT, count.getKey(), count.getValue()))
				.collect(Collectors.joining(COUNT_SEPARATOR));
	}

	private static void appendField(StringBuilder message, String name, @Nullable Object value) {
		if (value != null) {
			message.append(String.format(MESSAGE_FIELD, name, value));
		}
	}

	private static void appendCounts(StringBuilder message, String name, String counts) {
		if (!counts.isEmpty()) {
			message.append(String.format(MESSAGE_COUNTS, name, counts));
		}
	}

	private static void log(Map<String, Object> fields, CharSequence message) {
		var event = AUDIT_LOG.atInfo();
		for (Map.Entry<String, Object> field : fields.entrySet()) {
			if (field.getValue() != null) {
				event = event.addKeyValue(KEY_PREFIX + field.getKey(), field.getValue());
			}
		}
		event.log(CONTROL_CHARACTERS.matcher(message).replaceAll(CONTROL_REPLACEMENT));
	}
}
