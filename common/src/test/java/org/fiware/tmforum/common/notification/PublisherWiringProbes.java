package org.fiware.tmforum.common.notification;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.common.repository.NgsiLdEntityRepository;
import org.fiware.tmforum.common.rest.CharacterizationEntity;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * An adapter, a decorator and an {@link EventMapper} for {@link DirectEntityEventPublisherWiringTest}, each counting its {@code get} calls.
 * Gated by {@link #PROBE_PROPERTY}, so they stay out of every other context started in this module.
 */
final class PublisherWiringProbes {

	static final String PROBE_PROPERTY = "publisher-wiring-probe.enabled";
	static final String ENTITY_ID = "urn:ngsi-ld:" + CharacterizationEntity.TYPE + ":probe";

	private PublisherWiringProbes() {
	}

	/** Replaces the NGSI-LD adapter, which would otherwise make the qualified lookup ambiguous. */
	@Singleton
	@StorageAdapter
	@Replaces(NgsiLdEntityRepository.class)
	@Requires(property = PROBE_PROPERTY, value = "true")
	static class ProbeAdapter implements EntityRepository {

		final AtomicInteger gets = new AtomicInteger();

		@Override
		public <T> Mono<T> get(URI id, Class<T> entityClass) {
			gets.incrementAndGet();
			return Mono.just(entityClass.cast(new CharacterizationEntity(id.toString())));
		}

		@Override
		public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
				EntityQuery query, String ids, String types) {
			return Mono.just(new PagedResult<>(List.of(), offset, limit, 0));
		}

		@Override
		public <T> Mono<PagedResult<T>> findEntitiesPolymorphic(Integer offset, Integer limit, String types,
				EntityQuery query, String ids, Function<String, Class<? extends T>> typeToClass) {
			return Mono.just(new PagedResult<>(List.of(), offset, limit, 0));
		}

		@Override
		public <T> Mono<Void> createDomainEntity(T domainEntity) {
			return Mono.empty();
		}

		@Override
		public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
			return Mono.empty();
		}

		@Override
		public Mono<Void> deleteDomainEntity(URI id) {
			return Mono.empty();
		}
	}

	/** Wired the way a real port decorator is: {@code @Primary}, adapter injected by qualifier. */
	@Singleton
	@Primary
	@Requires(property = PROBE_PROPERTY, value = "true")
	static class ProbeDecorator implements EntityRepository {

		final AtomicInteger gets = new AtomicInteger();
		private final EntityRepository delegate;

		ProbeDecorator(@StorageAdapter EntityRepository delegate) {
			this.delegate = delegate;
		}

		@Override
		public <T> Mono<T> get(URI id, Class<T> entityClass) {
			gets.incrementAndGet();
			return delegate.get(id, entityClass);
		}

		@Override
		public <T> Mono<PagedResult<T>> findEntities(Integer offset, Integer limit, Class<T> entityClass,
				EntityQuery query, String ids, String types) {
			return delegate.findEntities(offset, limit, entityClass, query, ids, types);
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

		@Override
		public <T> Mono<Void> updateDomainEntity(String id, T domainEntity) {
			return delegate.updateDomainEntity(id, domainEntity);
		}

		@Override
		public Mono<Void> deleteDomainEntity(URI id) {
			return delegate.deleteDomainEntity(id);
		}
	}

	/** The real {@link TMForumEventHandler} needs a mapper, which {@code common} has no production bean for. */
	@Factory
	@Requires(property = PROBE_PROPERTY, value = "true")
	static class ProbeEventMapperFactory {

		@Singleton
		EventMapper eventMapper() {
			return Mockito.mock(EventMapper.class);
		}
	}
}
