package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.EntityChangeListener;
import reactor.core.publisher.Mono;

import java.net.URI;

/**
 * The {@value #CACHE_NAME} cache of {@link PolicyResolver}'s walk, one {@link CompositionNode} per composed entity id,
 * bounded by {@code decision-ttl}. Eager, so a deployment without the cache fails at startup. Every cache failure is
 * logged and treated as a miss, never as an error. As an {@link EntityChangeListener} it evicts on every API write
 * this process commits; a write in another process is only seen through a shared Redis, else after the TTL.
 */
@Slf4j
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CompositionCache implements EntityChangeListener {

	public static final String CACHE_NAME = "policy-compositions";
	private static final String NO_CACHE_CONFIGURED = "No cache configured for name: ";

	private final AsyncCache<?> cache;

	/** Takes the guard first, so an invalid configuration fails on its message before this one. */
	@Inject
	public CompositionCache(AccessPolicyConfigurationGuard guard, CacheManager<?> cacheManager) {
		this(cacheManager);
	}

	CompositionCache(CacheManager<?> cacheManager) {
		// Caffeine's dynamic cache manager would otherwise create an unconfigured cache silently
		if (!cacheManager.getCacheNames().contains(CACHE_NAME)) {
			throw new ConfigurationException(NO_CACHE_CONFIGURED + CACHE_NAME);
		}
		this.cache = cacheManager.getCache(CACHE_NAME).async();
	}

	/**
	 * The cached node of {@code reference}, else {@code load}'s, which is stored. An empty or failing {@code load} is
	 * passed through and never stored, so a miss or an outage is not pinned for the TTL.
	 */
	public Mono<CompositionNode> node(ComposedReference reference, Mono<CompositionNode> load) {
		String id = reference.id();
		return cached(id).switchIfEmpty(Mono.defer(() -> load.flatMap(node -> store(id, node).thenReturn(node))));
	}

	/** Drops {@code id}'s node; completes once the cache has, and empty instead of erroring when it cannot. */
	public Mono<Void> evict(String id) {
		return Mono.defer(() -> Mono.fromFuture(cache.invalidate(id)))
				.onErrorResume(error -> {
					log.warn("Evicting {} from the {} cache failed, it ages out with the TTL: {}", id, CACHE_NAME,
							error.toString());
					return Mono.empty();
				})
				.then();
	}

	@Override
	public Mono<Void> entityChanged(URI id) {
		return evict(id.toString());
	}

	private Mono<CompositionNode> cached(String id) {
		return Mono.defer(() -> Mono.fromFuture(cache.get(id, CompositionNode.class)))
				.flatMap(Mono::justOrEmpty)
				.onErrorResume(error -> {
					log.warn("Reading {} from the {} cache failed, reading the entity: {}", id, CACHE_NAME,
							error.toString());
					return Mono.empty();
				});
	}

	private Mono<Void> store(String id, CompositionNode node) {
		return Mono.defer(() -> Mono.fromFuture(cache.put(id, node)))
				.onErrorResume(error -> {
					log.warn("Writing {} to the {} cache failed: {}", id, CACHE_NAME, error.toString());
					return Mono.empty();
				})
				.then();
	}
}
