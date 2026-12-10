package org.fiware.tmforum.accesspolicy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Catalog;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Category;
import org.fiware.tmforum.accesspolicy.ContainmentFixture.Offering;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.fiware.tmforum.accesspolicy.ContainmentFixture.catalogId;
import static org.fiware.tmforum.accesspolicy.ContainmentFixture.categoryId;
import static org.fiware.tmforum.accesspolicy.ContainmentFixture.offeringId;
import static org.fiware.tmforum.accesspolicy.PolicyResolverTest.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.intThat;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests how {@link PolicyResolver} passes catalog and category policies down to what they list, whichever side holds
 * each link, and how it scans the containers into the {@link ContainerIndex}: completeness, paging and the scan limit.
 */
class PolicyResolverContainerTest {

	// small, so a handful of containers already spans pages
	private static final int WINDOW = 2;
	private static final String OFFERING = offeringId("offering");
	private static final String OTHER_OFFERING = offeringId("other-offering");
	private static final String CHILD = categoryId("child");
	private static final String PARENT = categoryId("parent");
	private static final String OTHER_CATEGORY = categoryId("other-category");
	private static final String CATALOG = catalogId("partner-preview");
	private static final String OTHER_CATALOG = catalogId("public");
	private static final String OFFERING_UID = "urn:policy:offering";
	private static final String CHILD_UID = "urn:policy:child";
	private static final String PARENT_UID = "urn:policy:parent";
	private static final String CATALOG_UID = "urn:policy:catalog";
	private static final String OTHER_CATALOG_UID = "urn:policy:other-catalog";
	private static final String OTHER_CATEGORY_UID = "urn:policy:other-category";
	private static final String SHARED_UID = "urn:policy:shared";
	private static final String BODY = "body-one";
	private static final String OTHER_BODY = "body-two";
	private static final String PAGE_FAILURE = "broker down";
	private static final String MAX_CONTAINER_SCAN = "access-policy.max-container-scan";
	private static final String LEVEL_PREFIX = "level-";

	private final Map<String, Object> store = new LinkedHashMap<>();
	private final Map<Object, Object> cached = new HashMap<>();
	private final TestCaches.MutableClock clock = new TestCaches.MutableClock();
	private BiFunction<Class<?>, PagedResult<Object>, Mono<PagedResult<Object>>> pages = (type, page) -> Mono.just(page);
	private AccessPolicyProperties properties;
	private AsyncCache<?> asyncCache;
	private EntityRepository delegate;
	private CompositionCache compositionCache;
	private PolicyResolver resolver;
	private List<Logger> loggers;
	private ListAppender<ILoggingEvent> appender;

	@BeforeEach
	void setUp() {
		delegate = mock(EntityRepository.class);
		when(delegate.get(any(), any())).thenAnswer(invocation ->
				Mono.justOrEmpty(store.get(invocation.getArgument(0, URI.class).toString())));
		when(delegate.findEntities(any(), any(), any(Class.class), any(), any(), any())).thenAnswer(invocation -> {
			int offset = invocation.getArgument(0, Integer.class);
			int limit = invocation.getArgument(1, Integer.class);
			Class<?> type = invocation.getArgument(2, Class.class);
			List<Object> all = store.values().stream().filter(type::isInstance).toList();
			List<Object> items = all.subList(Math.min(offset, all.size()), Math.min(offset + limit, all.size()));
			return pages.apply(type, new PagedResult<>(items, offset, limit, all.size()));
		});
		properties = new AccessPolicyProperties();
		properties.setMaxWindow(WINDOW);
		CacheManager<Object> cacheManager = TestCaches.mapBacked(CompositionCache.CACHE_NAME, cached);
		asyncCache = cacheManager.getCache(CompositionCache.CACHE_NAME).async();
		compositionCache = TestCaches.compositionCache(cacheManager, clock);
		resolver = new PolicyResolver(delegate, ContainmentFixture.policyCarriers(), compositionCache, properties);
		// the index's failures are logged by the cache that loads it
		loggers = Stream.of(PolicyResolver.class, CompositionCache.class)
				.map(type -> (Logger) LoggerFactory.getLogger(type)).toList();
		appender = new ListAppender<>();
		appender.start();
		loggers.forEach(logger -> logger.addAppender(appender));
	}

	@AfterEach
	void tearDown() {
		loggers.forEach(logger -> logger.detachAppender(appender));
	}

	private void stored(Object... entities) {
		for (Object entity : entities) {
			store.put(ContainmentFixture.idOf(entity), entity);
		}
	}

	private ResolvedPolicies resolve(Object root) {
		return resolve(root, PolicyAction.READ);
	}

	private ResolvedPolicies resolve(Object root, PolicyAction action) {
		return resolver.resolve(root, URI.create(ContainmentFixture.idOf(root)), action).block();
	}

	private ResolvedPolicies resolveListed(Object root) {
		return resolver.resolveListed(root, URI.create(ContainmentFixture.idOf(root)), PolicyAction.READ).block();
	}

	private long gets(String id) {
		return mockingDetails(delegate).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("get")
						&& URI.create(id).equals(invocation.getArguments()[0]))
				.count();
	}

	private static Set<String> uids(ResolvedPolicies resolved) {
		return resolved.policies().keySet();
	}

	private long scans(Class<?> type) {
		return mockingDetails(delegate).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("findEntities")
						&& invocation.getArguments()[2] == type)
				.count();
	}

	private long cacheReads(String key) {
		return mockingDetails(asyncCache).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("get")
						&& key.equals(invocation.getArguments()[0]))
				.count();
	}

	private static boolean containersUnreadable(ResolvedPolicies resolved) {
		return resolved.unreadable().stream()
				// container writers can fail the index, so its failure must deny under fail-open too
				.anyMatch(unreadable -> unreadable.reason().startsWith(PolicyResolver.CONTAINERS_UNREADABLE)
						&& unreadable.failClosed());
	}

	private static Offering offering(List<Object> policies, String... categories) {
		return new Offering(OFFERING, policies, List.of(categories));
	}

	private static Category category(String id, String uid, String parent, List<String> offerings,
			List<String> subCategories) {
		return new Category(id, List.of(policy(uid)), parent, offerings, subCategories);
	}

	private static Catalog catalog(String id, String uid, String... categories) {
		return new Catalog(id, List.of(policy(uid)), List.of(categories));
	}

	private static Stream<Arguments> linkSides() {
		Category unrelated = new Category(OTHER_CATEGORY, List.of(), null, List.of(), List.of());
		return Stream.of(
				Arguments.of("held by the children", offering(List.of(), CHILD), List.of(
						category(CHILD, CHILD_UID, PARENT, List.of(), List.of()),
						category(PARENT, PARENT_UID, null, List.of(), List.of()),
						catalog(CATALOG, CATALOG_UID, PARENT), unrelated), false),
				Arguments.of("held by the containers, in longer lists", offering(List.of()), List.of(
						category(CHILD, CHILD_UID, null, List.of(OTHER_OFFERING, OFFERING), List.of()),
						category(PARENT, PARENT_UID, null, List.of(OTHER_OFFERING),
								List.of(OTHER_CATEGORY, CHILD)),
						catalog(CATALOG, CATALOG_UID, OTHER_CATEGORY, PARENT), unrelated), true),
				Arguments.of("held by both sides", offering(List.of(), CHILD), List.of(
						category(CHILD, CHILD_UID, PARENT, List.of(OFFERING, OTHER_OFFERING), List.of()),
						category(PARENT, PARENT_UID, null, List.of(), List.of(CHILD, OTHER_CATEGORY)),
						catalog(CATALOG, CATALOG_UID, PARENT, OTHER_CATEGORY), unrelated), false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("linkSides")
	void anOfferingInheritsItsCategoriesAndCatalog(String name, Offering root, List<Object> containers,
			boolean containerHeldOnly) {
		stored(containers.toArray());
		// Orion-LD lists a container without its lists of two or more elements, so only a read by id holds them
		pages = (type, page) -> Mono.just(new PagedResult<>(page.items().stream().map(PolicyResolverContainerTest::unlinked)
				.toList(), page.offset(), page.limit(), page.totalCount()));

		ResolvedPolicies resolved = resolve(root);

		assertEquals(Set.of(CHILD_UID, PARENT_UID, CATALOG_UID), uids(resolved));
		assertEquals(List.of(), resolved.unreadable());
		// only the offering's own links say it agreed to its containers' policies
		assertEquals(containerHeldOnly, resolved.containerHeldOnly());
		// read once, by the scan, which caches the node the walk needs
		for (String container : List.of(CHILD, PARENT, CATALOG)) {
			verify(delegate, times(1)).get(eq(URI.create(container)), any());
		}
		verify(delegate, times(1)).get(eq(URI.create(OTHER_CATEGORY)), any());
	}

	private static Object unlinked(Object container) {
		return switch (container) {
			case Category category -> new Category(category.id(), category.policies(), category.parent(), List.of(),
					List.of());
			case Catalog catalog -> new Catalog(catalog.id(), catalog.policies(), List.of());
			default -> container;
		};
	}

	@Test
	void aCategoryInheritsItsParentAndItsCatalog() {
		Category child = category(CHILD, CHILD_UID, PARENT, List.of(), List.of());
		stored(child, category(PARENT, PARENT_UID, null, List.of(), List.of()), catalog(CATALOG, CATALOG_UID, PARENT));

		ResolvedPolicies resolved = resolve(child);

		assertEquals(Set.of(CHILD_UID, PARENT_UID, CATALOG_UID), uids(resolved));
		assertEquals(List.of(), resolved.unreadable());
	}

	@Test
	void twoCatalogsAreAUnion() {
		stored(category(CHILD, CHILD_UID, null, List.of(OFFERING), List.of()), catalog(CATALOG, CATALOG_UID, CHILD),
				catalog(OTHER_CATALOG, OTHER_CATALOG_UID, CHILD));

		ResolvedPolicies resolved = resolve(offering(List.of(policy(OFFERING_UID))));

		assertEquals(Set.of(OFFERING_UID, CHILD_UID, CATALOG_UID, OTHER_CATALOG_UID), uids(resolved));
		assertFalse(resolved.containerHeldOnly(), "The offering's own policy applies.");
	}

	@Test
	void aUidCollisionBetweenOfferingAndCatalogFailsClosed() {
		stored(new Category(CHILD, List.of(), null, List.of(OFFERING), List.of()),
				new Catalog(CATALOG, List.of(policy(SHARED_UID, OTHER_BODY)), List.of(CHILD)));

		ResolvedPolicies resolved = resolve(offering(List.of(policy(SHARED_UID, BODY))));

		assertEquals(Set.of(), resolved.policies().keySet());
		assertEquals(1, resolved.unreadable().size(), resolved.unreadable().toString());
		assertEquals(ScopedPolicyResolution.CONFLICTING_UID, resolved.unreadable().getFirst().reason());
		assertEquals(SHARED_UID, resolved.unreadable().getFirst().policyUid());
		assertTrue(resolved.unreadable().getFirst().failClosed(), "A container's copy must not lift it under fail-open.");
	}

	@Test
	void aWarmWalkReadsNothingAndFetchesTheIndexOnce() {
		stored(category(CHILD, CHILD_UID, PARENT, List.of(OFFERING), List.of()),
				category(OTHER_CATEGORY, PARENT_UID, null, List.of(OFFERING), List.of()),
				category(PARENT, PARENT_UID, null, List.of(), List.of()), catalog(CATALOG, CATALOG_UID, PARENT));
		Offering root = offering(List.of(), CHILD, OTHER_CATEGORY);
		ResolvedPolicies cold = resolve(root);
		assertEquals(1, scans(Catalog.class));
		assertEquals(2, scans(Category.class), "Three categories take two pages.");
		assertTrue(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
		clearInvocations(delegate, asyncCache);

		ResolvedPolicies warm = resolve(root);

		assertEquals(cold, warm);
		assertEquals(Set.of(CHILD_UID, PARENT_UID, CATALOG_UID), uids(warm));
		verify(delegate, never()).get(any(), any());
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), any(), any(), any());
		assertEquals(1, cacheReads(CompositionCache.CONTAINER_INDEX_STAMP_KEY),
				"The offering, two categories and a parent share one index fetch.");
		assertEquals(0, cacheReads(CompositionCache.CONTAINER_INDEX_KEY));
	}

	@Test
	void aTypeNoCarrierContainsNeverLoadsTheIndex() {
		ResolvedPolicies resolved = resolver.resolve(new PolicyResolverTest.Node("urn:ngsi-ld:node:root",
				List.of(policy(OFFERING_UID)), List.of()), URI.create("urn:ngsi-ld:node:root"), PolicyAction.READ)
				.block();

		assertEquals(Set.of(OFFERING_UID), uids(resolved));
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), any(), any(), any());
		assertEquals(0, cacheReads(CompositionCache.CONTAINER_INDEX_STAMP_KEY));
	}

	@Test
	void everyScanPassesNoQuery() {
		stored(IntStream.range(0, 2 * WINDOW + 1).mapToObj(i -> catalog(catalogId("c" + i), CATALOG_UID))
				.toArray());

		resolve(offering(List.of()));

		verify(delegate, atLeastOnce()).findEntities(any(), any(), any(Class.class), isNull(), isNull(), any());
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), notNull(), any(), any());
	}

	@ParameterizedTest(name = "{0} catalogs")
	@ValueSource(ints = {0, WINDOW - 1, WINDOW, 2 * WINDOW})
	void aScanRequestsNoEmptyTrailingPage(int catalogs) {
		stored(IntStream.range(0, catalogs).mapToObj(i -> catalog(catalogId("c" + i), CATALOG_UID)).toArray());

		ResolvedPolicies resolved = resolve(offering(List.of()));

		assertEquals(List.of(), resolved.unreadable());
		assertEquals(Math.max(1, (catalogs + WINDOW - 1) / WINDOW), scans(Catalog.class));
		assertEquals(1, scans(Category.class));
	}

	private static Stream<Arguments> overLimits() {
		return Stream.of(
				Arguments.of("the catalogs alone", 2 * WINDOW, 1),
				Arguments.of("catalogs and categories together", 2 * WINDOW + 1, 2));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("overLimits")
	void anOverLimitScanStopsOnTheFirstPages(String name, int limit, int calls) {
		properties.setMaxContainerScan(limit);
		stored(IntStream.range(0, 2 * WINDOW + 1).mapToObj(i -> catalog(catalogId("c" + i), CATALOG_UID)).toArray());
		stored(IntStream.range(0, 2 * WINDOW + 1).mapToObj(i -> new Category(categoryId("k" + i), List.of(), null,
				List.of(OFFERING), List.of())).toArray());

		ResolvedPolicies resolved = resolve(offering(List.of()));

		assertTrue(containersUnreadable(resolved), resolved.unreadable().toString());
		assertEquals(calls, mockingDetails(delegate).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("findEntities")).count());
		verify(delegate, never()).findEntities(intThat(offset -> offset > 0), any(), any(Class.class), any(), any(),
				any());
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
		assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
				&& event.getFormattedMessage().contains(MAX_CONTAINER_SCAN)), appender.list.toString());
	}

	/** Changes the pages of one container type, the way a broker that cannot vouch for a complete scan would. */
	enum Incompleteness {
		COUNT_CHANGES((page, all) -> page.offset() == 0 ? page
				: new PagedResult<>(page.items(), page.offset(), page.limit(), page.totalCount() + 1)),
		NO_COUNT_ON_THE_FIRST_PAGE((page, all) -> page.offset() == 0
				? new PagedResult<>(page.items(), page.offset(), page.limit(), null) : page),
		NO_COUNT_ON_A_LATER_PAGE((page, all) -> page.offset() == 0 ? page
				: new PagedResult<>(page.items(), page.offset(), page.limit(), null)),
		SKIPPED_BETWEEN_PAGES((page, all) -> page.offset() == 0 ? page
				: new PagedResult<>(page.items().subList(1, page.items().size()), page.offset(), page.limit(),
						page.totalCount())),
		DUPLICATE_PUSHES_ONE_OUT((page, all) -> {
			if (page.offset() == 0 || page.items().isEmpty()) {
				return page;
			}
			List<Object> items = new ArrayList<>(page.items());
			items.set(0, all.getFirst());
			return new PagedResult<>(items, page.offset(), page.limit(), page.totalCount());
		}),
		MORE_IDS_THAN_THE_COUNT((page, all) ->
				new PagedResult<>(page.items(), page.offset(), page.limit(), page.totalCount() - 1));

		private final BiFunction<PagedResult<Object>, List<Object>, PagedResult<Object>> change;

		Incompleteness(BiFunction<PagedResult<Object>, List<Object>, PagedResult<Object>> change) {
			this.change = change;
		}
	}

	private static Stream<Arguments> incompleteScans() {
		return Stream.of(Catalog.class, Category.class)
				.flatMap(type -> Stream.of(Incompleteness.values()).map(change -> Arguments.of(type, change)));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("incompleteScans")
	void anIncompleteScanIsUnreadableAndRetriedAfterTheInterval(Class<?> type, Incompleteness incompleteness) {
		stored(IntStream.range(0, 2 * WINDOW).mapToObj(i -> catalog(catalogId("c" + i), CATALOG_UID)).toArray());
		// two full pages of each type, the listing category among them
		stored(category(CHILD, CHILD_UID, null, List.of(OFFERING), List.of()));
		stored(IntStream.range(1, 2 * WINDOW).mapToObj(i -> new Category(categoryId("k" + i), List.of(), null,
				List.of(), List.of())).toArray());
		pages = (scanned, page) -> {
			if (scanned != type) {
				return Mono.just(page);
			}
			List<Object> all = store.values().stream().filter(type::isInstance).toList();
			return Mono.just(incompleteness.change.apply(page, all));
		};

		ResolvedPolicies failed = resolve(offering(List.of()));

		assertTrue(containersUnreadable(failed), failed.unreadable().toString());
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
		clearInvocations(delegate);
		pages = (scanned, page) -> Mono.just(page);
		assertTrue(containersUnreadable(resolve(offering(List.of()))), "Within the interval the failure stands.");
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), any(), any(), any());

		clock.advance(CompositionCache.INDEX_FAILURE_RETRY_INTERVAL);
		ResolvedPolicies retried = resolve(offering(List.of()));

		assertEquals(List.of(), retried.unreadable());
		assertEquals(Set.of(CHILD_UID), uids(retried));
		assertTrue(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
	}

	@Test
	void aFailingPageIsUnreadableAndNotCached() {
		stored(category(CHILD, CHILD_UID, null, List.of(OFFERING), List.of()));
		pages = (type, page) -> type == Category.class ? Mono.error(new IllegalStateException(PAGE_FAILURE))
				: Mono.just(page);

		ResolvedPolicies resolved = resolve(offering(List.of()));

		assertTrue(containersUnreadable(resolved), resolved.unreadable().toString());
		assertEquals(Set.of(), uids(resolved));
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_STAMP_KEY));
	}

	@Test
	void aFailingContainerReadIsUnreadableNotCachedAndRetriedAfterTheInterval() {
		stored(category(CHILD, CHILD_UID, null, List.of(OFFERING), List.of()), catalog(CATALOG, CATALOG_UID, CHILD));
		doReturn(Mono.error(new IllegalStateException(PAGE_FAILURE))).when(delegate).get(eq(URI.create(CATALOG)), any());

		ResolvedPolicies failed = resolve(offering(List.of()));

		assertTrue(containersUnreadable(failed), failed.unreadable().toString());
		assertEquals(Set.of(), uids(failed));
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_KEY));
		assertFalse(cached.containsKey(CompositionCache.CONTAINER_INDEX_STAMP_KEY));
		clearInvocations(delegate);
		assertTrue(containersUnreadable(resolve(offering(List.of()))), "Within the interval the failure stands.");
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), any(), any(), any());

		doAnswer(invocation -> Mono.just(store.get(CATALOG))).when(delegate).get(eq(URI.create(CATALOG)), any());
		clock.advance(CompositionCache.INDEX_FAILURE_RETRY_INTERVAL);
		ResolvedPolicies retried = resolve(offering(List.of()));

		assertEquals(List.of(), retried.unreadable());
		assertEquals(Set.of(CHILD_UID, CATALOG_UID), uids(retried));
	}

	@Test
	void aContainerGoneBetweenScanAndReadAddsNoLink() {
		stored(category(CHILD, CHILD_UID, null, List.of(OFFERING), List.of()), catalog(CATALOG, CATALOG_UID, CHILD));
		// still listed by the scan, deleted before its read by id
		doReturn(Mono.empty()).when(delegate).get(eq(URI.create(CATALOG)), any());

		ResolvedPolicies resolved = resolve(offering(List.of()));

		assertEquals(List.of(), resolved.unreadable());
		assertEquals(Set.of(CHILD_UID), uids(resolved));
		ContainerIndex index = (ContainerIndex) cached.get(CompositionCache.CONTAINER_INDEX_KEY);
		assertEquals(List.of(), index.containersOf(CHILD));
		assertFalse(cached.containsKey(CATALOG));
	}

	@Test
	void anIndexThatCompletesEmptyFailsClosed() {
		CompositionCache emptyIndex = mock(CompositionCache.class);
		when(emptyIndex.index(any())).thenReturn(Mono.empty());
		PolicyResolver emptyIndexResolver = new PolicyResolver(delegate, ContainmentFixture.policyCarriers(),
				emptyIndex, properties);

		ResolvedPolicies resolved = emptyIndexResolver.resolve(offering(List.of()), URI.create(OFFERING),
				PolicyAction.READ).block();

		assertTrue(resolved.unreadable().stream().anyMatch(unreadable ->
						unreadable.reason().startsWith(PolicyResolver.CONTAINERS_UNREADABLE)
								&& unreadable.reason().contains(PolicyResolver.NO_INDEX)),
				resolved.unreadable().toString());
	}

	// Orion-LD lists the offering without its two categories (MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY)
	private void storeOfferingInTwoCategories() {
		stored(offering(List.of(), CHILD, OTHER_CATEGORY), category(CHILD, CHILD_UID, null, List.of(), List.of()),
				category(OTHER_CATEGORY, OTHER_CATEGORY_UID, null, List.of(), List.of()),
				catalog(CATALOG, CATALOG_UID, CHILD));
	}

	@Test
	void aListedRootStrippedOfItsCategoriesInheritsThemFromItsStoredNode() {
		storeOfferingInTwoCategories();

		assertEquals(Set.of(), uids(resolve(offering(List.of()))), "A read by id trusts the entity it read.");
		ResolvedPolicies resolved = resolveListed(offering(List.of()));

		assertEquals(Set.of(CHILD_UID, OTHER_CATEGORY_UID, CATALOG_UID), uids(resolved));
		assertEquals(List.of(), resolved.unreadable());
	}

	@Test
	void aListedRootsStoredNodeIsCachedAndEvictedWithIt() {
		storeOfferingInTwoCategories();
		resolveListed(offering(List.of()));
		resolveListed(offering(List.of()));
		assertEquals(1, gets(OFFERING), "The second decision finds the root's node in the cache.");

		compositionCache.evict(OFFERING).block();
		resolveListed(offering(List.of()));
		assertEquals(2, gets(OFFERING), "A write of the root drops its node.");
	}

	@Test
	void aListedRootWhoseReadFailsIsUnreadable() {
		storeOfferingInTwoCategories();
		doReturn(Mono.error(new IllegalStateException(PAGE_FAILURE))).when(delegate).get(eq(URI.create(OFFERING)),
				any());

		ResolvedPolicies resolved = resolveListed(offering(List.of(), CHILD));

		assertEquals(Set.of(CHILD_UID, CATALOG_UID), uids(resolved), "The listed links are still followed.");
		assertEquals(List.of(PolicyResolver.COMPOSED_LOCATION.formatted(OFFERING, PolicyResolver.STORED_COMPOSITION)),
				resolved.unreadable().stream().map(UnreadablePolicy::location).toList());
		assertFalse(cached.containsKey(OFFERING));
	}

	@Test
	void aListedRootDeletedSinceTheListKeepsItsListedLinks() {
		stored(category(CHILD, CHILD_UID, null, List.of(), List.of()), catalog(CATALOG, CATALOG_UID, CHILD));

		ResolvedPolicies resolved = resolveListed(offering(List.of(), CHILD));

		assertEquals(Set.of(CHILD_UID, CATALOG_UID), uids(resolved));
		assertEquals(List.of(), resolved.unreadable());
	}

	@Test
	void aCategoryChainPastTheDepthLimitDeniesEvenUnderFailOpen() {
		int levels = PolicyResolver.MAX_COMPOSITION_DEPTH + 1;
		for (int level = 1; level <= levels; level++) {
			String parent = level == levels ? null : categoryId(LEVEL_PREFIX + (level + 1));
			stored(category(categoryId(LEVEL_PREFIX + level), PARENT_UID + level, parent, List.of(), List.of()));
		}

		ResolvedPolicies resolved = resolve(offering(List.of(), categoryId(LEVEL_PREFIX + 1)));

		assertEquals(PolicyResolver.MAX_COMPOSITION_DEPTH, uids(resolved).size(), uids(resolved).toString());
		assertEquals(List.of(true), resolved.unreadable().stream()
				.filter(unreadable -> PolicyResolver.TOO_DEEP.equals(unreadable.reason()))
				.map(UnreadablePolicy::failClosed).toList(), resolved.unreadable().toString());
	}

	/** A policy with a rule for each action, so only the walk decides whether it is consulted at {@code use}. */
	private static Map<String, Object> forBothActions(String uid) {
		Map<String, Object> constraint = Map.of("leftOperand", "vc:country", "operator", "eq", "rightOperand", BODY);
		return Map.of("@context", "http://www.w3.org/ns/odrl.jsonld", "odrl:uid", uid,
				"permission", List.of(
						Map.of("action", "read", "dspace:scope", "catalog", "constraint", constraint),
						Map.of("action", "use", "dspace:scope", "contract.negotiation", "constraint", constraint)));
	}

	private static Stream<Arguments> containerPaths() {
		return Stream.of(
				Arguments.of("a catalog listing the offering",
						new Offering(OFFERING, List.of(forBothActions(OFFERING_UID)), List.of()),
						List.of(new Category(CHILD, List.of(), null, List.of(OFFERING), List.of()),
								new Catalog(CATALOG, List.of(forBothActions(CATALOG_UID)), List.of(CHILD))),
						Set.of(OFFERING_UID, CATALOG_UID)),
				Arguments.of("a category in the offering's category list",
						new Offering(OFFERING, List.of(forBothActions(OFFERING_UID)), List.of(CHILD)),
						List.of(new Category(CHILD, List.of(forBothActions(CHILD_UID)), null, List.of(), List.of())),
						Set.of(OFFERING_UID, CHILD_UID)),
				Arguments.of("that category's parent",
						new Offering(OFFERING, List.of(forBothActions(OFFERING_UID)), List.of(CHILD)),
						List.of(new Category(CHILD, List.of(), PARENT, List.of(), List.of()),
								new Category(PARENT, List.of(forBothActions(PARENT_UID)), null, List.of(), List.of())),
						Set.of(OFFERING_UID, PARENT_UID)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("containerPaths")
	void aContainerIsConsultedAtReadButNeverWalkedAtUse(String name, Offering root, List<Object> containers,
			Set<String> atRead) {
		stored(containers.toArray());

		ResolvedPolicies atUse = resolve(root, PolicyAction.USE);

		assertEquals(Set.of(OFFERING_UID), uids(atUse));
		assertEquals(List.of(), atUse.unreadable());
		assertFalse(atUse.containerHeldOnly());
		for (Object container : containers) {
			assertEquals(0, gets(ContainmentFixture.idOf(container)), "No container is read at use.");
		}
		verify(delegate, never()).findEntities(any(), any(), any(Class.class), any(), any(), any());
		assertEquals(0, cacheReads(CompositionCache.CONTAINER_INDEX_STAMP_KEY), "The index is never fetched at use.");

		assertEquals(atRead, uids(resolve(root, PolicyAction.READ)));
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void anUnreadableCategoryOfTheOfferingIsUnreadableAtReadOnly(PolicyAction action) {
		stored(category(CHILD, CHILD_UID, null, List.of(), List.of()));
		doReturn(Mono.error(new IllegalStateException(PAGE_FAILURE))).when(delegate).get(eq(URI.create(CHILD)), any());

		ResolvedPolicies resolved = resolve(offering(List.of(), CHILD), action);

		assertEquals(action == PolicyAction.READ, resolved.unreadable().stream()
				.anyMatch(unreadable -> unreadable.reason().startsWith(PolicyResolver.COMPOSED_UNREADABLE)),
				resolved.unreadable().toString());
		if (action == PolicyAction.USE) {
			assertEquals(List.of(), resolved.unreadable());
			assertEquals(0, gets(CHILD));
		}
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void aTooDeepCategoryChainIsUnreadableAtReadOnly(PolicyAction action) {
		int levels = PolicyResolver.MAX_COMPOSITION_DEPTH + 1;
		for (int level = 1; level <= levels; level++) {
			String parent = level == levels ? null : categoryId(LEVEL_PREFIX + (level + 1));
			stored(category(categoryId(LEVEL_PREFIX + level), PARENT_UID + level, parent, List.of(), List.of()));
		}

		ResolvedPolicies resolved = resolve(offering(List.of(), categoryId(LEVEL_PREFIX + 1)), action);

		assertEquals(action == PolicyAction.READ ? List.of(PolicyResolver.TOO_DEEP) : List.of(),
				resolved.unreadable().stream().map(UnreadablePolicy::reason)
						.filter(PolicyResolver.TOO_DEEP::equals).toList(), resolved.unreadable().toString());
		if (action == PolicyAction.USE) {
			assertEquals(List.of(), resolved.unreadable());
		}
	}

	@ParameterizedTest
	@EnumSource(PolicyAction.class)
	void aMissingCategoryRestrictsNothingAtEitherAction(PolicyAction action) {
		ResolvedPolicies resolved = resolve(offering(List.of(), CHILD), action);

		assertEquals(List.of(), resolved.unreadable());
		assertTrue(resolved.isEmpty(), resolved.toString());
	}

	@Test
	void aListedRootsStoredPoliciesCountAsItsOwn() {
		// Orion-LD lists the offering without a property list of two or more elements, its policy among them
		stored(offering(List.of(policy(OFFERING_UID))));

		ResolvedPolicies resolved = resolveListed(offering(List.of()));

		assertEquals(Set.of(OFFERING_UID), uids(resolved));
		assertEquals(List.of(), resolved.unreadable());
	}

	@Test
	void aStorageListingCompleteEntitiesSkipsTheListedRootsStoredNode() {
		storeOfferingInTwoCategories();
		when(delegate.listsCompleteEntities()).thenReturn(true);

		ResolvedPolicies resolved = resolveListed(offering(List.of(), CHILD, OTHER_CATEGORY));

		assertEquals(Set.of(CHILD_UID, OTHER_CATEGORY_UID, CATALOG_UID), uids(resolved));
		assertEquals(0, gets(OFFERING), "The listed entity is already complete.");
	}
}
