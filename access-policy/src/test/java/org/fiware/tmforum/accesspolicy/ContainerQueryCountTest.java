package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Catalog;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Category;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Offering;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.CompositionCache.CONTAINER_INDEX_KEY;
import static org.fiware.tmforum.accesspolicy.CompositionCache.CONTAINER_INDEX_STAMP_KEY;
import static org.fiware.tmforum.accesspolicy.ContainmentFixture.catalogId;
import static org.fiware.tmforum.accesspolicy.ContainmentFixture.categoryId;
import static org.fiware.tmforum.accesspolicy.ContainmentFixture.offeringId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * Counts the storage calls and cache reads catalog and category policies add to an enforced list page, through
 * {@link PolicyEnforcingEntityRepository} over the real resolver and caches. Storage answers asynchronously, so up to
 * {@link PageRefill#DECISION_CONCURRENCY} decisions miss the cache at the same time.
 */
class ContainerQueryCountTest {

	private static final int OFFERINGS = 100;
	private static final int CATEGORIES = 3;
	// every category and the catalog, read once by the index build, which caches their nodes for the walk
	private static final int CONTAINER_GETS = CATEGORIES + 1;
	// every listed offering, read once for its stored composition (a list may drop its categories), then cached
	private static final int ROOT_GETS = OFFERINGS;
	// both container types are below max-window, so one page each
	private static final int SCANS_PER_TYPE = 1;
	private static final int COLD_RUNS = 10;
	private static final Duration STORAGE_DELAY = Duration.ofMillis(2);
	private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(30);
	private static final String CATALOG = catalogId("catalog");
	private static final String CATALOG_UID = "urn:policy:catalog";
	private static final Subject CONSUMER = Subject.of("did:web:consumer", Map.of(), Instant.EPOCH,
			TestTokens.UNVALIDATED_TOKEN);
	private static final String PATH = "/productOffering";

	private final Map<String, Object> store = new LinkedHashMap<>();
	private final Map<Object, Object> cached = new ConcurrentHashMap<>();
	private EntityRepository delegate;
	private AsyncCache<Object> asyncCache;
	private PolicyEnforcingEntityRepository repository;

	/** Renders any fixture entity as its id. */
	static class IdView implements PolicyResourceView<Object> {

		@Override
		public Class<Object> viewedType() {
			return Object.class;
		}

		@Override
		public Object view(Object entity) {
			return Map.of("id", ContainmentFixture.idOf(entity));
		}
	}

	@BeforeEach
	void setUp() {
		List<String> categories = IntStream.range(0, CATEGORIES).mapToObj(i -> categoryId("category-" + i)).toList();
		categories.forEach(id -> stored(new Category(id, List.of(), null, List.of(), List.of())));
		stored(new Catalog(CATALOG, List.of(PolicyResolverTest.policy(CATALOG_UID)), categories));
		IntStream.range(0, OFFERINGS).forEach(i -> stored(new Offering(offeringId("offering-" + i), List.of(),
				List.of(categories.get(i % CATEGORIES)))));

		delegate = mock(EntityRepository.class);
		when(delegate.get(any(), any())).thenAnswer(invocation -> delayed(() ->
				Mono.justOrEmpty(store.get(invocation.getArgument(0, URI.class).toString()))));
		when(delegate.findEntities(any(), any(), any(Class.class), any(), any(), any())).thenAnswer(invocation -> {
			int offset = invocation.getArgument(0, Integer.class);
			int limit = invocation.getArgument(1, Integer.class);
			Class<?> type = invocation.getArgument(2, Class.class);
			List<Object> all = store.values().stream().filter(type::isInstance).toList();
			List<Object> items = all.subList(Math.min(offset, all.size()), Math.min(offset + limit, all.size()));
			return delayed(() -> Mono.just(new PagedResult<>(items, offset, limit, all.size())));
		});
		when(delegate.createDomainEntity(any())).thenReturn(Mono.empty());
		when(delegate.updateDomainEntity(any(), any())).thenReturn(Mono.empty());
		when(delegate.deleteDomainEntity(any())).thenReturn(Mono.empty());

		DecisionCache decisionCache = mock(DecisionCache.class);
		when(decisionCache.decide(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> Mono.just(
				AccessDecision.policy(true, "verdict", invocation.getArgument(0))));
		PolicyResourceViews views = mock(PolicyResourceViews.class);
		when(views.find(any())).thenReturn(Optional.of(new IdView()));
		CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, cached);
		asyncCache = cacheManager.getCache(CompositionCache.CACHE_NAME).async();
		CompositionCache compositionCache = TestCaches.compositionCache(cacheManager);
		PolicyCarriers carriers = ContainmentFixture.policyCarriers();
		AccessPolicyProperties properties = new AccessPolicyProperties();
		repository = new PolicyEnforcingEntityRepository(delegate, carriers,
				new PolicyResolver(delegate, carriers, compositionCache, properties),
				new PolicyDecider(decisionCache, properties), compositionCache,
				properties, new PolicyResourceRenderer(JsonMapper.createDefault(), views), request -> null,
				new RecordingAuditPublisher(properties), TestCaches.cursorMemo(properties));
	}

	private void stored(Object entity) {
		store.put(ContainmentFixture.idOf(entity), entity);
	}

	private static <T> Mono<T> delayed(Supplier<Mono<T>> answer) {
		return Mono.defer(answer).delaySubscription(STORAGE_DELAY);
	}

	private static <T> T asConsumer(Supplier<T> call) {
		return ServerRequestContext.with(HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
				CONSUMER), call);
	}

	private void listPage() {
		PagedResult<Offering> page = asConsumer(() -> repository.findEntities(0, OFFERINGS, Offering.class, null,
				null, ContainmentFixture.OFFERING_TYPE)).block(BLOCK_TIMEOUT);
		assertEquals(OFFERINGS, page.items().size());
	}

	private long storageCalls(String method, Class<?> type) {
		return mockingDetails(delegate).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals(method)
						&& (type == null || invocation.getArguments()[2] == type))
				.count();
	}

	private long cacheReads(String key) {
		return mockingDetails(asyncCache).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("get")
						&& key.equals(invocation.getArguments()[0]))
				.count();
	}

	private void assertContainerCost(int scansPerType, int gets, int indexReads) {
		assertEquals(1, storageCalls("findEntities", Offering.class), "The page itself.");
		assertEquals(scansPerType, storageCalls("findEntities", Catalog.class));
		assertEquals(scansPerType, storageCalls("findEntities", Category.class));
		assertEquals(gets, storageCalls("get", null));
		assertEquals(indexReads, cacheReads(CONTAINER_INDEX_KEY));
	}

	private void forget() {
		clearInvocations(delegate, asyncCache);
	}

	@RepeatedTest(COLD_RUNS)
	void aColdPageScansEachContainerTypeOnceAndGetsEachContainerAndOfferingOnce() {
		listPage();

		assertContainerCost(SCANS_PER_TYPE, CONTAINER_GETS + ROOT_GETS, 1);
	}

	@Test
	void aWarmPageReadsOnlyTheStampOncePerDecision() {
		listPage();
		forget();

		listPage();

		assertContainerCost(0, 0, 0);
		assertEquals(OFFERINGS, cacheReads(CONTAINER_INDEX_STAMP_KEY));
	}

	@Test
	void aCategoryUpdateCostsOneRebuildOnly() {
		listPage();
		Object category = store.get(categoryId("category-0"));
		asConsumer(() -> repository.updateDomainEntity(ContainmentFixture.idOf(category), category))
				.block(BLOCK_TIMEOUT);
		forget();

		listPage();
		// the update drops the index and the category's node; the offerings' nodes hold no containment and stay
		assertContainerCost(SCANS_PER_TYPE, CONTAINER_GETS, 1);

		forget();
		listPage();
		assertContainerCost(0, 0, 0);
	}

	static Stream<Arguments> containerWrites() {
		Stream<Named<BiFunction<EntityRepository, Object, Mono<Void>>>> writes = Stream.of(
				Named.of("create", EntityRepository::createDomainEntity),
				Named.of("update", (r, entity) -> r.updateDomainEntity(ContainmentFixture.idOf(entity), entity)),
				Named.of("delete", (r, entity) -> r.deleteDomainEntity(URI.create(ContainmentFixture.idOf(entity)))));
		List<Object> containers = List.of(new Catalog(catalogId("written"), List.of(), List.of()),
				new Category(categoryId("written"), List.of(), null, List.of(), List.of()));
		return writes.flatMap(write -> containers.stream().map(container -> Arguments.of(write, container)));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("containerWrites")
	void aContainerWriteThroughTheDecoratorDropsTheIndex(BiFunction<EntityRepository, Object, Mono<Void>> write,
			Object container) {
		listPage();
		assertTrue(cached.containsKey(CONTAINER_INDEX_KEY));

		asConsumer(() -> write.apply(repository, container)).block(BLOCK_TIMEOUT);

		assertFalse(cached.containsKey(CONTAINER_INDEX_KEY));
		assertFalse(cached.containsKey(CONTAINER_INDEX_STAMP_KEY));
	}
}
