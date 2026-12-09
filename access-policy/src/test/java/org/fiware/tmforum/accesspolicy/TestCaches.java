package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.cache.CacheManager;
import io.micronaut.cache.SyncCache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cache configuration an enabled test context needs, since {@link DecisionCache}, {@link CompositionCache} and
 * {@link CursorMemo} each fail the startup without theirs.
 */
final class TestCaches {

	static final int MAXIMUM_SIZE = 1000;
	static final Map<String, Object> ENABLED_CACHES = Map.of(
			"micronaut.caches." + DecisionCache.CACHE_NAME + ".maximum-size", MAXIMUM_SIZE,
			"micronaut.caches." + CompositionCache.CACHE_NAME + ".maximum-size", MAXIMUM_SIZE,
			"micronaut.caches." + CursorMemo.CACHE_NAME + ".maximum-size", MAXIMUM_SIZE);

	private TestCaches() {
	}

	/** A {@link CompositionCache} over {@code store}, for a test without an application context. */
	static CompositionCache compositionCache(Map<Object, Object> store) {
		return compositionCache(mapBacked(CompositionCache.CACHE_NAME, store));
	}

	/** A {@link CompositionCache} over {@code cacheManager}, governing the {@link ContainmentFixture} types. */
	static CompositionCache compositionCache(CacheManager<?> cacheManager) {
		return compositionCache(cacheManager, Clock.systemUTC());
	}

	static CompositionCache compositionCache(CacheManager<?> cacheManager, Clock clock) {
		return compositionCache(cacheManager, clock, CompositionCache.LOAD_TIMEOUT);
	}

	static CompositionCache compositionCache(CacheManager<?> cacheManager, Clock clock, Duration loadTimeout) {
		return compositionCache(cacheManager, clock, loadTimeout, null);
	}

	static CompositionCache compositionCache(CacheManager<?> cacheManager, Clock clock, Duration loadTimeout,
			MeterRegistry meterRegistry) {
		return new CompositionCache(cacheManager, ContainmentFixture.policyCarriers(), clock,
				AccessPolicyProperties.DEFAULT_DECISION_TTL, loadTimeout, loadTimeout, meterRegistry);
	}

	/** A {@link CursorMemo} over a fresh store, for a test without an application context. */
	static CursorMemo cursorMemo(AccessPolicyProperties properties) {
		return cursorMemo(properties, new HashMap<>(), Clock.systemUTC());
	}

	static CursorMemo cursorMemo(AccessPolicyProperties properties, Map<Object, Object> store, Clock clock) {
		return new CursorMemo(properties, mapBacked(CursorMemo.CACHE_NAME, store), clock);
	}

	/** A clock a test moves by hand. */
	static final class MutableClock extends Clock {

		private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);

		void advance(Duration duration) {
			now.updateAndGet(instant -> instant.plus(duration));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now.get();
		}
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
