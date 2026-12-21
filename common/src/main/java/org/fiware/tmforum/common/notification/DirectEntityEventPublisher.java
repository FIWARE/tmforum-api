package org.fiware.tmforum.common.notification;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.fiware.tmforum.storage.StorageErrorReason;
import org.fiware.tmforum.storage.StorageException;
import org.fiware.tmforum.storage.StorageOperation;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;

/**
 * Broker path: writes, then fires the event without waiting for it. DeleteEvents are not fired here, the broker's
 * NGSI-LD subscriptions deliver them through {@link NgsiLdEventHandler}. Reads through the storage adapter, not a
 * decorator: they are infrastructure reads, and the controller has already done the gated read.
 */
@Slf4j
@Singleton
@Requires(notEnv = CommonConstants.POSTGRESQL_ENVIRONMENT)
public class DirectEntityEventPublisher implements EntityEventPublisher {

	private final EntityRepository repository;
	private final TMForumEventHandler eventHandler;
	private final EntityChangeNotifier changeNotifier;

	public DirectEntityEventPublisher(@StorageAdapter EntityRepository repository, TMForumEventHandler eventHandler,
			EntityChangeNotifier changeNotifier) {
		this.repository = repository;
		this.eventHandler = eventHandler;
		this.changeNotifier = changeNotifier;
	}

	@Override
	public <T> Mono<Void> createWithEvent(T entity) {
		return repository.createDomainEntity(entity)
				.then(Mono.defer(() -> changeNotifier.created(entity)))
				.doOnSuccess(v -> fireAndForget(eventHandler.handleCreateEvent(entity), "create"));
	}

	@Override
	public <T> Mono<T> updateWithEvent(String id, T patch, Class<T> entityClass) {
		URI idUri = URI.create(id);
		return repository.get(idUri, entityClass)
				.switchIfEmpty(Mono.error(() -> new StorageException(StorageOperation.UPDATE,
						StorageErrorReason.NOT_FOUND,
						String.format("Was not able to update %s, since it does not exist.", id))))
				.flatMap(oldState -> repository.updateDomainEntity(id, patch)
						.then(changeNotifier.changed(idUri))
						.then(Mono.defer(() -> repository.get(idUri, entityClass)))
						.doOnNext(newState ->
								fireAndForget(eventHandler.handleUpdateEvent(newState, oldState), "update")));
	}

	/**
	 * The broker deletes by id alone, so {@code acceptedTypes} cannot be enforced here; the controller has already
	 * rejected an id of another type.
	 */
	@Override
	public Mono<Void> deleteWithEvent(URI id, List<String> acceptedTypes) {
		return repository.deleteDomainEntity(id).then(changeNotifier.changed(id));
	}

	private static void fireAndForget(Mono<Void> event, String kind) {
		event.subscribe(null, e -> log.warn("Was not able to handle the {} event.", kind, e));
	}
}
