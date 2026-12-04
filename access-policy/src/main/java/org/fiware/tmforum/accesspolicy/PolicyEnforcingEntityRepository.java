package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.http.server.util.HttpClientAddressResolver;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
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

	static final String ACTION_READ = "read";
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
	static final String OBSERVED_DENIAL = "Observe mode admits a read enforce would drop: request {}, resource {} {}, "
			+ "subject {}, source {}, policy {}, reason {}";

	private final EntityRepository delegate;
	private final PolicyCarriers policyCarriers;
	private final PolicyResolver policyResolver;
	private final DecisionCache decisionCache;
	private final CompositionCache compositionCache;
	private final AccessPolicyProperties properties;
	private final PolicyResourceRenderer renderer;
	private final HttpClientAddressResolver clientAddressResolver;
	private final ListSlots listSlots = new ListSlots();

	public PolicyEnforcingEntityRepository(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			PolicyResolver policyResolver, DecisionCache decisionCache, CompositionCache compositionCache,
			AccessPolicyProperties properties, PolicyResourceRenderer renderer,
			HttpClientAddressResolver clientAddressResolver) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.policyResolver = policyResolver;
		this.decisionCache = decisionCache;
		this.compositionCache = compositionCache;
		this.properties = properties;
		this.renderer = renderer;
		this.clientAddressResolver = clientAddressResolver;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	public EntityRepository getDelegate() {
		return delegate;
	}

	@Override
	public <T> Mono<T> get(URI id, Class<T> entityClass) {
		// read on the calling thread: the request context is not propagated into the delegate's pipeline
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty() || !policyCarriers.isGoverned(entityClass)) {
			return delegate.get(id, entityClass);
		}
		// a request the filter did not run for is anonymous, never unchecked
		Subject subject = SubjectResolutionFilter.subjectOf(request.get()).orElse(Subject.ANONYMOUS);
		String type = resourceType(id, entityClass);
		// a DELETE or PATCH reads first, so the method tells a would-be-blocked write from a GET
		String method = request.get().getMethodName();
		// the one outcome per entity: AP-18 audits it here
		return delegate.get(id, entityClass)
				.filterWhen(entity -> decide(entity, type, id, subject).map(decision -> admits(decision, method, type,
						id, subject)));
	}

	/** Enforces the outcome, or in {@code observe} admits it whatever it is and logs a would-be drop. */
	private boolean admits(AccessDecision decision, String method, String type, URI id, Subject subject) {
		if (decision.permitted()) {
			return true;
		}
		// read per call, never cached, so the mode can change at runtime
		if (properties.getMode() != Mode.OBSERVE) {
			return false;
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
		return policies
				// the composition walk may complete on the adapter's I/O thread, and the render below may block
				.publishOn(Schedulers.boundedElastic())
				.flatMap(resolved -> decide(resolved, entity, type, id, subject));
	}

	private Mono<AccessDecision> decide(ResolvedPolicies resolved, Object entity, String type, URI id,
			Subject subject) {
		boolean defaultAllows = properties.getDefaultDecision() == Decision.ALLOW;
		// a container's policy may narrow but never widen the default: no container writer can expose an entity
		if (resolved.isEmpty() || (resolved.containerHeldOnly() && !defaultAllows)) {
			return Mono.just(AccessDecision.defaultDecision(defaultAllows));
		}
		ValidationRequest.Resource resource;
		try {
			// once per entity, shared by every carried policy; synchronous and may load a @schemaLocation schema, so
			// decide publishes it on boundedElastic
			resource = new ValidationRequest.Resource(type, id.toString(), renderer.render(entity));
		} catch (EntityUnrenderableException e) {
			return Mono.just(AccessDecision.entityUnrenderable(e.getMessage()));
		}
		// unreadable first: they cost no PDP call and, failing closed, spare every other one
		Flux<AccessDecision> unreadable = Flux.fromIterable(resolved.unreadable())
				.map(policy -> policy.decision(properties.isFailOpen()));
		Flux<AccessDecision> carried = Flux.fromIterable(resolved.policies().entrySet())
				.concatMap(policy -> decisionCache.decide(policy.getKey(), policy.getValue(),
						PolicyScope.CATALOG.value(), ACTION_READ, resource, subject));
		// the first denial ends the check, so no further PDP call is made
		return Flux.concat(unreadable, carried).takeUntil(decision -> !decision.permitted()).last();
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
		return list(request.get(), offset, limit,
				(storageOffset, window) -> delegate.findEntities(storageOffset, window, entityClass, query, ids, types));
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
		return list(request.get(), offset, limit, (storageOffset, window) -> delegate.findEntitiesPolymorphic(
				storageOffset, window, types, query, ids, typeToClass));
	}

	private <T> boolean anyGoverned(String types, Function<String, Class<? extends T>> typeToClass) {
		return types != null && Arrays.stream(types.split(TYPE_SEPARATOR)).map(String::trim).map(typeToClass)
				.filter(Objects::nonNull).anyMatch(policyCarriers::isGoverned);
	}

	// called on the request thread, the only one that knows the subject
	private <T> Mono<PagedResult<T>> list(HttpRequest<?> request, Integer offset, Integer limit,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch) {
		Subject subject = SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS);
		String method = request.getMethodName();
		String slotKey = subject.isAnonymous() ? anonymousSlotKey(request) : subject.identity();
		AtomicInteger unusable = new AtomicInteger();
		Function<T, Mono<Boolean>> admit = entity -> admit(entity, method, subject, unusable);
		Mono<PagedResult<T>> listed = properties.getMode() == Mode.OBSERVE
				? fetch.apply(offset, limit).flatMap(page -> observed(page, admit, slotKey))
				: withinListCapacity(slotKey, () -> enforced(offset, limit, fetch, admit,
						reason -> logDegraded(reason, request.getPath(), offset, limit)));
		// one line per list, however many of its entities lack a usable id; logged before the page is passed on,
		// since doFinally would run only after a blocking caller already has it
		Runnable warnUnusable = () -> {
			int count = unusable.getAndSet(0);
			if (count > 0) {
				log.warn(UNUSABLE_IDS_LOG, count, request.getPath());
			}
		};
		return listed.doOnSuccess(page -> warnUnusable.run()).doOnError(e -> warnUnusable.run())
				.doOnCancel(warnUnusable);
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
	 * fails for capacity: without a slot, or past {@code max-scan} items, the rest stays undecided.
	 */
	private <T> Mono<PagedResult<T>> observed(PagedResult<T> page, Function<T, Mono<Boolean>> admit, String slotKey) {
		List<T> items = page.items();
		int decided = Math.min(items.size(), properties.getMaxScan());
		if (decided < items.size()) {
			log.warn(OBSERVE_PARTIAL_LOG, items.size() - decided, items.size());
		}
		return withinListCapacity(slotKey, () -> PageRefill.admitted(items.subList(0, decided), admit).then())
				.onErrorResume(ListCapacityExceededException.class, e -> {
					log.warn(OBSERVE_UNDECIDED_LOG, items.size(), e.getMessage());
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
			Consumer<PageRefill.ExactDegrade> degraded) {
		if (limit == null) {
			// unpaged, or the backend's default page: there is no client page to refill, and no count to correct
			boolean upstream = properties.getTotalCount() == TotalCount.UPSTREAM;
			return fetch.apply(offset, null).flatMap(page -> PageRefill.admitted(page.items(), admit).collectList()
					.map(items -> new PagedResult<>(items, page.offset(), page.limit(),
							upstream ? page.totalCount() : null)));
		}
		PageRefill.RefillBounds bounds = new PageRefill.RefillBounds(properties.getOverfetchFactor(),
				properties.getMaxWindow(), properties.getMaxScan());
		return PageRefill.fill(Objects.requireNonNullElse(offset, FIRST_OFFSET), limit, bounds,
				properties.getTotalCount(), fetch, admit, degraded);
	}

	/**
	 * Decides one listed entity off the event loop. An ungoverned runtime class passes, as {@code get} never decides it.
	 * A governed one without a usable id is denied undecided and counted in {@code unusable}.
	 */
	private Mono<Boolean> admit(Object entity, String method, Subject subject, AtomicInteger unusable) {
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
			return Mono.just(admits(AccessDecision.entityUnrenderable(listed.unusableReason()), method, type, null,
					subject));
		}
		String type = resourceType(id, entityClass);
		// the delegate may emit on the event loop: keep the resolver's synchronous part off it, too
		return Mono.defer(() -> decideListed(entity, type, id, subject))
				.subscribeOn(Schedulers.boundedElastic())
				.map(decision -> {
					failOnPdpOutage(decision);
					return admits(decision, method, type, id, subject);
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
	// and evict through CompositionCache's EntityChangeListener instead. Evicted after the write succeeded, and
	// awaited; evict never errors, so a committed write never reports a failure.
	@Override
	public <T> Mono<Void> createDomainEntity(T domainEntity) {
		return delegate.createDomainEntity(domainEntity).then(Mono.defer(() -> evictCreated(domainEntity)));
	}

	@Override
	public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
		return delegate.updateDomainEntity(id, domainEntity).then(compositionCache.evict(id));
	}

	@Override
	public Mono<Void> deleteDomainEntity(URI id) {
		return delegate.deleteDomainEntity(id).then(compositionCache.evict(id.toString()));
	}

	// only a governed entity with a usable id can have a cached node
	private Mono<Void> evictCreated(Object entity) {
		URI id = policyCarriers.idOf(entity).id();
		return id == null ? Mono.empty() : compositionCache.evict(id.toString());
	}
}
