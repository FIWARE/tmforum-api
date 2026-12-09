package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.http.server.util.HttpClientAddressResolver;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.AccessAuditRecord.ListSummary;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Has the PDP decide every {@code get} of a governed entity in a request, at scope {@code catalog}, over its own and its
 * composed entities' policies, which {@link PolicyResolver} reads from the adapter; a denial is an empty
 * {@code Mono}, so the controller answers the same {@code 404} as for a genuine miss, and {@code mode: observe} logs it
 * instead. Lists of a governed type are refilled in {@code enforce}, so offset and limit index the permitted items,
 * and only logged in {@code observe}. A read outside a request (migration, notifications, outbox) passes through
 * unfiltered. Writes pass through too: the controller gates them with this read before writing (AP-23).
 */
@Slf4j
@Singleton
@Primary
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyEnforcingEntityRepository implements EntityRepository {

	static final String ACTION_READ = PolicyDecider.ACTION_READ;
	private static final String ANONYMOUS_IDENTITY = "anonymous";
	// keeps an anonymous address apart from an identity of the same text in the slot map
	private static final String ANONYMOUS_SLOT_PREFIX = "anonymous@";
	private static final String ABSENT_ID = "absent";
	private static final String TYPE_SEPARATOR = ",";
	// the adapters read a null offset as the first entity
	private static final int FIRST_OFFSET = 0;
	private static final String UNUSABLE_ID_LOG = "The id of a listed {} cannot decide it ({}), so it is denied.";
	private static final String UNUSABLE_IDS_LOG = "Denied {} listed entities of {} without a usable id; DEBUG logs "
			+ "each one's class and reason.";
	private static final String OBSERVE_PARTIAL_LOG = "Observe leaves {} of {} listed entities undecided: past "
			+ "access-policy.max-scan.";
	// path and page only, like the 400 path; the filter is not logged, as it may name what is probed for
	private static final String EXACT_DEGRADED_LOG = "No exact total for {} at offset {}, limit {}: the match set {} "
			+ "access-policy.max-scan of {} entities, so X-Total-Count and the last link are omitted. Raise "
			+ "access-policy.max-scan, or set access-policy.total-count: omit to skip the count.";
	private static final String OVER_BUDGET_REASON = "exceeds";
	private static final String OUTGREW_BUDGET_REASON = "grew past";
	private static final String OBSERVE_UNDECIDED_LOG = "Observe leaves {} listed entities undecided: {}";
	// never claims, token or entity body: they may hold PII and credentials
	private static final String STALE_MEMO_LOG = "Cursor memo entry for {} at offset {}, limit {} is stale; rescanning "
			+ "from storage offset 0.";
	static final String LIST_KIND = "findEntities";
	static final String POLYMORPHIC_LIST_KIND = "findEntitiesPolymorphic";
	static final String OBSERVED_DENIAL = "Observe mode admits a read enforce would drop: request {}, resource {} {}, "
			+ "subject {}, source {}, policy {}, reason {}";

	private final EntityRepository delegate;
	private final PolicyCarriers policyCarriers;
	private final PolicyResolver policyResolver;
	private final PolicyDecider decider;
	private final CompositionCache compositionCache;
	private final AccessPolicyProperties properties;
	private final PolicyResourceRenderer renderer;
	private final HttpClientAddressResolver clientAddressResolver;
	private final AccessAuditPublisher auditPublisher;
	private final CursorMemo cursorMemo;
	private final ListSlots listSlots = new ListSlots();

	@Inject
	public PolicyEnforcingEntityRepository(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			PolicyResolver policyResolver, PolicyDecider decider, CompositionCache compositionCache,
			AccessPolicyProperties properties, PolicyResourceRenderer renderer,
			HttpClientAddressResolver clientAddressResolver, AccessAuditPublisher auditPublisher, CursorMemo cursorMemo) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.policyResolver = policyResolver;
		this.decider = decider;
		this.compositionCache = compositionCache;
		this.properties = properties;
		this.renderer = renderer;
		this.clientAddressResolver = clientAddressResolver;
		this.auditPublisher = auditPublisher;
		this.cursorMemo = cursorMemo;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	public EntityRepository getDelegate() {
		return delegate;
	}

	@Override
	public <T> Mono<T> get(URI id, Class<T> entityClass) {
		// read on the calling thread: the request context is not propagated into the delegate's pipeline
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty()) {
			return delegate.get(id, entityClass);
		}
		return gated(request.get(), id, entityClass);
	}

	/**
	 * The {@code get} decision for a request the caller captured itself: the entity if {@code request}'s subject may
	 * read it or {@code observe} admits it, else empty. An ungoverned class passes through.
	 */
	<T> Mono<T> gated(HttpRequest<?> request, URI id, Class<T> entityClass) {
		return gated(request, id, entityClass, false);
	}

	/**
	 * As {@link #gated}, but an enforced PDP failure errors with {@link PolicyDecisionPointUnavailableException}
	 * instead of hiding the entity: for a caller that must not go on without a verdict.
	 */
	<T> Mono<T> gatedOrUnavailable(HttpRequest<?> request, URI id, Class<T> entityClass) {
		return gated(request, id, entityClass, true);
	}

	private <T> Mono<T> gated(HttpRequest<?> request, URI id, Class<T> entityClass, boolean failOnOutage) {
		if (!policyCarriers.isGoverned(entityClass)) {
			return delegate.get(id, entityClass);
		}
		// a request the filter did not run for is anonymous, never unchecked
		Subject subject = SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS);
		String type = resourceType(id, entityClass);
		// a DELETE or PATCH reads first, so the method tells a would-be-blocked write from a GET
		String method = request.getMethodName();
		// the one outcome per entity, audited before it is enforced, so an enforced outage leaves its record
		return delegate.get(id, entityClass)
				.filterWhen(entity -> decide(entity, type, id, subject).map(decision -> {
					boolean audited = audit(request, decision, type, id, subject);
					if (failOnOutage) {
						failOnPdpOutage(decision);
					}
					return admits(decision, method, type, id, subject, audited);
				}));
	}

	/**
	 * Publishes the {@code catalog} record of {@code decision}, building nothing while the audit is off. Returns whether
	 * it published, so the caller's observe line is decided by the same read of {@code audit.enabled}.
	 */
	boolean audit(HttpRequest<?> request, AccessDecision decision, String type, URI id, Subject subject) {
		if (!auditPublisher.isEnabled()) {
			return false;
		}
		auditPublisher.publish(AccessAuditRecord.decision(decision, PolicyScope.CATALOG, type, id, subject, request));
		return true;
	}

	/**
	 * Enforces the outcome, or in {@code observe} admits it whatever it is and logs a would-be drop, unless
	 * {@code audited} says an audit record of this decision already holds it.
	 */
	boolean admits(AccessDecision decision, String method, String type, URI id, Subject subject, boolean audited) {
		if (decision.permitted()) {
			return true;
		}
		// read per call, never cached, so the mode can change at runtime
		if (properties.getMode() != Mode.OBSERVE) {
			return false;
		}
		if (audited) {
			return true;
		}
		log.info(OBSERVED_DENIAL, method, type, Objects.toString(id, ABSENT_ID), subject.isAnonymous() ? ANONYMOUS_IDENTITY : subject.identity(),
				decision.source(), decision.policyUid(), decision.reason());
		return true;
	}

	/** The entity's single outcome: the default, an unrenderable entity, or the first denial, else the last permit. */
	Mono<AccessDecision> decide(Object entity, String type, URI id, Subject subject) {
		return decideOn(policyResolver.resolve(entity, id, PolicyScope.CATALOG), entity, type, id, subject);
	}

	// a listed entity may lack a relationship list a get returns, so its composition is read from storage as well
	private Mono<AccessDecision> decideListed(Object entity, String type, URI id, Subject subject) {
		return decideOn(policyResolver.resolveListed(entity, id, PolicyScope.CATALOG), entity, type, id, subject);
	}

	private Mono<AccessDecision> decideOn(Mono<ResolvedPolicies> policies, Object entity, String type, URI id,
			Subject subject) {
		return decider.decideOn(policies, PolicyScope.CATALOG, ACTION_READ,
				() -> new ValidationRequest.Resource(type, id.toString(), renderer.render(entity)), subject);
	}

	/** The {@code <type>} of {@code urn:ngsi-ld:<type>:<id>}, else the class's simple name. */
	static String resourceType(URI id, Class<?> entityClass) {
		return PolicyCarriers.typeSegment(id.toString()).orElseGet(entityClass::getSimpleName);
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
			EntityQuery query, String ids, String types) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty() || !policyCarriers.isGoverned(entityClass)) {
			return delegate.findEntities(offset, limit, entityClass, query, ids, types);
		}
		return list(request.get(), entityClass.getSimpleName(), offset, limit,
				(storageOffset, window) -> delegate.findEntities(storageOffset, window, entityClass, query, ids, types),
				new ListedQuery(LIST_KIND, entityClass.getName(), query, ids, types));
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, String entityType,
			Class<T> entityClass, EntityQuery query) {
		return findEntities(offset, limit, entityClass, query, null, entityType);
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
			EntityQuery query, String ids, Function<String, Class<? extends T>> typeToClass) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty() || !anyGoverned(types, typeToClass)) {
			return delegate.findEntitiesPolymorphic(offset, limit, types, query, ids, typeToClass);
		}
		return list(request.get(), types, offset, limit, (storageOffset, window) -> delegate.findEntitiesPolymorphic(
				storageOffset, window, types, query, ids, typeToClass),
				new ListedQuery(POLYMORPHIC_LIST_KIND, types, query, ids, types));
	}

	private <T> boolean anyGoverned(String types, Function<String, Class<? extends T>> typeToClass) {
		return types != null && Arrays.stream(types.split(TYPE_SEPARATOR)).map(String::trim).map(typeToClass)
				.filter(Objects::nonNull).anyMatch(policyCarriers::isGoverned);
	}

	// called on the request thread, the only one that knows the subject
	private <T> Mono<PagedResult<T>> list(HttpRequest<?> request, String resourceTypes, Integer offset, Integer limit,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, ListedQuery listedQuery) {
		Subject subject = SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS);
		String method = request.getMethodName();
		String slotKey = subject.isAnonymous() ? anonymousSlotKey(request) : subject.identity();
		AtomicInteger unusable = new AtomicInteger();
		ListAudit listAudit = auditPublisher.isEnabled()
				? new ListAudit(auditPublisher, properties, request, subject, resourceTypes)
				: ListAudit.DISABLED;
		// set by any PDP_FAILURE decision of the current scan: its page is served but never memoised
		AtomicBoolean transientDecision = new AtomicBoolean();
		Function<T, Mono<Boolean>> admit = entity -> admit(entity, method, subject, unusable, listAudit,
				transientDecision);
		Mono<PagedResult<T>> listed;
		if (properties.getMode() == Mode.OBSERVE) {
			listed = fetch.apply(offset, limit).flatMap(page -> observed(page, admit, slotKey, listAudit));
		} else {
			Optional<MemoRequest> memo = limit != null && properties.getCursorMemo().isEnabled()
					? Optional.of(new MemoRequest(listedQuery.key(cursorMemo, subject), subject, request.getPath(),
							limit, transientDecision))
					: Optional.empty();
			listed = withinListCapacity(slotKey, () -> enforced(offset, limit, fetch, admit,
					reason -> logDegraded(reason, request.getPath(), offset, limit), memo));
		}
		// one line per list, however many of its entities lack a usable id; logged before the page is passed on,
		// since doFinally would run only after a blocking caller already has it
		Runnable warnUnusable = () -> {
			int count = unusable.getAndSet(0);
			if (count > 0) {
				log.warn(UNUSABLE_IDS_LOG, count, request.getPath());
			}
		};
		return listed.doOnSuccess(page -> {
			warnUnusable.run();
			listAudit.publishSummary(ListSummary.Outcome.COMPLETED);
		}).doOnError(e -> {
			warnUnusable.run();
			listAudit.publishSummary(ListSummary.Outcome.FAILED);
		}).doOnCancel(() -> {
			warnUnusable.run();
			listAudit.publishSummary(ListSummary.Outcome.CANCELLED);
		});
	}

	/**
	 * Keys an anonymous list by client address, so one anonymous client cannot hold every anonymous caller's slots.
	 * The address is as trustworthy as the proxy that sets its header; without one, all anonymous lists share a key.
	 */
	private String anonymousSlotKey(HttpRequest<?> request) {
		return ANONYMOUS_SLOT_PREFIX + Objects.toString(clientAddressResolver.resolve(request), ANONYMOUS_IDENTITY);
	}

	/**
	 * Holds a slot of {@link ListSlots} for the list, so each may read {@code max-scan} entities and ask the PDP for
	 * every one; a list past either cap fails at once instead of queueing on the shared workers.
	 */
	private <T> Mono<T> withinListCapacity(String slotKey, Supplier<Mono<T>> list) {
		// released on completion, error and cancellation alike
		return Mono.using(() -> listSlots.acquire(slotKey, properties.getMaxConcurrentLists(),
				properties.getMaxConcurrentListsPerSubject()), key -> Mono.defer(list), listSlots::release);
	}

	/**
	 * Logs the would-be denials of the one page the delegate returned and returns it as is, total included. Never
	 * fails for capacity: without a slot, or past {@code max-scan} items, the rest stays undecided and is counted so.
	 */
	private <T> Mono<PagedResult<T>> observed(PagedResult<T> page, Function<T, Mono<Boolean>> admit, String slotKey,
			ListAudit listAudit) {
		List<T> items = page.items();
		int decided = Math.min(items.size(), properties.getMaxScan());
		if (decided < items.size()) {
			log.warn(OBSERVE_PARTIAL_LOG, items.size() - decided, items.size());
			listAudit.undecided(items.size() - decided);
		}
		return withinListCapacity(slotKey, () -> PageRefill.admitted(items.subList(0, decided), admit).then())
				.onErrorResume(ListCapacityExceededException.class, e -> {
					log.warn(OBSERVE_UNDECIDED_LOG, items.size(), e.getMessage());
					// the items past max-scan are counted already
					listAudit.undecided(decided);
					return Mono.empty();
				})
				.thenReturn(page);
	}

	// every page of a collection above max-scan degrades, so only the rare growth while counting is logged at INFO
	private void logDegraded(PageRefill.ExactDegrade reason, String path, Integer offset, Integer limit) {
		if (reason == PageRefill.ExactDegrade.OUTGREW_BUDGET) {
			log.info(EXACT_DEGRADED_LOG, path, offset, limit, OUTGREW_BUDGET_REASON, properties.getMaxScan());
		} else {
			log.debug(EXACT_DEGRADED_LOG, path, offset, limit, OVER_BUDGET_REASON, properties.getMaxScan());
		}
	}

	/**
	 * Refills the client's page, or filters the one page a null {@code limit} asks for. {@code degraded} gets the
	 * reason when an exact total is dropped because the match set exceeds {@code max-scan}.
	 */
	private <T> Mono<PagedResult<T>> enforced(Integer offset, Integer limit,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
			Consumer<PageRefill.ExactDegrade> degraded, Optional<MemoRequest> memo) {
		if (limit == null) {
			// unpaged, or the backend's default page: there is no client page to refill, and no count to correct
			boolean upstream = properties.getTotalCount() == TotalCount.UPSTREAM;
			return fetch.apply(offset, null).flatMap(page -> PageRefill.admitted(page.items(), admit).collectList()
					.map(items -> new PagedResult<>(items, page.offset(), page.limit(),
							upstream ? page.totalCount() : null)));
		}
		PageRefill.RefillBounds bounds = new PageRefill.RefillBounds(properties.getOverfetchFactor(),
				properties.getMaxWindow(), properties.getMaxScan());
		int first = Objects.requireNonNullElse(offset, FIRST_OFFSET);
		if (memo.isEmpty()) {
			return PageRefill.fill(first, limit, bounds, properties.getTotalCount(), fetch, admit, degraded);
		}
		MemoisedRefill<T> refill = new MemoisedRefill<>(memo.get(), first, bounds, fetch, admit, degraded);
		return cursorMemo.start().flatMap(start -> cursorMemo.lookup(memo.get().key(), first)
				// a corrupted entry is a miss, never a failed list
				.filter(entry -> entry.boundaryId() != null && entry.storageOffset() >= first)
				.flatMap(entry -> refill.resumed(start, entry)
						.onErrorResume(StaleResumeException.class, stale -> {
							log.debug(STALE_MEMO_LOG, memo.get().path(), first, limit);
							return cursorMemo.invalidate(memo.get().key(), first)
									.then(cursorMemo.start())
									.flatMap(refill::fromStart);
						}))
				.switchIfEmpty(Mono.defer(() -> refill.fromStart(start))));
	}

	/** The governed id of a listed entity as the memo's boundary; empty when ungoverned or unusable. */
	private Optional<String> boundaryId(Object entity) {
		return Optional.ofNullable(policyCarriers.idOf(entity).id()).map(URI::toString);
	}

	/**
	 * Decides a resumed refill's boundary like {@link #admit}, but unaudited and never ending the list: a boundary that
	 * is no longer permitted is just stale, and the rescan from offset 0 meets an outage itself.
	 */
	private Mono<Boolean> verifyBoundary(Object entity, Subject subject, AtomicBoolean transientDecision) {
		URI id = policyCarriers.idOf(entity).id();
		if (id == null) {
			return Mono.just(false);
		}
		String type = resourceType(id, entity.getClass());
		return Mono.defer(() -> decideListed(entity, type, id, subject))
				.subscribeOn(Schedulers.boundedElastic())
				.map(decision -> {
					noteTransient(decision, transientDecision);
					return decision.permitted();
				});
	}

	// a fail-open grant is no verdict, so a prefix count built on it would shift pages once the PDP recovers
	private static void noteTransient(AccessDecision decision, AtomicBoolean transientDecision) {
		if (decision.source() == AccessDecision.Source.PDP_FAILURE) {
			transientDecision.set(true);
		}
	}

	/**
	 * Decides one listed entity off the event loop. An ungoverned runtime class passes, as {@code get} never decides it.
	 * A governed one without a usable id is denied undecided and counted in {@code unusable}. Every decision goes to
	 * {@code listAudit} before it is enforced.
	 */
	private Mono<Boolean> admit(Object entity, String method, Subject subject, AtomicInteger unusable,
			ListAudit listAudit, AtomicBoolean transientDecision) {
		Class<?> entityClass = entity.getClass();
		if (!policyCarriers.isGoverned(entityClass)) {
			// ResolvedPolicies.NONE would apply default-decision: deny to it
			return Mono.just(true);
		}
		PolicyCarriers.ListedId listed = policyCarriers.idOf(entity);
		URI id = listed.id();
		if (id == null) {
			// the resource type, the resolver and the PDP all need an id of the entity's own type: fail closed
			String type = entityClass.getSimpleName();
			unusable.incrementAndGet();
			log.debug(UNUSABLE_ID_LOG, entityClass.getName(), listed.unusableReason());
			AccessDecision decision = AccessDecision.entityUnrenderable(listed.unusableReason());
			return Mono.just(admits(decision, method, type, null, subject, listAudit.record(decision, type, null)));
		}
		String type = resourceType(id, entityClass);
		// the delegate may emit on the event loop: keep the resolver's synchronous part off it, too
		return Mono.defer(() -> decideListed(entity, type, id, subject))
				.subscribeOn(Schedulers.boundedElastic())
				.map(decision -> {
					boolean audited = listAudit.record(decision, type, id);
					noteTransient(decision, transientDecision);
					failOnPdpOutage(decision);
					return admits(decision, method, type, id, subject, audited);
				});
	}

	/**
	 * Ends an enforced list at a PDP call without a verdict: every further entity would cost its own failing call, as
	 * failures are never cached. With {@code fail-open} it permits, and {@code observe} only logs, so neither ends.
	 */
	private void failOnPdpOutage(AccessDecision decision) {
		if (decision.source() == AccessDecision.Source.PDP_FAILURE && !decision.permitted()
				&& properties.getMode() == Mode.ENFORCE) {
			throw new PolicyDecisionPointUnavailableException(decision.policyUid(), decision.reason());
		}
	}

	// For direct EntityRepository writers only: API writes go through an EntityEventPublisher straight to the adapter
	// and reach the EntityChangeListener of CompositionCache and CursorMemo instead. Evicted after the write succeeded,
	// and awaited; eviction never errors, so a committed write never reports a failure.
	@Override
	public <T> Mono<Void> createDomainEntity(T domainEntity) {
		return delegate.createDomainEntity(domainEntity).then(Mono.defer(() -> evictCreated(domainEntity)));
	}

	@Override
	public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
		return delegate.updateDomainEntity(id, domainEntity).then(evicted(id));
	}

	@Override
	public Mono<Void> deleteDomainEntity(URI id) {
		return delegate.deleteDomainEntity(id).then(evicted(id.toString()));
	}

	// only a governed entity with a usable id can have a cached node or move the memo
	private Mono<Void> evictCreated(Object entity) {
		URI id = policyCarriers.idOf(entity).id();
		return id == null ? Mono.empty() : evicted(id.toString());
	}

	// never errors, so a committed write never reports a failure; an id that is no URI has no governed type
	private Mono<Void> evicted(String id) {
		return compositionCache.evict(id)
				.then(Mono.fromCallable(() -> URI.create(id)).flatMap(cursorMemo::entityChanged).onErrorComplete());
	}

	/** The parts of a list call the memo key covers, besides the subject. */
	private record ListedQuery(String listKind, String resourceTypes, EntityQuery query, String ids, String types) {

		CursorMemo.MemoKey key(CursorMemo memo, Subject subject) {
			return memo.key(subject, listKind, resourceTypes, query, ids, types);
		}
	}

	/** One enforced, paged list's memo state; {@code transientDecision} is shared with the list's admit function. */
	private record MemoRequest(CursorMemo.MemoKey key, Subject subject, String path, int limit,
			AtomicBoolean transientDecision) {
	}

	/** The refill of one memoised list, either from storage offset 0 or resumed from an entry. */
	private final class MemoisedRefill<T> {

		private final MemoRequest memo;
		private final int offset;
		private final PageRefill.RefillBounds bounds;
		private final BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch;
		private final Function<T, Mono<Boolean>> admit;
		private final Consumer<PageRefill.ExactDegrade> degraded;

		private MemoisedRefill(MemoRequest memo, int offset, PageRefill.RefillBounds bounds,
				BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
				Consumer<PageRefill.ExactDegrade> degraded) {
			this.memo = memo;
			this.offset = offset;
			this.bounds = bounds;
			this.fetch = fetch;
			this.admit = admit;
			this.degraded = degraded;
		}

		/** A scan from storage offset 0, the walk origin of what it records. */
		Mono<PagedResult<T>> fromStart(CursorMemo.Start start) {
			// a discarded stale resume decided only its boundary, which says nothing about this scan
			memo.transientDecision().set(false);
			return refill(Optional.empty()).flatMap(result -> recorded(result, start, start.startedAt()));
		}

		/** Resumes at {@code entry}; errors with {@link StaleResumeException} when its evidence fails. */
		Mono<PagedResult<T>> resumed(CursorMemo.Start start, CursorMemo.Entry entry) {
			return refill(Optional.of(new PageRefill.Resume(offset, entry.storageOffset(), entry.boundaryId())))
					.flatMap(result -> recorded(result, start, entry.prefixSince()));
		}

		private Mono<PageRefill.RefillResult<T>> refill(Optional<PageRefill.Resume> resume) {
			return PageRefill.fill(offset, memo.limit(), bounds, properties.getTotalCount(), fetch, admit, degraded,
					resume, PolicyEnforcingEntityRepository.this::boundaryId,
					entity -> verifyBoundary(entity, memo.subject(), memo.transientDecision()));
		}

		private Mono<PagedResult<T>> recorded(PageRefill.RefillResult<T> result, CursorMemo.Start start,
				long prefixSince) {
			if (result.next().isEmpty() || memo.transientDecision().get()) {
				return Mono.just(result.page());
			}
			PageRefill.Continuation next = result.next().get();
			return cursorMemo.record(memo.key(), next.filteredOffset(), next.storageOffset(), next.boundaryId(),
							start, prefixSince, memo.subject())
					.onErrorComplete()
					.thenReturn(result.page());
		}
	}
}
