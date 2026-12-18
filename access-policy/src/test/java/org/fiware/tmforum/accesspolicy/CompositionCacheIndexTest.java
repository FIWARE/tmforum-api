package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.CompositionCache.CONTAINER_INDEX_KEY;
import static org.fiware.tmforum.accesspolicy.CompositionCache.CONTAINER_INDEX_STAMP_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Tests {@link CompositionCache}'s single-flight loads, its guard against stores that overlap a write, the container
 * index's stamp and local copy, the failure retry interval and the scope of an eviction. Loads are completed by hand.
 */
class CompositionCacheIndexTest {

	private static final String OFFERING_ID = ContainmentFixture.offeringId("offering-1");
	private static final String OTHER_OFFERING_ID = ContainmentFixture.offeringId("offering-2");
	private static final String CATEGORY_ID = ContainmentFixture.categoryId("category-1");
	private static final String CATALOG_ID = ContainmentFixture.catalogId("catalog-1");
	private static final String OFFERING_KEY = CompositionCache.nodeKey(OFFERING_ID);
	private static final String OTHER_OFFERING_KEY = CompositionCache.nodeKey(OTHER_OFFERING_ID);
	private static final String CATEGORY_KEY = CompositionCache.nodeKey(CATEGORY_ID);
	// no carrier governs this type
	private static final String ORDER_ID = ContainmentFixture.id("product-order", "order-1");
	private static final ComposedReference REFERENCE = new ComposedReference(OFFERING_ID, Object.class);
	private static final CompositionNode NODE = new CompositionNode(List.of(), List.of(), List.of());
	private static final CompositionNode OTHER_NODE = new CompositionNode(List.of(), List.of(),
			List.of(new CompositionNode.Reference(OTHER_OFFERING_ID, Object.class.getName())));
	private static final ContainerIndex INDEX = index("stamp-a");
	private static final ContainerIndex OTHER_INDEX = index("stamp-b");
	private static final String LOAD_FAILURE = "broker down";
	private static final String CACHE_DOWN = "cache down";
	private static final int CALLERS = 3;
	private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(5);
	private static final Duration TICK = Duration.ofMillis(1);
	private static final Duration WITHIN_INTERVAL = CompositionCache.INDEX_FAILURE_RETRY_INTERVAL.minus(TICK);
	private static final String RECENTLY_FAILED = CompositionCache.INDEX_RECENTLY_FAILED
			.formatted(CompositionCache.INDEX_FAILURE_RETRY_INTERVAL);
	private static final Duration LOCAL_INDEX_TTL = AccessPolicyProperties.DEFAULT_DECISION_TTL;
	private static final Duration SHORT_LOAD_TIMEOUT = Duration.ofMillis(50);

	private static final CachedRead INDEX_READ = new CachedRead("index", CONTAINER_INDEX_KEY, INDEX, OTHER_INDEX,
			(cache, load) -> cache.index(load.cast(ContainerIndex.class).map(CompositionCacheIndexTest::scanned))
					.cast(Object.class));
	private static final CachedRead NODE_READ = new CachedRead("node", OFFERING_KEY, NODE, OTHER_NODE,
			(cache, load) -> cache.node(REFERENCE, load.cast(CompositionNode.class)).cast(Object.class));

	private final Map<Object, Object> store = new ConcurrentHashMap<>();
	private final CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, store);
	private final AsyncCache<Object> asyncCache = cacheManager.getCache(CompositionCache.CACHE_NAME).async();
	private final TestCaches.MutableClock clock = new TestCaches.MutableClock();
	private final CompositionCache cache = TestCaches.compositionCache(cacheManager, clock);
	private final AtomicInteger loads = new AtomicInteger();

	/** One of the two cached reads, so the single-flight tests run over both. */
	private record CachedRead(String name, String key, Object value, Object other,
			BiFunction<CompositionCache, Mono<Object>, Mono<Object>> read) {

		@Override
		public String toString() {
			return name;
		}
	}

	private static ContainerIndex index(String stamp) {
		return new ContainerIndex(stamp,
				Map.of(OFFERING_ID, List.of(new CompositionNode.Reference(CATEGORY_ID, Object.class.getName()))));
	}

	private static CompositionCache.ScannedIndex scanned(ContainerIndex index) {
		return new CompositionCache.ScannedIndex(index, Map.of());
	}

	private CompletableFuture<Object> start(CachedRead read, Mono<Object> load) {
		return start(cache, read, load);
	}

	private CompletableFuture<Object> start(CompositionCache target, CachedRead read, Mono<Object> load) {
		return read.read().apply(target, Mono.defer(() -> {
			loads.incrementAndGet();
			return load;
		})).toFuture();
	}

	private void evict(String id) {
		cache.evict(id).block(VERIFY_TIMEOUT);
	}

	private void failIndexLoad() {
		assertFailsWith(LOAD_FAILURE, start(INDEX_READ, Mono.error(new IllegalStateException(LOAD_FAILURE))));
	}

	/** Makes the cache's put of {@code key} wait until the returned future completes, and only then store. */
	private CompletableFuture<Boolean> holdPut(String key) {
		CompletableFuture<Boolean> release = new CompletableFuture<>();
		doAnswer(invocation -> release.thenApply(done -> {
			store.put(key, invocation.getArgument(1));
			return done;
		})).when(asyncCache).put(eq(key), any());
		return release;
	}

	private void assertIndexEntryRead(int times) {
		verify(asyncCache, times(times)).get(eq(CONTAINER_INDEX_KEY), any(Class.class));
	}

	private static void assertFailsWith(String message, CompletableFuture<Object> caller) {
		CompletionException thrown = assertThrows(CompletionException.class, caller::join);
		assertEquals(message, thrown.getCause().getMessage());
	}

	static Stream<CachedRead> reads() {
		return Stream.of(INDEX_READ, NODE_READ);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("reads")
	void concurrentMissesShareOneLoad(CachedRead read) {
		Sinks.One<Object> load = Sinks.one();
		List<CompletableFuture<Object>> callers = Stream.generate(() -> start(read, load.asMono())).limit(CALLERS)
				.toList();

		load.tryEmitValue(read.value());

		callers.forEach(caller -> assertEquals(read.value(), caller.join()));
		assertEquals(1, loads.get());
		assertEquals(read.value(), store.get(read.key()));
	}

	static Stream<Arguments> unsuccessfulLoads() {
		return Stream.of(
				Arguments.of("empty", (Consumer<Sinks.One<Object>>) Sinks.One::tryEmitEmpty, false),
				Arguments.of("error", (Consumer<Sinks.One<Object>>) load ->
						load.tryEmitError(new IllegalStateException(LOAD_FAILURE)), true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unsuccessfulLoads")
	void anUnsuccessfulLoadReachesEveryWaitingCallerAndIsNotStored(String name,
			Consumer<Sinks.One<Object>> completion, boolean errors) {
		Sinks.One<Object> load = Sinks.one();
		List<CompletableFuture<Object>> callers = Stream.generate(() -> start(NODE_READ, load.asMono()))
				.limit(CALLERS).toList();

		completion.accept(load);

		for (CompletableFuture<Object> caller : callers) {
			if (errors) {
				assertFailsWith(LOAD_FAILURE, caller);
			} else {
				assertNull(caller.join());
			}
		}
		assertTrue(store.isEmpty(), store.toString());
		assertEquals(NODE, start(NODE_READ, Mono.just(NODE)).join());
		assertEquals(2, loads.get(), "The next read loads again.");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("reads")
	void aCancelledCallerDoesNotCancelTheLoad(CachedRead read) {
		Sinks.One<Object> load = Sinks.one();
		AtomicBoolean cancelled = new AtomicBoolean();
		Disposable first = read.read().apply(cache, load.asMono().doOnCancel(() -> cancelled.set(true))).subscribe();
		CompletableFuture<Object> second = start(read, load.asMono());

		first.dispose();
		load.tryEmitValue(read.value());

		assertFalse(cancelled.get());
		assertEquals(read.value(), second.join());
		assertEquals(read.value(), store.get(read.key()));
	}

	static Stream<Arguments> overlappingWrites() {
		return Stream.concat(Stream.of(
				Arguments.of(INDEX_READ, CATALOG_ID),
				Arguments.of(INDEX_READ, CATEGORY_ID)), nodeOverlappingWrites());
	}

	static Stream<Arguments> nodeOverlappingWrites() {
		return Stream.of(
				Arguments.of(NODE_READ, OFFERING_ID),
				Arguments.of(NODE_READ, CATALOG_ID));
	}

	@ParameterizedTest(name = "{0} load, write to {1}")
	@MethodSource("nodeOverlappingWrites")
	void aNodeLoadOverlappingAWriteIsReturnedButNotStored(CachedRead read, String writtenId) {
		Sinks.One<Object> load = Sinks.one();
		CompletableFuture<Object> caller = start(read, load.asMono());

		evict(writtenId);
		load.tryEmitValue(read.value());

		assertEquals(read.value(), caller.join());
		assertTrue(store.isEmpty(), store.toString());
		assertEquals(read.other(), start(read, Mono.just(read.other())).join());
		assertEquals(2, loads.get(), "The next read loads again.");
	}

	@ParameterizedTest(name = "{0} load, write to {1}")
	@MethodSource("overlappingWrites")
	void aWriteBetweenTheStoreCheckAndThePutLeavesNothingStored(CachedRead read, String writtenId) {
		CompletableFuture<Boolean> put = holdPut(read.key());
		CompletableFuture<Object> caller = start(read, Mono.just(read.value()));

		evict(writtenId);
		put.complete(true);

		assertEquals(read.value(), caller.join());
		assertTrue(store.isEmpty(), store.toString());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("reads")
	void aReadDuringTheStoreJoinsTheLoad(CachedRead read) {
		CompletableFuture<Boolean> put = holdPut(read.key());
		CompletableFuture<Object> first = start(read, Mono.just(read.value()));
		CompletableFuture<Object> second = start(read, Mono.just(read.other()));
		assertFalse(second.isDone(), "The second read waits for the first one's store.");

		put.complete(true);

		assertEquals(read.value(), first.join());
		assertEquals(read.value(), second.join());
		assertEquals(1, loads.get());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("reads")
	void aReadAfterTheStoreReadsTheCache(CachedRead read) {
		start(read, Mono.just(read.value())).join();

		assertEquals(read.value(), start(read, Mono.just(read.other())).join());
		assertEquals(1, loads.get());
	}

	static Stream<String> unrelatedWrites() {
		return Stream.of(OFFERING_ID, ORDER_ID);
	}

	@ParameterizedTest
	@MethodSource("unrelatedWrites")
	void anUnrelatedWriteDuringAnIndexLoadKeepsItsStore(String writtenId) {
		Sinks.One<Object> load = Sinks.one();
		CompletableFuture<Object> caller = start(INDEX_READ, load.asMono());

		evict(writtenId);
		load.tryEmitValue(INDEX);

		assertEquals(INDEX, caller.join());
		assertEquals(INDEX, store.get(CONTAINER_INDEX_KEY));
		assertEquals(INDEX.stamp(), store.get(CONTAINER_INDEX_STAMP_KEY));
	}

	static Stream<Arguments> evictionScopes() {
		Set<Object> everything = Set.of(OFFERING_KEY, OTHER_OFFERING_KEY, CONTAINER_INDEX_KEY, CONTAINER_INDEX_STAMP_KEY);
		Map<String, BiFunction<CompositionCache, String, Mono<Void>>> ways = Map.of(
				"evict", CompositionCache::evict,
				"entityChanged", (cache, id) -> cache.entityChanged(URI.create(id)));
		Map<String, Set<Object>> remaining = Map.of(
				CATALOG_ID, Set.of(OFFERING_KEY, OTHER_OFFERING_KEY),
				CATEGORY_ID, Set.of(OFFERING_KEY, OTHER_OFFERING_KEY),
				OFFERING_ID, Set.of(OTHER_OFFERING_KEY, CONTAINER_INDEX_KEY, CONTAINER_INDEX_STAMP_KEY),
				ORDER_ID, everything);
		return ways.entrySet().stream().flatMap(way -> remaining.entrySet().stream()
				.map(scope -> Arguments.of(way.getKey(), scope.getKey(), way.getValue(), scope.getValue())));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("evictionScopes")
	void anEvictionDropsWhatTheWriteCanMakeStale(String way, String writtenId,
			BiFunction<CompositionCache, String, Mono<Void>> eviction, Set<Object> remaining) {
		store.putAll(Map.of(OFFERING_KEY, NODE, OTHER_OFFERING_KEY, OTHER_NODE, CONTAINER_INDEX_KEY, INDEX,
				CONTAINER_INDEX_STAMP_KEY, INDEX.stamp()));

		eviction.apply(cache, writtenId).block(VERIFY_TIMEOUT);

		assertEquals(remaining, store.keySet());
	}

	@Test
	void aMatchingStampServesTheLocalCopyWithoutReadingTheIndexEntry() {
		start(INDEX_READ, Mono.just(INDEX)).join();
		clearInvocations(asyncCache);

		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertIndexEntryRead(0);
		assertEquals(1, loads.get());
	}

	static Stream<Arguments> changesInAnotherProcess() {
		return Stream.of(
				Arguments.of("invalidated", (Consumer<Map<Object, Object>>) Map::clear, 2),
				Arguments.of("rebuilt", (Consumer<Map<Object, Object>>) store -> store.putAll(Map.of(
						CONTAINER_INDEX_KEY, OTHER_INDEX, CONTAINER_INDEX_STAMP_KEY, OTHER_INDEX.stamp())), 1));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("changesInAnotherProcess")
	void aMissingOrDifferentStampReplacesTheLocalCopy(String name, Consumer<Map<Object, Object>> change,
			int expectedLoads) {
		start(INDEX_READ, Mono.just(INDEX)).join();
		change.accept(store);
		clearInvocations(asyncCache);

		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertIndexEntryRead(1);
		assertEquals(expectedLoads, loads.get());

		clearInvocations(asyncCache);
		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
		assertIndexEntryRead(0);
	}

	@Test
	void aContainerEvictClearsTheLocalCopy() {
		start(INDEX_READ, Mono.just(INDEX)).join();
		evict(CATALOG_ID);
		// a stamp naming the old index would otherwise serve the old local copy
		store.put(CONTAINER_INDEX_STAMP_KEY, INDEX.stamp());

		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(2, loads.get());
	}

	static Stream<Arguments> brokenCaches() {
		IllegalStateException down = new IllegalStateException(CACHE_DOWN);
		Consumer<AsyncCache<Object>> getFails = broken -> doReturn(CompletableFuture.failedFuture(down))
				.when(broken).get(any(), any(Class.class));
		Consumer<AsyncCache<Object>> getThrows = broken -> doThrow(down).when(broken).get(any(), any(Class.class));
		Consumer<AsyncCache<Object>> putFails = broken -> doReturn(CompletableFuture.failedFuture(down))
				.when(broken).put(any(), any());
		return Stream.of(
				Arguments.of("get fails", getFails),
				Arguments.of("get throws", getThrows),
				Arguments.of("put fails", putFails),
				Arguments.of("get and put fail", getFails.andThen(putFails)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("brokenCaches")
	void aBrokenCacheLoadsTheIndexOncePerTtlAndServesTheLocalCopy(String name,
			Consumer<AsyncCache<Object>> breakage) {
		breakage.accept(asyncCache);

		for (int call = 0; call < CALLERS; call++) {
			assertEquals(INDEX, start(INDEX_READ, Mono.just(call == 0 ? INDEX : OTHER_INDEX)).join());
		}
		assertEquals(1, loads.get(), "A failed stamp read keeps the local copy instead of scanning again.");

		clock.advance(LOCAL_INDEX_TTL.minus(TICK));
		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(1, loads.get());

		clock.advance(TICK);
		for (int call = 0; call < CALLERS; call++) {
			assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(call == 0 ? OTHER_INDEX : INDEX)).join());
		}
		assertEquals(2, loads.get(), "A copy as old as the TTL is rebuilt once, and the new one is served.");
	}

	@Test
	void aCopyWhoseStampWasNotWrittenGivesWayToAnotherProcesssStamp() {
		doReturn(CompletableFuture.failedFuture(new IllegalStateException(CACHE_DOWN)))
				.when(asyncCache).put(any(), any());
		start(INDEX_READ, Mono.just(INDEX)).join();
		store.put(CONTAINER_INDEX_STAMP_KEY, OTHER_INDEX.stamp());

		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(2, loads.get(), "A stamp naming another index is a rebuild, whether this one's stamp was written.");
	}

	@Test
	void anIndexThatWasNotStoredGetsNoStampAndIsServedUntilTheTtl() {
		doReturn(CompletableFuture.failedFuture(new IllegalStateException(CACHE_DOWN)))
				.when(asyncCache).put(eq(CONTAINER_INDEX_KEY), any());

		assertEquals(INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
		verify(asyncCache, never()).put(eq(CONTAINER_INDEX_STAMP_KEY), any());
		assertTrue(store.isEmpty(), store.toString());

		clock.advance(LOCAL_INDEX_TTL.minus(TICK));
		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(1, loads.get(), "The missing stamp is this process's unwritten one, not an invalidation.");

		clock.advance(TICK);
		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(2, loads.get());
	}

	@Test
	void aFailedStampReadKeepsTheLocalCopyUntilAContainerWriteOrTheTtl() {
		start(INDEX_READ, Mono.just(INDEX)).join();
		doReturn(CompletableFuture.failedFuture(new IllegalStateException(CACHE_DOWN)))
				.when(asyncCache).get(any(), any(Class.class));

		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(1, loads.get());

		evict(CATALOG_ID);
		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertEquals(2, loads.get(), "This process's container write clears the copy, whatever the cache.");

		clock.advance(LOCAL_INDEX_TTL);
		assertEquals(INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
		assertEquals(3, loads.get(), "Another process's container write cannot arrive, so the copy ages out.");
	}

	@Test
	void aSkippedStoreWritesNoIndexStampOrLocalCopy() {
		CompletableFuture<Boolean> put = holdPut(CONTAINER_INDEX_KEY);
		CompletableFuture<Object> caller = start(INDEX_READ, Mono.just(INDEX));
		evict(CATALOG_ID);
		put.complete(true);
		caller.join();

		assertTrue(store.isEmpty(), store.toString());
		store.put(CONTAINER_INDEX_STAMP_KEY, INDEX.stamp());
		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
	}

	static Stream<Arguments> seedingWrites() {
		return Stream.of(Arguments.of("no write", null, true), Arguments.of("a catalog write", CATALOG_ID, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("seedingWrites")
	void anIndexLoadSeedsItsContainersNodesUnlessAContainerWriteOverlaps(String name, String writtenId,
			boolean stored) {
		// a write during the store: one during the scan cancels it (see aContainerWriteCancelsTheScan...)
		CompletableFuture<Boolean> seed = holdPut(CATEGORY_KEY);
		CompletableFuture<ContainerIndex> caller = cache.index(
				Mono.just(new CompositionCache.ScannedIndex(INDEX, Map.of(CATEGORY_ID, NODE)))).toFuture();
		if (writtenId != null) {
			evict(writtenId);
		}
		seed.complete(true);

		assertEquals(INDEX, caller.join());
		assertEquals(stored
				? Map.of(CATEGORY_KEY, NODE, CONTAINER_INDEX_KEY, INDEX, CONTAINER_INDEX_STAMP_KEY, INDEX.stamp())
				: Map.of(), store);
	}

	static Stream<Arguments> strayStamps() {
		return Stream.of(Arguments.of("another index's stamp", OTHER_INDEX.stamp()), Arguments.of("no stamp", null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("strayStamps")
	void aStrayStampIsRepairedByTheFirstRead(String name, String stamp) {
		store.put(CONTAINER_INDEX_KEY, INDEX);
		Optional.ofNullable(stamp).ifPresent(value -> store.put(CONTAINER_INDEX_STAMP_KEY, value));

		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertIndexEntryRead(1);
		assertEquals(INDEX.stamp(), store.get(CONTAINER_INDEX_STAMP_KEY));

		clearInvocations(asyncCache);
		assertEquals(INDEX, start(INDEX_READ, Mono.just(OTHER_INDEX)).join());
		assertIndexEntryRead(0);
		assertEquals(0, loads.get());
	}

	@Test
	void aRepairOverlappingAWriteWritesNoStamp() {
		store.putAll(Map.of(CONTAINER_INDEX_KEY, INDEX, CONTAINER_INDEX_STAMP_KEY, OTHER_INDEX.stamp()));
		CompletableFuture<Optional<Object>> indexRead = new CompletableFuture<>();
		doReturn(indexRead).when(asyncCache).get(eq(CONTAINER_INDEX_KEY), any(Class.class));
		CompletableFuture<Object> caller = start(INDEX_READ, Mono.just(OTHER_INDEX));

		evict(CATALOG_ID);
		indexRead.complete(Optional.of(INDEX));

		assertEquals(INDEX, caller.join());
		assertFalse(store.containsKey(CONTAINER_INDEX_STAMP_KEY), store.toString());
	}

	@Test
	void aFailedIndexLoadIsRetriedOnlyAfterTheInterval() {
		failIndexLoad();

		clock.advance(WITHIN_INTERVAL);
		assertFailsWith(RECENTLY_FAILED, start(INDEX_READ, Mono.just(INDEX)));
		assertEquals(1, loads.get(), "No load starts within the interval.");
		assertTrue(store.isEmpty(), store.toString());

		clock.advance(TICK);
		assertEquals(INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
		assertEquals(2, loads.get());
	}

	static Stream<Arguments> writesAfterAFailure() {
		return Stream.of(
				Arguments.of(CATALOG_ID, true),
				Arguments.of(CATEGORY_ID, true),
				Arguments.of(OFFERING_ID, false),
				Arguments.of(ORDER_ID, false));
	}

	@ParameterizedTest(name = "write to {0}")
	@MethodSource("writesAfterAFailure")
	void onlyAContainerWriteClearsTheRememberedFailure(String writtenId, boolean loadsAgain) {
		failIndexLoad();

		evict(writtenId);

		CompletableFuture<Object> next = start(INDEX_READ, Mono.just(INDEX));
		if (loadsAgain) {
			assertEquals(INDEX, next.join());
			assertEquals(2, loads.get());
		} else {
			assertFailsWith(RECENTLY_FAILED, next);
			assertEquals(1, loads.get());
		}
	}

	/** The read, whether it is retried only after the failure interval, and the level and text of its timeout log. */
	static Stream<Arguments> hungLoads() {
		return Stream.of(Arguments.of(INDEX_READ, true, Level.ERROR, "access-policy.index-load-timeout"),
				Arguments.of(NODE_READ, false, Level.WARN, "took longer than"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("hungLoads")
	void aHungLoadTimesOutAndFreesItsKey(CachedRead read, boolean retriedAfterTheInterval, Level logLevel,
			String logText) {
		CompositionCache timed = TestCaches.compositionCache(cacheManager, clock, SHORT_LOAD_TIMEOUT);
		Sinks.One<Object> never = Sinks.one();
		Logger logger = (Logger) LoggerFactory.getLogger(CompositionCache.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		List<CompletableFuture<Object>> callers;
		try {
			callers = Stream.generate(() -> start(timed, read, never.asMono())).limit(CALLERS).toList();
			callers.forEach(caller -> assertInstanceOf(TimeoutException.class,
					assertThrows(CompletionException.class, caller::join).getCause()));
		} finally {
			logger.detachAppender(appender);
		}
		// one log per timed-out load, naming what to change
		assertEquals(List.of(logLevel), appender.list.stream().map(ILoggingEvent::getLevel).toList());
		assertTrue(appender.list.getFirst().getFormattedMessage().contains(logText),
				appender.list.getFirst().getFormattedMessage());
		assertEquals(1, loads.get());
		assertTrue(store.isEmpty(), store.toString());

		if (retriedAfterTheInterval) {
			assertFailsWith(RECENTLY_FAILED, start(timed, read, Mono.just(read.value())));
			assertEquals(1, loads.get(), "A timed-out index load is retried like a failed one.");
			clock.advance(CompositionCache.INDEX_FAILURE_RETRY_INTERVAL);
		}
		assertEquals(read.value(), start(timed, read, Mono.just(read.value())).join());
		assertEquals(2, loads.get());
		assertEquals(read.value(), store.get(read.key()));
	}

	/** The index load, the timeout it runs under, and the cause the failure counter is tagged with, if any. */
	static Stream<Arguments> indexFailures() {
		Function<CompositionCache, Mono<Object>> failing = target -> Mono.error(new IllegalStateException(LOAD_FAILURE));
		Function<CompositionCache, Mono<Object>> hung = target -> Sinks.one().asMono();
		// a write overlapping the scan makes it fail once; the retry succeeds and denies nothing
		AtomicBoolean written = new AtomicBoolean();
		Function<CompositionCache, Mono<Object>> superseded = target -> Mono.defer(() -> {
			if (written.getAndSet(true)) {
				return Mono.just(OTHER_INDEX);
			}
			return target.evict(CATEGORY_ID).then(Mono.error(new IllegalStateException(LOAD_FAILURE)));
		});
		return Stream.of(
				Arguments.of("failed", failing, CompositionCache.LOAD_TIMEOUT, CompositionCache.CAUSE_FAILED),
				Arguments.of("timed out", hung, SHORT_LOAD_TIMEOUT, CompositionCache.CAUSE_TIMEOUT),
				Arguments.of("superseded", superseded, CompositionCache.LOAD_TIMEOUT, null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("indexFailures")
	void aFailedIndexLoadIsCounted(String name, Function<CompositionCache, Mono<Object>> load, Duration timeout,
			String cause) {
		MeterRegistry registry = new SimpleMeterRegistry();
		CompositionCache counted = TestCaches.compositionCache(cacheManager, clock, timeout, registry);

		try {
			start(counted, INDEX_READ, load.apply(counted)).join();
		} catch (CompletionException expected) {
			// the counter, not the caller's error, is under test
		}

		Collection<Counter> counters = registry.find(CompositionCache.INDEX_FAILURES_METRIC).counters();
		if (cause == null) {
			assertEquals(List.of(), List.copyOf(counters), "A superseded load is retried, so it denies nothing.");
		} else {
			assertEquals(1.0, registry.get(CompositionCache.INDEX_FAILURES_METRIC)
					.tag(CompositionCache.CAUSE_TAG, cause).counter().count());
			assertEquals(1, counters.size(), counters.toString());
		}
	}

	@Test
	void anIndexAnotherProcessStoredIsServedWithinTheInterval() {
		failIndexLoad();
		store.putAll(Map.of(CONTAINER_INDEX_KEY, OTHER_INDEX, CONTAINER_INDEX_STAMP_KEY, OTHER_INDEX.stamp()));

		assertEquals(OTHER_INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
		assertEquals(1, loads.get());
	}

	@ParameterizedTest
	@MethodSource("containerIds")
	void aContainerWriteCancelsTheScanAndItsCallersJoinTheNextOne(String writtenId) {
		Sinks.One<Object> first = Sinks.one();
		AtomicBoolean cancelled = new AtomicBoolean();
		Mono<Object> load = Mono.defer(() -> loads.get() == 1
				? first.asMono().doOnCancel(() -> cancelled.set(true))
				: Mono.just(OTHER_INDEX));
		List<CompletableFuture<Object>> callers = Stream.generate(() -> start(INDEX_READ, load)).limit(CALLERS)
				.toList();

		evict(writtenId);

		assertTrue(cancelled.get(), "A scan the write made useless does not run beside the next one.");
		callers.forEach(caller -> assertEquals(OTHER_INDEX, caller.join()));
		assertEquals(2, loads.get());
		assertEquals(OTHER_INDEX, store.get(CONTAINER_INDEX_KEY));
	}

	static Stream<String> containerIds() {
		return Stream.of(CATALOG_ID, CATEGORY_ID);
	}

	@Test
	void aCallerRetriesASupersededScanOnlyOnce() {
		Sinks.One<Object> never = Sinks.one();
		CompletableFuture<Object> caller = start(INDEX_READ, never.asMono());

		evict(CATALOG_ID);
		assertEquals(2, loads.get());
		evict(CATEGORY_ID);

		assertFailsWith(CompositionCache.INDEX_LOAD_SUPERSEDED, caller);
		assertEquals(2, loads.get());
	}

	@Test
	void aScanAContainerWriteMadeFailIsRetried() {
		// the write lands while the scan pages, which then fails on the changed count
		Mono<Object> load = Mono.defer(() -> {
			if (loads.get() > 1) {
				return Mono.just(OTHER_INDEX);
			}
			evict(CATEGORY_ID);
			return Mono.error(new IllegalStateException(LOAD_FAILURE));
		});

		assertEquals(OTHER_INDEX, start(INDEX_READ, load).join());
		assertEquals(2, loads.get());
	}

	static Stream<Arguments> failureStreaks() {
		return Stream.of(
				Arguments.of(1, CompositionCache.INDEX_FAILURE_RETRY_INTERVAL),
				Arguments.of(2, CompositionCache.INDEX_FAILURE_RETRY_INTERVAL.multipliedBy(2)),
				Arguments.of(3, CompositionCache.INDEX_FAILURE_RETRY_INTERVAL.multipliedBy(4)),
				Arguments.of(5, CompositionCache.INDEX_FAILURE_MAX_RETRY_INTERVAL),
				Arguments.of(6, CompositionCache.INDEX_FAILURE_MAX_RETRY_INTERVAL));
	}

	@ParameterizedTest(name = "{0} failures in a row wait {1}")
	@MethodSource("failureStreaks")
	void eachFurtherFailureDoublesTheWaitUpToTheMaximum(int failures, Duration wait) {
		failIndexLoad();
		for (int failure = 2; failure <= failures; failure++) {
			clock.advance(CompositionCache.INDEX_FAILURE_MAX_RETRY_INTERVAL);
			failIndexLoad();
		}

		clock.advance(wait.minus(TICK));
		assertFailsWith(CompositionCache.INDEX_RECENTLY_FAILED.formatted(wait), start(INDEX_READ, Mono.just(INDEX)));
		clock.advance(TICK);
		assertEquals(INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
	}

	@Test
	void aSuccessfulLoadEndsTheFailureStreak() {
		failIndexLoad();
		clock.advance(CompositionCache.INDEX_FAILURE_RETRY_INTERVAL);
		start(INDEX_READ, Mono.just(INDEX)).join();
		store.clear();

		failIndexLoad();

		clock.advance(WITHIN_INTERVAL);
		assertFailsWith(RECENTLY_FAILED, start(INDEX_READ, Mono.just(INDEX)));
		clock.advance(TICK);
		assertEquals(INDEX, start(INDEX_READ, Mono.just(INDEX)).join());
	}
}
