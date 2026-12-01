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

import java.net.URI;
import java.util.Optional;
import java.util.function.Function;

/**
 * Has the PDP decide every {@code get} of a governed entity in a request, at scope {@code catalog}, over its own and its
 * composed entities' policies, which {@link PolicyResolver} reads from the adapter; a denial is an empty
 * {@code Mono}, so the controller answers the same {@code 404} as for a genuine miss, and {@code mode: observe} logs it
 * instead. A read outside a request (migration, notifications, outbox) passes through unfiltered, and so do lists
 * until AP-12. Writes pass through too: the controller gates them with this read before writing (AP-23).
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
		log.info(OBSERVED_DENIAL, method, type, id, subject.isAnonymous() ? ANONYMOUS_IDENTITY : subject.identity(),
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
			// once per entity, shared by every carried policy; may fetch a @schemaLocation schema synchronously (AP-12)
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
		return delegate.findEntities(offset, limit, entityClass, query, ids, types);
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, String entityType,
			Class<T> entityClass, EntityQuery query) {
		return delegate.findEntities(offset, limit, entityType, entityClass, query);
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
			EntityQuery query, String ids, Function<String, Class<? extends T>> typeToClass) {
		return delegate.findEntitiesPolymorphic(offset, limit, types, query, ids, typeToClass);
	}

	@Override
	public <T> Mono<Void> createDomainEntity(T domainEntity) {
		return delegate.createDomainEntity(domainEntity);
	}

	// Evicted only after the write succeeded, and awaited, so this process reads the change at once. Only here: in the
	// split deployment a ServiceSpecification is written through service-catalog, so product-catalog's node for it
	// stays stale for up to decision-ttl unless both share one Redis. evict never errors, so a committed write never
	// reports a failure.
	@Override
	public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
		return delegate.updateDomainEntity(id, domainEntity).then(compositionCache.evict(id));
	}

	@Override
	public Mono<Void> deleteDomainEntity(URI id) {
		return delegate.deleteDomainEntity(id).then(compositionCache.evict(id.toString()));
	}
}
