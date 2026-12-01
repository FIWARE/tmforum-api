package org.fiware.tmforum.productcatalog.storage;

import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import org.fiware.tmforum.accesspolicy.Subject;
import org.fiware.tmforum.accesspolicy.SubjectResolutionFilter;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Issues every port call inside a request carrying a {@link Subject}, because the policy decorator checks only reads
 * made in a request. The decorator reads the request while assembling, so the calling thread suffices.
 */
class InRequestEntityRepository implements EntityRepository {

	static final String REQUEST_PATH = "/contract-test";

	private final EntityRepository delegate;
	private final HttpRequest<Object> request;

	InRequestEntityRepository(EntityRepository delegate, Subject subject) {
		this.delegate = delegate;
		this.request = HttpRequest.GET(REQUEST_PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, subject);
	}

	@Override
	public <T> Mono<T> get(URI id, Class<T> entityClass) {
		return inRequest(() -> delegate.get(id, entityClass));
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
			EntityQuery query, String ids, String types) {
		return inRequest(() -> delegate.findEntities(offset, limit, entityClass, query, ids, types));
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, String entityType,
			Class<T> entityClass, EntityQuery query) {
		return inRequest(() -> delegate.findEntities(offset, limit, entityType, entityClass, query));
	}

	@Override
	public <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
			EntityQuery query, String ids, Function<String, Class<? extends T>> typeToClass) {
		return inRequest(() -> delegate.findEntitiesPolymorphic(offset, limit, types, query, ids, typeToClass));
	}

	@Override
	public <T> Mono<Void> createDomainEntity(T domainEntity) {
		return inRequest(() -> delegate.createDomainEntity(domainEntity));
	}

	@Override
	public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
		return inRequest(() -> delegate.updateDomainEntity(id, domainEntity));
	}

	@Override
	public Mono<Void> deleteDomainEntity(URI id) {
		return inRequest(() -> delegate.deleteDomainEntity(id));
	}

	private <R> R inRequest(Supplier<R> call) {
		return ServerRequestContext.with(request, call);
	}
}
