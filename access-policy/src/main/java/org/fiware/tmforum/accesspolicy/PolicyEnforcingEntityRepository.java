package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Decision;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.Mode;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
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
	private static final String NGSI_LD_ID_PREFIX = "urn:ngsi-ld:";
	private static final char ID_SEPARATOR = ':';
	private static final String ANONYMOUS_IDENTITY = "anonymous";
	private static final String ABSENT_ID = "absent";
	private static final String TYPE_SEPARATOR = ",";
	// the adapters read a null offset as the first entity
	private static final int FIRST_OFFSET = 0;
	private static final String UNUSABLE_ID_LOG = "The id of a listed {} cannot decide it ({}), so it is denied.";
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
	private final AtomicInteger listsInFlight = new AtomicInteger();

	public PolicyEnforcingEntityRepository(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers,
			PolicyResolver policyResolver, DecisionCache decisionCache, CompositionCache compositionCache,
			AccessPolicyProperties properties, PolicyResourceRenderer renderer) {
		this.delegate = delegate;
		this.policyCarriers = policyCarriers;
		this.policyResolver = policyResolver;
		this.decisionCache = decisionCache;
		this.compositionCache = compositionCache;
		this.properties = properties;
		this.renderer = renderer;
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
		return policyResolver.resolve(entity, id, PolicyScope.CATALOG)
				.flatMap(resolved -> decide(resolved, entity, type, id, subject));
	}

	private Mono<AccessDecision> decide(ResolvedPolicies resolved, Object entity, String type, URI id,
			Subject subject) {
		if (resolved.isEmpty()) {
			return Mono.just(AccessDecision.defaultDecision(properties.getDefaultDecision() == Decision.ALLOW));
		}
		ValidationRequest.Resource resource;
		try {
			// once per entity, shared by every carried policy; synchronous and may load a @schemaLocation schema, so
			// list callers run decide on boundedElastic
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
		String value = id.toString();
		if (value.startsWith(NGSI_LD_ID_PREFIX)) {
			int end = value.indexOf(ID_SEPARATOR, NGSI_LD_ID_PREFIX.length());
			if (end > NGSI_LD_ID_PREFIX.length()) {
				return value.substring(NGSI_LD_ID_PREFIX.length(), end);
			}
		}
		return entityClass.getSimpleName();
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
		Function<T, Mono<Boolean>> admit = entity -> admit(entity, method, subject);
		return withinListCapacity(() -> decidedList(offset, limit, fetch, admit));
	}

	/**
	 * Bounds the decided lists in flight across all requests: each may read {@code max-scan} entities and ask the PDP
	 * for every one, so one past {@code max-concurrent-lists} fails at once instead of queueing on the shared workers.
	 */
	private <T> Mono<T> withinListCapacity(Supplier<Mono<T>> list) {
		return Mono.defer(() -> {
			int capacity = properties.getMaxConcurrentLists();
			if (listsInFlight.incrementAndGet() > capacity) {
				listsInFlight.decrementAndGet();
				return Mono.error(new ListCapacityExceededException(capacity));
			}
			// released on completion, error and cancellation alike
			return Mono.defer(list).doFinally(signal -> listsInFlight.decrementAndGet());
		});
	}

	/**
	 * {@code observe} decides and logs the one page the delegate returns and keeps it as is, total included;
	 * {@code enforce} refills, or filters the one page a null {@code limit} asks for.
	 */
	private <T> Mono<PagedResult<T>> decidedList(Integer offset, Integer limit,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit) {
		if (properties.getMode() == Mode.OBSERVE) {
			return fetch.apply(offset, limit).flatMap(page -> admitted(page.items(), admit).then(Mono.just(page)));
		}
		if (limit == null) {
			// unpaged, or the backend's default page: there is no client page to refill
			return fetch.apply(offset, null).flatMap(page -> admitted(page.items(), admit).collectList()
					.map(items -> new PagedResult<>(items, page.offset(), page.limit(), null)));
		}
		PageRefill.RefillBounds bounds = new PageRefill.RefillBounds(properties.getOverfetchFactor(),
				properties.getMaxWindow(), properties.getMaxScan());
		return PageRefill.fill(Objects.requireNonNullElse(offset, FIRST_OFFSET), limit, bounds, fetch, admit);
	}

	private static <T> Flux<T> admitted(Iterable<T> items, Function<T, Mono<Boolean>> admit) {
		return Flux.fromIterable(items).flatMapSequential(
				item -> admit.apply(item).filter(Boolean::booleanValue).map(admitted -> item),
				PageRefill.DECISION_CONCURRENCY);
	}

	/** Decides one listed entity off the event loop. An ungoverned runtime class passes, as {@code get} never decides it. */
	private Mono<Boolean> admit(Object entity, String method, Subject subject) {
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
			log.warn(UNUSABLE_ID_LOG, entityClass.getName(), listed.unusableReason());
			return Mono.just(admits(AccessDecision.entityUnrenderable(listed.unusableReason()), method, type, null,
					subject));
		}
		String type = resourceType(id, entityClass);
		// rendering is synchronous and may block on a schema load, and the delegate may emit on the event loop
		return Mono.defer(() -> decide(entity, type, id, subject))
				.subscribeOn(Schedulers.boundedElastic())
				.map(decision -> admits(decision, method, type, id, subject));
	}

	@Override
	public <T> Mono<Void> createDomainEntity(T domainEntity) {
		return delegate.createDomainEntity(domainEntity);
	}

	// For direct EntityRepository writers only: API writes go through an EntityEventPublisher straight to the adapter
	// and evict through CompositionCache's EntityChangeListener instead. Evicted after the write succeeded, and
	// awaited; evict never errors, so a committed write never reports a failure.
	@Override
	public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
		return delegate.updateDomainEntity(id, domainEntity).then(compositionCache.evict(id));
	}

	@Override
	public Mono<Void> deleteDomainEntity(URI id) {
		return delegate.deleteDomainEntity(id).then(compositionCache.evict(id.toString()));
	}
}
