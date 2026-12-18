package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.exceptions.ConfigurationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/** Tests {@link CompositionCache} over Caffeine, and over a broken cache for its failure paths. */
class CompositionCacheTest {

	private static final String ID = ContainmentFixture.offeringId("offering-1");
	private static final String NODE_KEY = CompositionCache.nodeKey(ID);
	private static final ComposedReference REFERENCE = new ComposedReference(ID, Object.class);
	private static final CompositionNode NODE = new CompositionNode(
			List.of(new CarriedPolicy("accessPolicy[0]", PolicyResolverTest.policy("urn:policy:spec"),
					PolicyBinding.ACCESS_POLICY)), List.of(),
			List.of(new CompositionNode.Reference(ContainmentFixture.offeringId("offering-2"), Object.class.getName())));
	private static final CompositionNode OTHER_NODE = new CompositionNode(List.of(), List.of(), List.of());
	private static final String LOAD_FAILURE = "broker down";
	private static final Duration PENDING = Duration.ofMillis(200);
	private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(5);

	private static ApplicationContext context;
	private CompositionCache cache;
	private final AtomicInteger loads = new AtomicInteger();
	private Logger logger;
	private ListAppender<ILoggingEvent> appender;

	/** An entity id equal to an index key's tail never maps to that key. */
	@ParameterizedTest(name = "{0}")
	@MethodSource("indexKeys")
	void noNodeKeyCollidesWithAnIndexKey(String indexKey) {
		String tail = indexKey.substring(indexKey.lastIndexOf('#') + 1);
		assertNotEquals(indexKey, CompositionCache.nodeKey(tail));
		assertNotEquals(indexKey, CompositionCache.nodeKey(indexKey));
	}

	static Stream<String> indexKeys() {
		return Stream.of(CompositionCache.CONTAINER_INDEX_KEY, CompositionCache.CONTAINER_INDEX_STAMP_KEY);
	}

	@BeforeAll
	static void startContext() {
		context = ApplicationContext.run(TestCaches.ENABLED_CACHES);
	}

	@AfterAll
	static void stopContext() {
		context.close();
	}

	@BeforeEach
	void setUp() {
		CacheManager<?> cacheManager = context.getBean(CacheManager.class);
		cacheManager.getCache(CompositionCache.CACHE_NAME).invalidateAll();
		cache = TestCaches.compositionCache(cacheManager);
		logger = (Logger) LoggerFactory.getLogger(CompositionCache.class);
		appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(appender);
	}

	private Mono<CompositionNode> counted(Mono<CompositionNode> load) {
		return Mono.defer(() -> {
			loads.incrementAndGet();
			return load;
		});
	}

	private Optional<CompositionNode> node(CompositionCache cache, Mono<CompositionNode> load) {
		return cache.node(REFERENCE, counted(load)).onErrorResume(e -> Mono.empty()).blockOptional(VERIFY_TIMEOUT);
	}

	private List<String> warnings() {
		return appender.list.stream().filter(event -> event.getLevel() == Level.WARN)
				.map(ILoggingEvent::getFormattedMessage).toList();
	}

	@Test
	void aHitIsServedWithoutLoading() {
		assertEquals(Optional.of(NODE), node(cache, Mono.just(NODE)));

		assertEquals(Optional.of(NODE), node(cache, Mono.just(OTHER_NODE)));
		assertEquals(1, loads.get());
	}

	private static Stream<Arguments> unsuccessfulLoads() {
		return Stream.of(
				Arguments.of("empty", Mono.<CompositionNode>empty(), false),
				Arguments.of("error", Mono.<CompositionNode>error(new IllegalStateException(LOAD_FAILURE)), true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unsuccessfulLoads")
	void anUnsuccessfulLoadIsPassedThroughAndNotStored(String name, Mono<CompositionNode> load, boolean errors) {
		StepVerifier.FirstStep<CompositionNode> first = StepVerifier.create(cache.node(REFERENCE, counted(load)));
		if (errors) {
			first.expectErrorMessage(LOAD_FAILURE).verify(VERIFY_TIMEOUT);
		} else {
			first.expectComplete().verify(VERIFY_TIMEOUT);
		}

		assertEquals(Optional.of(NODE), node(cache, Mono.just(NODE)));
		assertEquals(2, loads.get(), "The next read loads again.");
	}

	private static Stream<Arguments> evictions() {
		return Stream.of(
				Arguments.of("evict", (Function<CompositionCache, Mono<Void>>) cache -> cache.evict(ID)),
				Arguments.of("entityChanged",
						(Function<CompositionCache, Mono<Void>>) cache -> cache.entityChanged(URI.create(ID))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("evictions")
	void anEvictedIdIsLoadedAgain(String name, Function<CompositionCache, Mono<Void>> eviction) {
		node(cache, Mono.just(NODE));

		StepVerifier.create(eviction.apply(cache)).verifyComplete();

		assertEquals(Optional.of(OTHER_NODE), node(cache, Mono.just(OTHER_NODE)));
		assertEquals(2, loads.get());
	}

	private static Stream<Arguments> brokenCaches() {
		CompletableFuture<Object> failed = CompletableFuture.failedFuture(new IllegalStateException("cache down"));
		CompletableFuture<Optional<Object>> miss = CompletableFuture.completedFuture(Optional.empty());
		CompletableFuture<Boolean> stored = CompletableFuture.completedFuture(true);
		return Stream.of(
				Arguments.of("get fails", (Consumer<AsyncCache<Object>>) broken -> {
					doReturn(failed).when(broken).get(any(), eq(CompositionNode.class));
					doReturn(stored).when(broken).put(any(), any());
				}),
				Arguments.of("get throws", (Consumer<AsyncCache<Object>>) broken -> {
					doThrow(new IllegalStateException("cache down")).when(broken).get(any(), eq(CompositionNode.class));
					doReturn(stored).when(broken).put(any(), any());
				}),
				Arguments.of("put fails", (Consumer<AsyncCache<Object>>) broken -> {
					doReturn(miss).when(broken).get(any(), eq(CompositionNode.class));
					doReturn(failed).when(broken).put(any(), any());
				}),
				Arguments.of("put throws", (Consumer<AsyncCache<Object>>) broken -> {
					doReturn(miss).when(broken).get(any(), eq(CompositionNode.class));
					doThrow(new IllegalStateException("cache down")).when(broken).put(any(), any());
				}));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("brokenCaches")
	@SuppressWarnings("unchecked")
	void aFailingCacheIsAMiss(String name, Consumer<AsyncCache<Object>> breakage) {
		CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, new HashMap<>());
		breakage.accept((AsyncCache<Object>) cacheManager.getCache(CompositionCache.CACHE_NAME).async());
		CompositionCache broken = TestCaches.compositionCache(cacheManager);

		assertEquals(Optional.of(NODE), node(broken, Mono.just(NODE)));
		assertEquals(Optional.of(NODE), node(broken, Mono.just(NODE)));
		assertEquals(2, loads.get(), "Every read of a broken cache loads.");
		assertEquals(2, warnings().size(), warnings().toString());
	}

	@Test
	void evictCompletesOnlyOnceTheInvalidationHas() {
		CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, new HashMap<>());
		CompletableFuture<Boolean> invalidation = new CompletableFuture<>();
		when(cacheManager.getCache(CompositionCache.CACHE_NAME).async().invalidate(NODE_KEY)).thenReturn(invalidation);

		StepVerifier.create(TestCaches.compositionCache(cacheManager).evict(ID))
				.expectSubscription()
				.expectNoEvent(PENDING)
				.then(() -> invalidation.complete(true))
				.expectComplete()
				.verify(VERIFY_TIMEOUT);
	}

	private static Stream<Arguments> failingInvalidations() {
		return Stream.of(
				Arguments.of("fails", (Consumer<AsyncCache<Object>>) broken -> doReturn(
						CompletableFuture.failedFuture(new IllegalStateException("cache down")))
						.when(broken).invalidate(NODE_KEY)),
				Arguments.of("throws", (Consumer<AsyncCache<Object>>) broken ->
						doThrow(new IllegalStateException("cache down")).when(broken).invalidate(NODE_KEY)));
	}

	@ParameterizedTest(name = "invalidation {0}")
	@MethodSource("failingInvalidations")
	@SuppressWarnings("unchecked")
	void aFailingEvictionCompletesEmptyWithOneWarning(String name, Consumer<AsyncCache<Object>> breakage) {
		CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, new HashMap<>());
		breakage.accept((AsyncCache<Object>) cacheManager.getCache(CompositionCache.CACHE_NAME).async());

		StepVerifier.create(TestCaches.compositionCache(cacheManager).evict(ID)).verifyComplete();

		List<String> warnings = warnings();
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.getFirst().contains(ID) && warnings.getFirst().contains(CompositionCache.CACHE_NAME),
				warnings.getFirst());
	}

	@Test
	void aMissingCacheFailsConstruction() {
		CacheManager<Object> cacheManager = TestCaches.mapBacked(DecisionCache.CACHE_NAME, new HashMap<>());

		ConfigurationException thrown = assertThrows(ConfigurationException.class,
				() -> TestCaches.compositionCache(cacheManager));
		assertTrue(thrown.getMessage().contains(CompositionCache.CACHE_NAME), thrown.getMessage());
	}

	@Test
	void anEnabledContextWithoutTheCacheFailsToStart() {
		Map<String, Object> configuration = new HashMap<>(Map.of(
				AccessPolicyProperties.ENABLED_PROPERTY, "true",
				AccessPolicyProperties.PREFIX + ".jwt.jwks-uri", "https://keycloak.example.org/certs",
				AccessPolicyProperties.PREFIX + ".jwt.issuer", TestTokens.ISSUER,
				AccessPolicyProperties.PREFIX + ".jwt.audience", TestTokens.AUDIENCE,
				AccessPolicyProperties.PREFIX + ".pdp.url", "http://localhost:1"));
		configuration.put("micronaut.caches." + DecisionCache.CACHE_NAME + ".maximum-size", TestCaches.MAXIMUM_SIZE);
		configuration.put("micronaut.caches." + CursorMemo.CACHE_NAME + ".maximum-size", TestCaches.MAXIMUM_SIZE);

		Throwable thrown = assertThrows(Throwable.class, () -> {
			try (ApplicationContext started = ApplicationContext.run(configuration)) {
				started.getBean(CompositionCache.class);
			}
		});
		boolean named = false;
		for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
			named |= cause instanceof ConfigurationException
					&& cause.getMessage().contains(CompositionCache.CACHE_NAME);
		}
		assertTrue(named, "The startup should fail on the missing cache, but failed with: " + thrown);
	}
}
