package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.http.HttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class LoggingAccessAuditSinkTest {

	private static final String IDENTITY = "did:web:consumer.example.org";
	private static final String CLAIM_VALUE = "secret.person@example.org";
	private static final Subject SUBJECT = Subject.of(IDENTITY,
			Map.of("verifiableCredential", Map.of("issuer", IDENTITY, "credentialSubject", Map.of("email", CLAIM_VALUE))),
			TestTokens.EXPIRY, TestTokens.UNVALIDATED_TOKEN);
	private static final String POLICY_UID = "urn:uuid:policy-1";
	private static final String OTHER_POLICY_UID = "https://example.org/policy/1.2";
	private static final String REQUEST_ID = "req-1";
	private static final String PATH = "/productOffering";
	private static final String OFFERING_TYPE = "ProductOffering";
	private static final URI OFFERING_ID = URI.create("urn:ngsi-ld:product-offering:1");
	private static final String ORDER_TYPE = "ProductOrder";
	private static final URI ORDER_ID = URI.create("urn:ngsi-ld:product-order:1");
	private static final Instant TIMESTAMP = Instant.parse("2026-12-09T10:00:00Z");
	private static final long DECIDED = 5;
	private static final long PERMITTED = 3;
	private static final long DENIED = 2;
	private static final long UNDECIDED = 1;
	private static final long DENIED_BY_OTHER = 1;
	private static final String PDP_FAILURE = "the PDP did not answer";
	private static final String INJECTED_PATH = "/productOffering\nfake audit line";

	private static Stream<Arguments> records() {
		HttpRequest<?> request = HttpRequest.GET(PATH).header(AccessAuditRequestId.REQUEST_ID_HEADER, REQUEST_ID);
		AccessAuditRecord.Decision contract = AccessAuditRecord.decision(
				AccessDecision.policy(false, "claim " + CLAIM_VALUE + " rejected", POLICY_UID),
				PolicyScope.CONTRACT_NEGOTIATION, OFFERING_TYPE, OFFERING_ID, SUBJECT, request, ORDER_TYPE, ORDER_ID);
		Map<String, Object> contractPairs = new LinkedHashMap<>();
		contractPairs.put(LoggingAccessAuditSink.KIND_KEY, LoggingAccessAuditSink.KIND_DECISION);
		contractPairs.put("audit.timestamp", contract.timestamp().toString());
		contractPairs.put("audit.scope", PolicyScope.CONTRACT_NEGOTIATION.value());
		contractPairs.put("audit.subject", IDENTITY);
		contractPairs.put("audit.method", "GET");
		contractPairs.put("audit.path", PATH);
		contractPairs.put("audit.requestId", REQUEST_ID);
		contractPairs.put("audit.permitted", false);
		contractPairs.put("audit.reason", AccessAuditReason.POLICY.name());
		contractPairs.put("audit.policyUid", POLICY_UID);
		contractPairs.put("audit.resourceType", OFFERING_TYPE);
		contractPairs.put("audit.resourceId", OFFERING_ID.toString());
		contractPairs.put("audit.writtenType", ORDER_TYPE);
		contractPairs.put("audit.writtenId", ORDER_ID.toString());
		String contractMessage = "access deny on contract.negotiation ProductOffering " + OFFERING_ID + " for "
				+ IDENTITY + ": POLICY policyUid=" + POLICY_UID + " requestId=" + REQUEST_ID
				+ " method=GET path=" + PATH + " writtenType=" + ORDER_TYPE + " writtenId=" + ORDER_ID;

		Map<String, Long> deniedByPolicy = new LinkedHashMap<>();
		deniedByPolicy.put(POLICY_UID, DENIED - DENIED_BY_OTHER);
		deniedByPolicy.put(OTHER_POLICY_UID, DENIED_BY_OTHER);
		String deniedByPolicyValue = POLICY_UID + "=" + (DENIED - DENIED_BY_OTHER)
				+ LoggingAccessAuditSink.COUNT_SEPARATOR + OTHER_POLICY_UID + "=" + DENIED_BY_OTHER;
		AccessAuditRecord.ListSummary summary = new AccessAuditRecord.ListSummary(TIMESTAMP,
				PolicyScope.CATALOG.value(), OFFERING_TYPE, IDENTITY, "GET", PATH, REQUEST_ID, DECIDED, PERMITTED,
				DENIED, UNDECIDED, Map.of(AccessAuditReason.POLICY, DENIED), deniedByPolicy, true,
				AccessAuditRecord.ListSummary.Outcome.COMPLETED);
		Map<String, Object> summaryPairs = new LinkedHashMap<>();
		summaryPairs.put(LoggingAccessAuditSink.KIND_KEY, LoggingAccessAuditSink.KIND_LIST_SUMMARY);
		summaryPairs.put("audit.timestamp", TIMESTAMP.toString());
		summaryPairs.put("audit.scope", PolicyScope.CATALOG.value());
		summaryPairs.put("audit.subject", IDENTITY);
		summaryPairs.put("audit.method", "GET");
		summaryPairs.put("audit.path", PATH);
		summaryPairs.put("audit.requestId", REQUEST_ID);
		summaryPairs.put("audit.resourceTypes", OFFERING_TYPE);
		summaryPairs.put("audit.decided", DECIDED);
		summaryPairs.put("audit.permitted", PERMITTED);
		summaryPairs.put("audit.denied", DENIED);
		summaryPairs.put("audit.undecided", UNDECIDED);
		summaryPairs.put("audit.policiesTruncated", true);
		summaryPairs.put("audit.outcome", AccessAuditRecord.ListSummary.Outcome.COMPLETED.name());
		summaryPairs.put(LoggingAccessAuditSink.DENIED_BY_REASON_PREFIX + AccessAuditReason.POLICY.name(), DENIED);
		summaryPairs.put(LoggingAccessAuditSink.DENIED_BY_POLICY_KEY, deniedByPolicyValue);
		String summaryMessage = "access list on catalog ProductOffering for " + IDENTITY + ": COMPLETED, decided "
				+ DECIDED + ", permitted " + PERMITTED + ", denied " + DENIED + ", undecided " + UNDECIDED
				+ " requestId=" + REQUEST_ID + " method=GET path=" + PATH + " deniedByReason=[POLICY=" + DENIED + "]"
				+ " deniedByPolicy=[" + deniedByPolicyValue + "] policiesTruncated=true";

		return Stream.of(
				Arguments.of("contract decision", contract, contractPairs, contractMessage),
				Arguments.of("list summary", summary, summaryPairs, summaryMessage));
	}

	private static Stream<Arguments> messages() {
		// built directly, as a parsed request URI cannot hold the line break a decoded path may
		AccessAuditRecord.Decision outage = new AccessAuditRecord.Decision(TIMESTAMP, false,
				AccessAuditReason.PDP_UNAVAILABLE, PDP_FAILURE, POLICY_UID, PolicyScope.CATALOG.value(), OFFERING_TYPE,
				OFFERING_ID.toString(), AccessAuditRecord.ANONYMOUS_SUBJECT, "GET", INJECTED_PATH, REQUEST_ID, null,
				null);
		String outageMessage = "access deny on catalog ProductOffering " + OFFERING_ID + " for anonymous: "
				+ "PDP_UNAVAILABLE policyUid=" + POLICY_UID + " requestId=" + REQUEST_ID
				+ " method=GET path=/productOffering\uFFFDfake audit line detail=" + PDP_FAILURE;

		return Stream.concat(
				records().map(arguments -> Arguments.of(arguments.get()[0], arguments.get()[1], arguments.get()[3])),
				Stream.of(Arguments.of("PDP outage with a line break in the path", outage, outageMessage)));
	}

	@DisplayName("Each record is one INFO event whose key-value pairs are its non-null fields, without any secret.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("records")
	void writesKeyValuePairs(String name, AccessAuditRecord record, Map<String, Object> expectedPairs,
			String expectedMessage) {
		List<ILoggingEvent> events = logged(() -> new LoggingAccessAuditSink().write(record));

		assertEquals(1, events.size(), "Exactly one event should be written per record.");
		ILoggingEvent event = events.getFirst();
		assertEquals(Level.INFO, event.getLevel(), "Audit records are logged at INFO.");
		Map<String, Object> pairs = new LinkedHashMap<>();
		event.getKeyValuePairs().forEach(pair -> pairs.put(pair.key, pair.value));
		assertEquals(expectedPairs, pairs, "Every non-null field should be one prefixed key-value pair.");
		for (String secret : List.of(TestTokens.UNVALIDATED_TOKEN, CLAIM_VALUE)) {
			assertFalse(event.getFormattedMessage().contains(secret), "The message must not contain a secret.");
			for (KeyValuePair pair : event.getKeyValuePairs()) {
				assertFalse(String.valueOf(pair.value).contains(secret),
						String.format("%s must not contain a secret.", pair.key));
			}
		}
	}

	@DisplayName("The message names every identifying field on one line, so a pattern without %kvp explains it.")
	@ParameterizedTest(name = "{0}")
	@MethodSource("messages")
	void writesIdentifyingMessage(String name, AccessAuditRecord record, String expectedMessage) {
		List<ILoggingEvent> events = logged(() -> new LoggingAccessAuditSink().write(record));

		assertEquals(1, events.size(), "Exactly one event should be written per record.");
		assertEquals(expectedMessage, events.getFirst().getFormattedMessage(),
				"The message should carry the identifying fields, with control characters replaced.");
	}

	private static List<ILoggingEvent> logged(Runnable call) {
		Logger logger = (Logger) LoggerFactory.getLogger(LoggingAccessAuditSink.LOGGER_NAME);
		Level previousLevel = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.INFO);
		try {
			call.run();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previousLevel);
		}
		return appender.list;
	}
}
