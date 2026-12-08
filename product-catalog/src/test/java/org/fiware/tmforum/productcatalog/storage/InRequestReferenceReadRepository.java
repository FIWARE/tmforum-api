package org.fiware.tmforum.productcatalog.storage;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.tmforum.accesspolicy.Subject;
import org.fiware.tmforum.accesspolicy.SubjectResolutionFilter;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

/**
 * Issues every reference port call inside a request carrying a {@link Subject}, because the policy decorator gates
 * only lookups made in a request. The decorator captures the request while assembling, so the calling thread suffices.
 */
class InRequestReferenceReadRepository implements ReferenceReadRepository {

	private final ReferenceReadRepository delegate;
	private final HttpRequest<Object> request;

	InRequestReferenceReadRepository(ReferenceReadRepository delegate, Subject subject) {
		this.delegate = delegate;
		this.request = HttpRequest.GET(InRequestEntityRepository.REQUEST_PATH)
				.setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, subject);
	}

	@Override
	public Mono<StoredReference> referenceExists(String id, List<String> acceptedTypes) {
		return inRequest(() -> delegate.referenceExists(id, acceptedTypes));
	}

	@Override
	public Mono<StoredReference> findReference(String id) {
		return inRequest(() -> delegate.findReference(id));
	}

	@Override
	public Flux<StoredReference> findReferences(Collection<String> ids) {
		return inRequest(() -> delegate.findReferences(ids));
	}

	private <R> R inRequest(Supplier<R> call) {
		return ServerRequestContext.with(request, call);
	}
}
