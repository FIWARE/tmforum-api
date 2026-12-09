package org.fiware.tmforum.accesspolicy;

import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpRequest;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord.ListSummary;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.ListDetail;

import java.net.URI;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * The audit of one list call: counts its decisions into one {@link ListSummary} and publishes per-entity records as
 * {@code audit.list-detail} asks. Thread-safe, as a refill decides entities concurrently.
 */
class ListAudit {

	/** Audits nothing, so a list with the audit off does no per-entity audit work. */
	static final ListAudit DISABLED = new ListAudit() {

		@Override
		boolean record(AccessDecision decision, String type, @Nullable URI id) {
			return false;
		}

		@Override
		void undecided(long count) {
		}

		@Override
		void publishSummary(ListSummary.Outcome outcome) {
		}
	};

	private final AccessAuditPublisher publisher;
	private final AccessPolicyProperties properties;
	private final HttpRequest<?> request;
	private final Subject subject;
	private final String resourceTypes;
	private final LongAdder permitted = new LongAdder();
	private final LongAdder undecided = new LongAdder();
	private final Map<AccessAuditReason, LongAdder> deniedByReason = new ConcurrentHashMap<>();
	// insertions are synchronized on the map, so it never holds more than MAX_SUMMARY_POLICIES uids
	private final Map<String, LongAdder> deniedByPolicy = new ConcurrentHashMap<>();
	private final AtomicBoolean policiesTruncated = new AtomicBoolean();
	private final AtomicBoolean summaryPublished = new AtomicBoolean();

	/** Created on the request thread, for a list of {@code resourceTypes} at scope {@code catalog}. */
	ListAudit(AccessAuditPublisher publisher, AccessPolicyProperties properties, HttpRequest<?> request,
			Subject subject, String resourceTypes) {
		this.publisher = publisher;
		this.properties = properties;
		this.request = request;
		this.subject = subject;
		this.resourceTypes = resourceTypes;
	}

	private ListAudit() {
		this(null, null, null, null, null);
	}

	/**
	 * Counts {@code decision}, and publishes its own record when {@code audit.list-detail} asks for it. Returns whether
	 * it did, so the caller logs an observe line only for a denial no record holds.
	 */
	boolean record(AccessDecision decision, String type, @Nullable URI id) {
		if (decision.permitted()) {
			permitted.increment();
		} else {
			deniedByReason.computeIfAbsent(AccessAuditReason.of(decision.source()), reason -> new LongAdder())
					.increment();
			countPolicy(decision.policyUid());
		}
		// read per call, so the detail can change at runtime
		ListDetail detail = properties.getAudit().getListDetail();
		boolean wanted = detail == ListDetail.ALL || (detail == ListDetail.DENIED && !decision.permitted());
		if (!wanted || !publisher.isEnabled()) {
			return false;
		}
		publisher.publish(AccessAuditRecord.decision(decision, PolicyScope.CATALOG, type, id, subject, request));
		return true;
	}

	/** Counts returned items no decision was made for. */
	void undecided(long count) {
		undecided.add(count);
	}

	/** Publishes the list's one summary; every call after the first does nothing. */
	void publishSummary(ListSummary.Outcome outcome) {
		if (!summaryPublished.compareAndSet(false, true)) {
			return;
		}
		// a failed list may still be recording on other threads, so the totals are derived from one snapshot: the
		// policies first, as record counts a denial's reason before its policy, so no policy count exceeds its reason's
		Map<String, Long> byPolicy = new LinkedHashMap<>();
		deniedByPolicy.forEach((uid, count) -> byPolicy.put(uid, count.sum()));
		Map<AccessAuditReason, Long> byReason = new EnumMap<>(AccessAuditReason.class);
		deniedByReason.forEach((reason, count) -> byReason.put(reason, count.sum()));
		long denied = byReason.values().stream().mapToLong(Long::longValue).sum();
		long permittedCount = permitted.sum();
		publisher.publish(new ListSummary(Instant.now(), PolicyScope.CATALOG.value(), resourceTypes,
				AccessAuditRecord.subjectOf(subject), request.getMethodName(), request.getPath(),
				AccessAuditRequestId.of(request), permittedCount + denied, permittedCount, denied, undecided.sum(),
				byReason, byPolicy, policiesTruncated.get(), outcome));
	}

	private void countPolicy(@Nullable String uid) {
		if (uid == null) {
			return;
		}
		LongAdder count = deniedByPolicy.get(uid);
		if (count == null) {
			synchronized (deniedByPolicy) {
				count = deniedByPolicy.get(uid);
				if (count == null) {
					if (deniedByPolicy.size() >= ListSummary.MAX_SUMMARY_POLICIES) {
						policiesTruncated.set(true);
						return;
					}
					count = new LongAdder();
					deniedByPolicy.put(uid, count);
				}
			}
		}
		count.increment();
	}
}
