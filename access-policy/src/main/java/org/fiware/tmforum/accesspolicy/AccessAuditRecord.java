package org.fiware.tmforum.accesspolicy;

import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpRequest;

import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One entry of the access audit log. Never holds the subject's token, claims or fingerprint, and {@code method},
 * {@code path} and {@code requestId} are null when no request exists.
 */
public sealed interface AccessAuditRecord permits AccessAuditRecord.Decision, AccessAuditRecord.ListSummary {

	/** Stands in for the identity of an anonymous caller. */
	String ANONYMOUS_SUBJECT = "anonymous";

	Instant timestamp();

	String scope();

	String subject();

	@Nullable
	String method();

	@Nullable
	String path();

	@Nullable
	String requestId();

	/** The record of one decision on a single entity, for the given request or none. */
	static Decision decision(AccessDecision decision, PolicyScope scope, String type, @Nullable URI id,
			@Nullable Subject subject, @Nullable HttpRequest<?> request) {
		return decision(decision, scope, type, id, subject, request, detailOf(decision), null, null);
	}

	/**
	 * The record of a contract check on the offering {@code id}, made while writing {@code writtenType}
	 * {@code writtenId}. An {@code ENTITY_UNRENDERABLE} decision is about the written resource, and its detail says so.
	 */
	static Decision decision(AccessDecision decision, PolicyScope scope, String type, @Nullable URI id,
			@Nullable Subject subject, @Nullable HttpRequest<?> request, String writtenType, @Nullable URI writtenId) {
		String detail = decision.source() == AccessDecision.Source.ENTITY_UNRENDERABLE
				? String.format(Decision.WRITTEN_UNRENDERABLE, writtenType, writtenId, decision.reason())
				: detailOf(decision);
		return decision(decision, scope, type, id, subject, request, detail, writtenType, writtenId);
	}

	/** The identity of {@code subject}, or {@link #ANONYMOUS_SUBJECT}; never anything else of the subject. */
	static String subjectOf(@Nullable Subject subject) {
		return subject == null || subject.isAnonymous() ? ANONYMOUS_SUBJECT : subject.identity();
	}

	private static Decision decision(AccessDecision decision, PolicyScope scope, String type, @Nullable URI id,
			@Nullable Subject subject, @Nullable HttpRequest<?> request, @Nullable String detail,
			@Nullable String writtenType, @Nullable URI writtenId) {
		return new Decision(Instant.now(), decision.permitted(), AccessAuditReason.of(decision.source()), detail,
				decision.policyUid(), scope.value(), type, id == null ? null : id.toString(), subjectOf(subject),
				request == null ? null : request.getMethodName(), request == null ? null : request.getPath(),
				request == null ? null : AccessAuditRequestId.of(request), writtenType,
				writtenId == null ? null : writtenId.toString());
	}

	// a PDP's reason may echo the presented claims, so only the texts this module writes itself are kept
	private static String detailOf(AccessDecision decision) {
		return Decision.DETAILED_SOURCES.contains(decision.source()) ? decision.reason() : null;
	}

	/**
	 * One decision. {@code resourceType}/{@code resourceId} name the entity whose policy was evaluated;
	 * {@code writtenType}/{@code writtenId} the order or quote being written, on {@code contract.negotiation} only.
	 */
	record Decision(Instant timestamp, boolean permitted, AccessAuditReason reason, @Nullable String detail,
			@Nullable String policyUid, String scope, String resourceType, @Nullable String resourceId,
			String subject, @Nullable String method, @Nullable String path, @Nullable String requestId,
			@Nullable String writtenType, @Nullable String writtenId) implements AccessAuditRecord {

		static final Set<AccessDecision.Source> DETAILED_SOURCES = Set.of(AccessDecision.Source.PDP_FAILURE,
				AccessDecision.Source.UNREADABLE_POLICY, AccessDecision.Source.ENTITY_UNRENDERABLE);
		static final String WRITTEN_UNRENDERABLE = "the written %s %s could not be rendered: %s";
	}

	/**
	 * The aggregate of one list's decisions. {@code undecided} counts returned items no decision was made for, which
	 * only {@code observe} leaves; {@code deniedByPolicy} holds at most {@link #MAX_SUMMARY_POLICIES} uids.
	 */
	record ListSummary(Instant timestamp, String scope, String resourceTypes, String subject, @Nullable String method,
			@Nullable String path, @Nullable String requestId, long decided, long permitted, long denied,
			long undecided, Map<AccessAuditReason, Long> deniedByReason, Map<String, Long> deniedByPolicy,
			boolean policiesTruncated, Outcome outcome) implements AccessAuditRecord {

		public static final int MAX_SUMMARY_POLICIES = 10;

		public ListSummary {
			Objects.requireNonNull(outcome, "outcome");
			deniedByReason = deniedByReason.isEmpty() ? Map.of()
					: Collections.unmodifiableMap(new EnumMap<>(deniedByReason));
			deniedByPolicy = Collections.unmodifiableMap(new LinkedHashMap<>(deniedByPolicy));
		}

		/** How the list request ended. */
		public enum Outcome {
			COMPLETED, FAILED, CANCELLED
		}
	}
}
