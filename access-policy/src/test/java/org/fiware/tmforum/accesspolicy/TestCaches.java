package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.cache.SyncCache;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cache configuration an enabled test context needs, since {@link DecisionCache} and {@link CompositionCache} each
 * fail the startup without theirs.
 */
final class TestCaches {

	static final int MAXIMUM_SIZE = 1000;
	static final Map<String, Object> ENABLED_CACHES = Map.of(
			"micronaut.caches." + DecisionCache.CACHE_NAME + ".maximum-size", MAXIMUM_SIZE,
			"micronaut.caches." + CompositionCache.CACHE_NAME + ".maximum-size", MAXIMUM_SIZE);

	private TestCaches() {
	}

	/** A {@link CompositionCache} over {@code store}, for a test without an application context. */
	static CompositionCache compositionCache(Map<Object, Object> store) {
		return compositionCache(mapBacked(CompositionCache.CACHE_NAME, store));
	}

	/** A {@link CompositionCache} over {@code cacheManager}, governing the {@link ContainmentFixture} types. */
	static CompositionCache compositionCache(CacheManager<?> cacheManager) {
		return new CompositionCache(cacheManager, ContainmentFixture.policyCarriers(), Clock.systemUTC());
	}

	/** A cache manager holding the single cache {@code name}, whose entries live in {@code store}. */
	@SuppressWarnings("unchecked")
	static CacheManager<Object> mapBacked(String name, Map<Object, Object> store) {
		CacheManager<Object> cacheManager = mock(CacheManager.class);
		SyncCache<Object> syncCache = mock(SyncCache.class);
		AsyncCache<Object> asyncCache = mock(AsyncCache.class);
		when(cacheManager.getCacheNames()).thenReturn(Set.of(name));
		when(cacheManager.getCache(name)).thenReturn(syncCache);
		when(syncCache.async()).thenReturn(asyncCache);
		when(asyncCache.get(any(), any(Class.class))).thenAnswer(invocation -> CompletableFuture.completedFuture(
				Optional.ofNullable(store.get(invocation.getArgument(0)))
						.map(invocation.getArgument(1, Class.class)::cast)));
		when(asyncCache.put(any(), any())).thenAnswer(invocation -> {
			store.put(invocation.getArgument(0), invocation.getArgument(1));
			return CompletableFuture.completedFuture(true);
		});
		when(asyncCache.invalidate(any())).thenAnswer(invocation ->
				CompletableFuture.completedFuture(store.remove(invocation.getArgument(0)) != null));
		when(asyncCache.invalidateAll()).thenAnswer(invocation -> {
			store.clear();
			return CompletableFuture.completedFuture(true);
		});
		return cacheManager;
	}
}
