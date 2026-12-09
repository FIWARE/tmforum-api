package org.fiware.tmforum.accesspolicy;

import io.micronaut.http.HttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessAuditRecordTest {

	private static final String IDENTITY = "did:web:consumer.example.org";
	private static final String CLAIM_VALUE = "secret.person@example.org";
	private static final Map<String, Object> CLAIMS = Map.of("verifiableCredential",
			Map.of("issuer", IDENTITY, "credentialSubject", Map.of("email", CLAIM_VALUE, "roles", List.of("BUYER"))));
	private static final Subject SUBJECT = Subject.of(IDENTITY, CLAIMS, TestTokens.EXPIRY,
			TestTokens.UNVALIDATED_TOKEN);
	private static final String POLICY_UID = "urn:uuid:policy-1";
	private static final String TYPE = "ProductOffering";
	private static final URI ID = URI.create("urn:ngsi-ld:product-offering:1");
	private static final String WRITTEN_TYPE = "ProductOrder";
	private static final URI WRITTEN_ID = URI.create("urn:ngsi-ld:product-order:1");
	private static final String PATH = "/productOffering";
	private static final String QUERY = "?filter=name%3Dsecret-probe";
	// a PDP may echo presented claims in its reason
	private static final String MODULE_REASON = "written by this module";
	private static final String PDP_REASON = "email " + CLAIM_VALUE + " is not allowed";

	private static AccessDecision decisionOf(AccessDecision.Source source) {
		return switch (source) {
			case POLICY -> AccessDecision.policy(false, PDP_REASON, POLICY_UID);
			case PDP_FAILURE -> AccessDecision.failure(POLICY_UID, MODULE_REASON, false);
			case UNREADABLE_POLICY -> AccessDecision.unreadable(POLICY_UID, MODULE_REASON, false);
			case ENTITY_UNRENDERABLE -> AccessDecision.entityUnrenderable(MODULE_REASON);
			case DEFAULT -> AccessDecision.defaultDecision(false);
		};
	}

	private static AccessAuditRecord.Decision catalogRecord(AccessDecision.Source source, Subject subject) {
		return AccessAuditRecord.decision(decisionOf(source), PolicyScope.CATALOG, TYPE, ID, subject,
				HttpRequest.GET(PATH + QUERY));
	}

	@DisplayName("The detail is kept only for the reasons this module writes itself.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void detailOnlyForModuleWrittenSources(AccessDecision.Source source) {
		AccessAuditRecord.Decision record = catalogRecord(source, SUBJECT);
		boolean moduleWritten = source == AccessDecision.Source.PDP_FAILURE
				|| source == AccessDecision.Source.UNREADABLE_POLICY
				|| source == AccessDecision.Source.ENTITY_UNRENDERABLE;
		assertEquals(moduleWritten ? MODULE_REASON : null, record.detail(),
				String.format("Unexpected detail for %s.", source));
		assertEquals(AccessAuditReason.of(source), record.reason(), "The reason must follow the source.");
	}

	@DisplayName("No field holds the token, a claim value or the credential fingerprint.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void noSecrets(AccessDecision.Source source) {
		String rendered = catalogRecord(source, SUBJECT).toString();
		assertFalse(rendered.contains(TestTokens.UNVALIDATED_TOKEN), "The token must never be audited.");
		assertFalse(rendered.contains(CLAIM_VALUE), "A claim value must never be audited.");
		assertFalse(rendered.contains(SUBJECT.credentialFingerprint()), "The fingerprint must never be audited.");
		assertEquals(IDENTITY, catalogRecord(source, SUBJECT).subject(), "The identity identifies the subject.");
	}

	@DisplayName("An anonymous subject is audited as anonymous.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void anonymousSubject(AccessDecision.Source source) {
		assertEquals(AccessAuditRecord.ANONYMOUS_SUBJECT, catalogRecord(source, Subject.ANONYMOUS).subject(),
				"An anonymous caller has no identity to record.");
	}

	@DisplayName("The path carries no query string, and method, scope and resource are recorded.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void requestFields(AccessDecision.Source source) {
		AccessAuditRecord.Decision record = catalogRecord(source, SUBJECT);
		assertEquals(PATH, record.path(), "A filter may name what is probed for, so it is never audited.");
		assertEquals("GET", record.method(), "The method should be recorded.");
		assertEquals(PolicyScope.CATALOG.value(), record.scope(), "The scope should be recorded.");
		assertEquals(TYPE, record.resourceType(), "The type should be recorded.");
		assertEquals(ID.toString(), record.resourceId(), "The id should be recorded.");
		assertTrue(record.requestId() != null && !record.requestId().isBlank(), "A request always has an id.");
		assertNull(record.writtenType(), "Only a contract check names a written resource.");
		assertNull(record.writtenId(), "Only a contract check names a written resource.");
	}

	@DisplayName("Only the contract overload names the written order or quote.")
	@ParameterizedTest
	@EnumSource(AccessDecision.Source.class)
	void writtenResourceOnContractRecords(AccessDecision.Source source) {
		AccessAuditRecord.Decision record = AccessAuditRecord.decision(decisionOf(source),
				PolicyScope.CONTRACT_NEGOTIATION, TYPE, ID, SUBJECT, null, WRITTEN_TYPE, WRITTEN_ID);
		assertEquals(WRITTEN_TYPE, record.writtenType(), "The written type should be recorded.");
		assertEquals(WRITTEN_ID.toString(), record.writtenId(), "The written id should be recorded.");
		assertEquals(TYPE, record.resourceType(), "The resource stays the offering whose policy was evaluated.");
		assertEquals(PolicyScope.CONTRACT_NEGOTIATION.value(), record.scope(), "The scope should be recorded.");
		if (source == AccessDecision.Source.ENTITY_UNRENDERABLE) {
			assertTrue(record.detail().contains(WRITTEN_ID.toString()),
					"An unrenderable contract decision is about the written resource.");
		}
	}

	@DisplayName("Without a request, method, path and request id are absent.")
	@Test
	void noRequest() {
		AccessAuditRecord.Decision record = AccessAuditRecord.decision(AccessDecision.defaultDecision(true),
				PolicyScope.CATALOG, TYPE, null, SUBJECT, null);
		assertNull(record.method(), "No request, no method.");
		assertNull(record.path(), "No request, no path.");
		assertNull(record.requestId(), "No request, no request id.");
		assertNull(record.resourceId(), "An unusable id is recorded as absent.");
	}

	@DisplayName("All records of one request share its id.")
	@Test
	void recordsShareRequestId() {
		HttpRequest<?> request = HttpRequest.GET(PATH);
		AccessAuditRecord.Decision first = AccessAuditRecord.decision(AccessDecision.defaultDecision(true),
				PolicyScope.CATALOG, TYPE, ID, SUBJECT, request);
		AccessAuditRecord.Decision second = AccessAuditRecord.decision(AccessDecision.defaultDecision(false),
				PolicyScope.CATALOG, TYPE, ID, SUBJECT, request);
		assertEquals(first.requestId(), second.requestId(), "The request id must be resolved once per request.");
	}
}
