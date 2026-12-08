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

/**
 * Drops every reference to a governed entity the request's subject may not read, decided like
 * {@link PolicyEnforcingEntityRepository#get}, so a hidden entity resolves like an unknown id, version label included
 * (D2, AP-5). A governed type whose carrier is not on this classpath cannot be decided and is dropped. Ungoverned
 * types, and every lookup outside a request (migration, outbox, notifications), pass through unfiltered.
 */
@Slf4j
@Singleton
@Primary
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyEnforcingReferenceReadRepository implements ReferenceReadRepository {

	static final String NO_CARRIER_REASON = "no carrier of its type is on this classpath";
	static final String UNUSABLE_ID_REASON = "its id is not a URI";
	private static final String UNDECIDABLE_LOG = "The reference {} of type {} cannot be decided here ({}).";

	private final ReferenceReadRepository delegate;
	private final PolicyEnforcingEntityRepository entityDecorator;
	private final PolicyCarriers policyCarriers;

	public PolicyEnforcingReferenceReadRepository(@StorageAdapter ReferenceReadRepository delegate,
			PolicyEnforcingEntityRepository entityDecorator, PolicyCarriers policyCarriers) {
		this.delegate = delegate;
		this.entityDecorator = entityDecorator;
		this.policyCarriers = policyCarriers;
	}

	/** The undecorated adapter, exposed so the wiring can be asserted on a running context. */
	public ReferenceReadRepository getDelegate() {
		return delegate;
	}

	@Override
	public Mono<StoredReference> referenceExists(String id, List<String> acceptedTypes) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		Mono<StoredReference> found = delegate.referenceExists(id, acceptedTypes);
		return request.isEmpty() ? found : found.filterWhen(ref -> readable(request.get(), ref));
	}

	@Override
	public Mono<StoredReference> findReference(String id) {
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		Mono<StoredReference> found = delegate.findReference(id);
		return request.isEmpty() ? found : found.filterWhen(ref -> readable(request.get(), ref));
	}

	/** One delegate lookup for all ids, then one gate per governed reference it emits. */
	@Override
	public Flux<StoredReference> findReferences(Collection<String> ids) {
		// captured at entry: the pipeline may be subscribed, and emit, on a thread without the request
		Optional<HttpRequest<Object>> request = ServerRequestContext.currentRequest();
		Flux<StoredReference> found = delegate.findReferences(ids);
		if (request.isEmpty()) {
			return found;
		}
		return found.collectList().flatMapMany(refs -> PageRefill.admitted(refs, ref -> readable(request.get(), ref)));
	}

	private Mono<Boolean> readable(HttpRequest<?> request, StoredReference ref) {
		Optional<Class<?>> carried = policyCarriers.governedTypeOf(ref.type());
		if (carried.isEmpty()) {
			return Mono.just(!isGovernedAnywhere(ref.type()) || admitsUndecidable(request, ref, NO_CARRIER_REASON));
		}
		URI id;
		try {
			id = new URI(ref.id());
		} catch (URISyntaxException e) {
			return Mono.just(admitsUndecidable(request, ref, UNUSABLE_ID_REASON));
		}
		// an empty gate is a denial, or an entity gone since the lookup: either way it does not exist for the caller
		return entityDecorator.gated(request, id, carried.get()).hasElement();
	}

	// Set.of rejects a null lookup
	private static boolean isGovernedAnywhere(String type) {
		return type != null && GovernedEntityTypes.ALL.contains(type);
	}

	// fails closed like an unrenderable entity: enforce drops it, observe admits it with the usual log
	private boolean admitsUndecidable(HttpRequest<?> request, StoredReference ref, String reason) {
		log.debug(UNDECIDABLE_LOG, ref.id(), ref.type(), reason);
		Subject subject = SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS);
		return entityDecorator.admits(AccessDecision.entityUnrenderable(reason), request.getMethodName(), ref.type(),
				null, subject);
	}
}
