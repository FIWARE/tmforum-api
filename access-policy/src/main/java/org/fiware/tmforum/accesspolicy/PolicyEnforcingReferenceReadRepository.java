package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.StoredReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drops every reference to a governed entity the request's subject may not read, decided like
 * {@link PolicyEnforcingEntityRepository#get}, so a hidden entity resolves like an unknown id, version label included
 * (D2, AP-5). A governed type whose carrier is not on this classpath cannot be decided and is dropped. Ungoverned
 * types, and every lookup outside a request (migration, outbox, notifications), pass through unfiltered. Inside a
 * request, the lookup that takes the request past {@code max-references} ids, summed over all its lookups, is refused
 * before it reads.
 */
@Slf4j
@Singleton
@Primary
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyEnforcingReferenceReadRepository implements ReferenceReadRepository {

	static final String NO_CARRIER_REASON = "no carrier of its type is on this classpath";
	static final String UNUSABLE_ID_REASON = "its id is not a URI";
	private static final String UNDECIDABLE_LOG = "The reference {} of type {} cannot be decided here ({}).";
	// one counter per request, shared by every lookup it makes, concurrent ones included
	static final String REFERENCE_BUDGET_ATTRIBUTE = PolicyEnforcingReferenceReadRepository.class.getName()
			+ ".referenced";
	private static final int SINGLE_REFERENCE = 1;

	private final ReferenceReadRepository delegate;
	private final PolicyEnforcingEntityRepository entityDecorator;
	private final PolicyCarriers policyCarriers;
	private final AccessPolicyProperties properties;

	public PolicyEnforcingReferenceReadRepository(@StorageAdapter ReferenceReadRepository delegate,
			PolicyEnforcingEntityRepository entityDecorator, PolicyCarriers policyCarriers,
			AccessPolicyProperties properties) {
		this.delegate = delegate;
		this.entityDecorator = entityDecorator;
		this.policyCarriers = policyCarriers;
		this.properties = properties;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	public ReferenceReadRepository getDelegate() {
		return delegate;
	}

	@Override
	public Mono<StoredReference> referenceExists(String id, List<String> acceptedTypes) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty()) {
			return delegate.referenceExists(id, acceptedTypes);
		}
		return overBudget(request.get(), SINGLE_REFERENCE).<Mono<StoredReference>>map(Mono::error)
				.orElseGet(() -> delegate.referenceExists(id, acceptedTypes)
						.filterWhen(ref -> readable(request.get(), ref)));
	}

	@Override
	public Mono<StoredReference> findReference(String id) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty()) {
			return delegate.findReference(id);
		}
		return overBudget(request.get(), SINGLE_REFERENCE).<Mono<StoredReference>>map(Mono::error)
				.orElseGet(() -> delegate.findReference(id).filterWhen(ref -> readable(request.get(), ref)));
	}

	/** One delegate lookup for all ids, then one gate per governed reference it emits. */
	@Override
	public Flux<StoredReference> findReferences(Collection<String> ids) {
		// captured at entry: the pipeline may be subscribed, and emit, on a thread without the request
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		if (request.isEmpty()) {
			return delegate.findReferences(ids);
		}
		return overBudget(request.get(), (int) ids.stream().distinct().count())
				.<Flux<StoredReference>>map(Flux::error)
				.orElseGet(() -> delegate.findReferences(ids).collectList().flatMapMany(refs -> PageRefill.admitted(refs, ref -> readable(request.get(), ref))));
	}

	/**
	 * Adds {@code ids} to the request's count and returns the refusal once the count passes {@code max-references}.
	 * Counted on the body alone, before the lookup, so the refusal says nothing about what is stored.
	 */
	private Optional<ReferenceLimitExceededException> overBudget(HttpRequest<?> request, int ids) {
		AtomicInteger spent;
		synchronized (request) {
			spent = request.getAttribute(REFERENCE_BUDGET_ATTRIBUTE, AtomicInteger.class).orElseGet(() -> {
				AtomicInteger fresh = new AtomicInteger();
				request.setAttribute(REFERENCE_BUDGET_ATTRIBUTE, fresh);
				return fresh;
			});
		}
		int total = spent.addAndGet(ids);
		return total > properties.getMaxReferences()
				? Optional.of(new ReferenceLimitExceededException(total, properties.getMaxReferences()))
				: Optional.empty();
	}

	private Mono<Boolean> readable(HttpRequest<?> request, StoredReference ref) {
		Optional<Class<?>> carried = policyCarriers.governedTypeOf(ref.type());
		Optional<URI> id = parsed(ref.id());
		if (carried.isEmpty()) {
			return Mono.just(!isGovernedAnywhere(ref.type())
					|| admitsUndecidable(request, ref, id.orElse(null), NO_CARRIER_REASON));
		}
		if (id.isEmpty()) {
			return Mono.just(admitsUndecidable(request, ref, null, UNUSABLE_ID_REASON));
		}
		// an empty gate is a denial, or an entity gone since the lookup: either way it does not exist for the caller
		return entityDecorator.gated(request, id.get(), carried.get()).hasElement();
	}

	private static Optional<URI> parsed(String id) {
		if (id == null) {
			return Optional.empty();
		}
		try {
			return Optional.of(new URI(id));
		} catch (URISyntaxException e) {
			return Optional.empty();
		}
	}

	// Set.of rejects a null lookup
	private boolean isGovernedAnywhere(String type) {
		return type != null && properties.governedTypes().contains(type);
	}

	// fails closed like an unrenderable entity: enforce drops it, observe admits it, audited or with the usual log
	// id is null only when the stored id is not a URI; observe mode's INFO line then reads it as absent
	private boolean admitsUndecidable(HttpRequest<?> request, StoredReference ref, URI id, String reason) {
		log.debug(UNDECIDABLE_LOG, ref.id(), ref.type(), reason);
		Subject subject = SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS);
		AccessDecision decision = AccessDecision.entityUnrenderable(reason);
		boolean audited = entityDecorator.audit(request, decision, ref.type(), id, subject);
		return entityDecorator.admits(decision, request.getMethodName(), ref.type(), id, subject, audited);
	}
}
