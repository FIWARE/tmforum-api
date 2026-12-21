package org.fiware.tmforum.common.notification;

import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.storage.EntityChangeListener;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;

/**
 * Tells every {@link EntityChangeListener} about a committed create, update or delete. Shared by both
 * {@link EntityEventPublisher}s, since API writes reach the adapter there and pass no port decorator.
 */
@Slf4j
@Singleton
public class EntityChangeNotifier {

	private final List<EntityChangeListener> listeners;

	public EntityChangeNotifier(List<EntityChangeListener> listeners) {
		this.listeners = List.copyOf(listeners);
	}

	/** Completes once every listener has; never errors, so a committed write is never reported failed. */
	public Mono<Void> changed(URI id) {
		return Flux.fromIterable(listeners)
				.concatMap(listener -> Mono.defer(() -> listener.entityChanged(id))
						.onErrorResume(error -> {
							log.warn("Listener {} failed on the change of {}: {}",
									listener.getClass().getSimpleName(), id, error.toString());
							return Mono.empty();
						}))
				.then();
	}

	/** {@link #changed} for a just-created entity; notifies nothing without an {@link EntityWithId} id. */
	public Mono<Void> created(Object entity) {
		if (entity instanceof EntityWithId withId && withId.getId() != null) {
			return changed(withId.getId());
		}
		return Mono.empty();
	}
}
