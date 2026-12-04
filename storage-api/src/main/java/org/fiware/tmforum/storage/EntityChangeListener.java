package org.fiware.tmforum.storage;

import reactor.core.publisher.Mono;

import java.net.URI;

/**
 * Told after a create, update or delete of {@code id} committed, e.g. to evict a cache keyed by it. Called by the API's
 * write path, which bypasses the port decorators. The write has already succeeded, so an error is only logged.
 */
public interface EntityChangeListener {

    Mono<Void> entityChanged(URI id);
}
