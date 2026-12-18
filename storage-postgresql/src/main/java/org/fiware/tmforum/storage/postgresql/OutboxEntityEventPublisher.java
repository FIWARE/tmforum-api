package org.fiware.tmforum.storage.postgresql;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.fiware.tmforum.common.notification.EntityChangeNotifier;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.notification.EventTypes;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;

/**
 * PostgreSQL path: every write and its outbox row commit together; {@link OutboxDispatcher} delivers the event.
 * Types outside {@link EventTypes} get no row, since no dispatcher would ever claim it.
 */
@Singleton
@Requires(env = PostgresStorage.ENVIRONMENT)
public class OutboxEntityEventPublisher implements EntityEventPublisher {

    private final PostgresEntityRepository repository;
    private final EventTypes eventTypes;
    private final EntityChangeNotifier changeNotifier;

    public OutboxEntityEventPublisher(PostgresEntityRepository repository, EventTypes eventTypes,
                                      EntityChangeNotifier changeNotifier) {
        this.repository = repository;
        this.eventTypes = eventTypes;
        this.changeNotifier = changeNotifier;
    }

    @Override
    public <T> Mono<Void> createWithEvent(T entity) {
        return repository.createWithEvent(entity, eventTypes::contains)
                .then(Mono.defer(() -> changeNotifier.created(entity)));
    }

    @Override
    public <T> Mono<T> updateWithEvent(String id, T patch, Class<T> entityClass) {
        return repository.updateWithEvent(id, patch, entityClass, eventTypes::contains)
                .flatMap(updated -> changeNotifier.changed(URI.create(id)).thenReturn(updated));
    }

    @Override
    public Mono<Void> deleteWithEvent(URI id, List<String> acceptedTypes) {
        return repository.deleteWithEvent(id, acceptedTypes, eventTypes::contains).then(changeNotifier.changed(id));
    }
}
