package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.cache.SyncCache;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.serialize.ObjectSerializer;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.json.JsonMapper;
import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.accesspolicy.CursorMemo.Entry;
import org.fiware.tmforum.accesspolicy.CursorMemo.MemoKey;
import org.fiware.tmforum.accesspolicy.CursorMemo.Start;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepositoryTest.Offering;
import org.fiware.tmforum.accesspolicy.TestCaches.MutableClock;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.query.AttributePath;
import org.fiware.tmforum.storage.query.ComparisonOperator;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.QueryFilter;
import org.fiware.tmforum.storage.query.SortKey;
import org.fiware.tmforum.storage.query.ValueType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CursorMemoTest {

	private static final String IDENTITY = "did:web:alice.example";
	private static final String OTHER_IDENTITY = "did:web:bob.example";
	private static final String TOKEN = "token";
	private static final Map<String, Object> CLAIMS = Map.of("type", "MembershipCredential", "level", "gold");
	private static final Map<String, Object> OTHER_CLAIMS = Map.of("type", "MembershipCredential", "level", "basic");
	private static final Duration LONG_TOKEN_LIFETIME = Duration.ofHours(1);
	private static final Duration SHORT = Duration.ofSeconds(20);
	private static final Duration MEDIUM = Duration.ofSeconds(40);
	private static final Duration LONG = Duration.ofSeconds(60);
	private static final Duration RESUMED_AFTER = Duration.ofSeconds(50);
	private static final Duration JUST_BEFORE = Duration.ofMillis(1);
	private static final String LIST_KIND = "findEntities";
	private static final String OTHER_LIST_KIND = "findEntitiesPolymorphic";
	private static final String RESOURCE_TYPES = "org.example.ProductOffering";
	private static final String IDS = "urn:ngsi-ld:product-offering:1";
	private static final String TYPES = "product-offering";
	private static final int FILTERED_OFFSET = 10;
	private static final int STORAGE_OFFSET = 37;
	private static final String BOUNDARY_ID = "urn:ngsi-ld:product-offering:boundary";
	private static final URI GOVERNED_ID = URI.create("urn:ngsi-ld:product-offering:changed");
	private static final URI UNGOVERNED_ID = URI.create("urn:ngsi-ld:product-order:changed");
	private static final String ADDITIONAL_TYPE = "partner-offering";
	private static final URI ADDITIONAL_ID = URI.create("urn:ngsi-ld:" + ADDITIONAL_TYPE + ":changed");
	private static final String STAMP = "4b0f4b8e-8b0a-4f7e-9d5e-7c1d2a3b4c5d";
	private static final String INSTANCE = "0c9e1f7a-2b3d-4e5f-8a6b-7c8d9e0f1a2b";
	private static final long GENERATION = 3;
	private static final long PREFIX_SINCE = 1_795_694_400_000L;
	private static final long VALID_UNTIL = PREFIX_SINCE + LONG.toMillis();
	private static final Instant KEY_EXPIRY = Instant.EPOCH.plus(Duration.ofDays(2));

	private static final AttributePath NAME = new AttributePath(List.of("name"), true);
	private static final QueryFilter NAME_IS_A = comparison(NAME, "a");
	private static final QueryFilter NAME_IS_B = comparison(NAME, "b");
	private static final EntityQuery QUERY = new EntityQuery(Object.class, NAME_IS_A,
			List.of(new SortKey(NAME, ValueType.STRING, false)));

	private final MutableClock clock = new MutableClock();
	private Map<Object, Object> store;
	private CacheManager<Object> cacheManager;
	private AccessPolicyProperties properties;
	private CursorMemo memo;
	private Subject subject;
	private MemoKey key;

	@BeforeEach
	void setUp() {
		clock.advance(Duration.ofDays(1));
		store = new HashMap<>();
		cacheManager = TestCaches.mapBacked(CursorMemo.CACHE_NAME, store);
		properties = properties(LONG, LONG);
		memo = new CursorMemo(properties, cacheManager, clock);
		subject = subject(IDENTITY, CLAIMS, LONG_TOKEN_LIFETIME);
		key = memo.key(subject, LIST_KIND, RESOURCE_TYPES, QUERY, IDS, TYPES);
	}

	@Test
	void hitReturnsRecordedEntry() {
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		Entry entry = memo.lookup(key, FILTERED_OFFSET).block();

		assertNotNull(entry, "A recorded entry must be a hit.");
		assertEquals(STORAGE_OFFSET, entry.storageOffset());
		assertEquals(BOUNDARY_ID, entry.boundaryId());
		assertEquals(start.generation(), entry.generation());
		assertEquals(start.startedAt(), entry.prefixSince());
	}

	@Test
	void unknownOffsetIsMiss() {
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		assertNull(memo.lookup(key, FILTERED_OFFSET + 1).block(), "Only exact offsets may hit.");
	}

	@Test
	void offsetZeroIsNeverStored() {
		Start start = memo.start().block();
		memo.record(key, 0, STORAGE_OFFSET, BOUNDARY_ID, start, start.startedAt(), subject).block();

		assertTrue(store.isEmpty(), "Offset 0 always scans from storage offset 0.");
		assertNull(memo.lookup(key, 0).block());
	}

	@Test
	void invalidateDropsEntry() {
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		memo.invalidate(key, FILTERED_OFFSET).block();

		assertNull(memo.lookup(key, FILTERED_OFFSET).block());
	}

	static Stream<Arguments> lifetimes() {
		return Stream.of(
				Arguments.of("ttl", SHORT, LONG, LONG_TOKEN_LIFETIME, SHORT),
				Arguments.of("decision-ttl", LONG, MEDIUM, LONG_TOKEN_LIFETIME, MEDIUM),
				Arguments.of("token expiry", LONG, MEDIUM, SHORT, SHORT));
	}

	@ParameterizedTest(name = "expires at {0}")
	@MethodSource("lifetimes")
	void expiresAtValidUntil(String bound, Duration ttl, Duration decisionTtl, Duration tokenLifetime,
			Duration expected) {
		memo = new CursorMemo(properties(ttl, decisionTtl), cacheManager, clock);
		subject = subject(IDENTITY, CLAIMS, tokenLifetime);
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		clock.advance(expected.minus(JUST_BEFORE));
		assertNotNull(memo.lookup(key, FILTERED_OFFSET).block(), "The entry must hit before " + bound + ".");
		clock.advance(JUST_BEFORE);
		assertNull(memo.lookup(key, FILTERED_OFFSET).block(), "The entry must expire at " + bound + ".");
		assertTrue(entries().isEmpty(), "An expired entry must be invalidated.");
	}

	static Stream<Arguments> chainedLifetimes() {
		return Stream.of(Arguments.of(LONG, Duration.ofSeconds(55)), Arguments.of(Duration.ofSeconds(55), LONG));
	}

	@ParameterizedTest(name = "ttl {0}, decision-ttl {1}")
	@MethodSource("chainedLifetimes")
	void chainedEntryExpiresFromWalkOrigin(Duration ttl, Duration decisionTtl) {
		memo = new CursorMemo(properties(ttl, decisionTtl), cacheManager, clock);
		long origin = clock.millis();
		clock.advance(RESUMED_AFTER);
		Start resumed = memo.start().block();
		record(memo, resumed, origin);

		Entry entry = memo.lookup(key, FILTERED_OFFSET).block();
		long lifetime = Math.min(ttl.toMillis(), decisionTtl.toMillis());
		assertNotNull(entry);
		assertEquals(origin, entry.prefixSince(), "A resumed entry keeps the walk origin.");
		assertEquals(origin + lifetime, entry.validUntil(), "The lifetime counts from the walk origin.");

		clock.advance(Duration.ofMillis(origin + lifetime - clock.millis()));
		assertNull(memo.lookup(key, FILTERED_OFFSET).block(), "The chained entry must expire with its origin.");
	}

	@Test
	void entryExpiredAtRecordTimeIsNotStored() {
		long origin = clock.millis();
		clock.advance(LONG);
		Start start = memo.start().block();
		record(memo, start, origin);

		assertTrue(store.isEmpty(), "An entry whose prefix is already too old must not be stored.");
	}

	static Stream<Arguments> writes() {
		return Stream.of(Arguments.of(GOVERNED_ID, true), Arguments.of(UNGOVERNED_ID, false));
	}

	@ParameterizedTest(name = "{0}: stale {1}")
	@MethodSource("writes")
	void governedWriteMovesGeneration(URI changed, boolean stale) {
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		memo.entityChanged(changed).block();

		assertEquals(stale, memo.start().block().generation() != start.generation());
		assertEquals(stale, memo.lookup(key, FILTERED_OFFSET).block() == null);
	}

	@Test
	void additionalGovernedTypeMovesGenerationAndStamp() {
		properties.setAdditionalGovernedTypes(List.of(ADDITIONAL_TYPE));
		Start before = memo.start().block();

		memo.entityChanged(ADDITIONAL_ID).block();

		Start after = memo.start().block();
		assertNotEquals(before.generation(), after.generation(), "The local generation must move.");
		assertNotNull(after.stamp(), "A new stamp must be written.");
		assertNotEquals(before.stamp(), after.stamp(), "The stamp must move.");
	}

	@Test
	void writeInOtherProcessIsSeenThroughStamp() {
		CursorMemo other = new CursorMemo(properties, cacheManager, clock);
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		other.entityChanged(GOVERNED_ID).block();

		assertEquals(start.generation(), memo.start().block().generation(), "The local generation stays.");
		assertNull(memo.lookup(key, FILTERED_OFFSET).block(), "The other process's stamp must make it stale.");
		assertTrue(entries().isEmpty(), "A stale entry must be invalidated.");
	}

	@Test
	void otherInstanceEntryHitsOnStampAlone() {
		CursorMemo other = new CursorMemo(properties, cacheManager, clock);
		memo.entityChanged(GOVERNED_ID).block();
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		assertNotNull(other.lookup(key, FILTERED_OFFSET).block(),
				"Another instance must accept the entry on the stamp alone.");
		assertNotNull(memo.lookup(key, FILTERED_OFFSET).block(),
				"The other instance's lookup must not have invalidated the entry.");
	}

	@Test
	void localEntryWithOldGenerationIsStaleDespiteStamp() {
		Start start = memo.start().block();
		record(memo, start, start.startedAt());
		Object stamp = store.get(CursorMemo.STAMP_KEY);

		memo.entityChanged(GOVERNED_ID).block();
		// the stamp put failed: the shared stamp is unchanged
		if (stamp == null) {
			store.remove(CursorMemo.STAMP_KEY);
		} else {
			store.put(CursorMemo.STAMP_KEY, stamp);
		}

		assertNull(memo.lookup(key, FILTERED_OFFSET).block(), "The local generation alone must make it stale.");
		assertTrue(entries().isEmpty(), "A stale entry must be invalidated.");
	}

	@Test
	void absentStampIsAccepted() {
		memo.entityChanged(GOVERNED_ID).block();
		Start start = memo.start().block();
		record(memo, start, start.startedAt());

		store.remove(CursorMemo.STAMP_KEY);

		assertNotNull(memo.lookup(key, FILTERED_OFFSET).block(), "An absent stamp must not invalidate.");
	}

	static Stream<Arguments> keyVariants() {
		Subject alice = identified(IDENTITY, CLAIMS);
		AttributePath undeclared = new AttributePath(NAME.segments(), false);
		List<SortKey> ascending = QUERY.sort();
		return Stream.of(
				Arguments.of("identity", identified(OTHER_IDENTITY, CLAIMS), LIST_KIND, QUERY, IDS,
						TYPES),
				Arguments.of("fingerprint", identified(IDENTITY, OTHER_CLAIMS), LIST_KIND, QUERY,
						IDS, TYPES),
				Arguments.of("anonymous", Subject.ANONYMOUS, LIST_KIND, QUERY, IDS, TYPES),
				Arguments.of("list kind", alice, OTHER_LIST_KIND, QUERY, IDS, TYPES),
				Arguments.of("ids", alice, LIST_KIND, QUERY, null, TYPES),
				Arguments.of("types", alice, LIST_KIND, QUERY, IDS, null),
				Arguments.of("no query", alice, LIST_KIND, null, IDS, TYPES),
				Arguments.of("filter", alice, LIST_KIND, query(NAME_IS_B, ascending), IDS, TYPES),
				Arguments.of("no filter", alice, LIST_KIND, query(null, ascending), IDS, TYPES),
				Arguments.of("sort", alice, LIST_KIND, query(NAME_IS_A, List.of()), IDS, TYPES),
				Arguments.of("descending", alice, LIST_KIND,
						query(NAME_IS_A, List.of(new SortKey(NAME, ValueType.STRING, true))), IDS, TYPES),
				Arguments.of("sort value type", alice, LIST_KIND,
						query(NAME_IS_A, List.of(new SortKey(NAME, null, false))), IDS, TYPES),
				Arguments.of("undeclared attribute", alice, LIST_KIND,
						query(comparison(undeclared, "a"), ascending), IDS, TYPES),
				Arguments.of("query class", alice, LIST_KIND,
						new EntityQuery(String.class, NAME_IS_A, ascending), IDS, TYPES));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("keyVariants")
	void everyPartChangesKey(String part, Subject otherSubject, String listKind, EntityQuery query, String ids,
			String types) {
		assertNotEquals(key, memo.key(otherSubject, listKind, RESOURCE_TYPES, query, ids, types),
				"The " + part + " must change the key.");
	}

	@Test
	void resourceTypesChangeKey() {
		assertNotEquals(key, memo.key(subject, LIST_KIND, Object.class.getName(), QUERY, IDS, TYPES));
	}

	@Test
	void sameRequestSharesKey() {
		assertEquals(key, memo.key(subject(IDENTITY, CLAIMS, LONG_TOKEN_LIFETIME), LIST_KIND, RESOURCE_TYPES,
				new EntityQuery(Object.class, comparison(NAME, "a"), QUERY.sort()), IDS, TYPES));
	}

	static Stream<Arguments> ambiguousQueries() {
		List<SortKey> sort = List.of();
		return Stream.of(
				Arguments.of("allOf vs anyOf",
						query(new QueryFilter.AllOf(List.of(NAME_IS_A, NAME_IS_B)), sort),
						query(new QueryFilter.AnyOf(List.of(NAME_IS_A, NAME_IS_B)), sort)),
				Arguments.of("joined literal vs two values",
						query(comparison(NAME, "a,b"), sort),
						query(comparison(NAME, "a", "b"), sort)),
				Arguments.of("declared vs undeclared",
						query(NAME_IS_A, sort),
						query(comparison(new AttributePath(NAME.segments(), false), "a"), sort)),
				Arguments.of("segments vs dotted segment",
						query(comparison(new AttributePath(List.of("a", "b"), true), "a"), sort),
						query(comparison(new AttributePath(List.of("a.b"), true), "a"), sort)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("ambiguousQueries")
	void lookalikeQueriesHaveDistinctKeys(String name, EntityQuery first, EntityQuery second) {
		assertNotEquals(memo.key(subject, LIST_KIND, RESOURCE_TYPES, first, IDS, TYPES),
				memo.key(subject, LIST_KIND, RESOURCE_TYPES, second, IDS, TYPES));
	}

	@Test
	void failingCacheIsMiss() {
		memo = new CursorMemo(properties, failingCacheManager(), clock);
		Start start = memo.start().block();

		assertNotNull(start, "An unreadable stamp must still start a scan.");
		assertNull(start.stamp());
		record(memo, start, start.startedAt());
		assertNull(memo.lookup(key, FILTERED_OFFSET).block(), "A failing read must be a miss.");
		memo.invalidate(key, FILTERED_OFFSET).block();
		memo.entityChanged(GOVERNED_ID).block();
		assertNotEquals(start.generation(), memo.start().block().generation(),
				"A failing stamp put must still move the local generation.");
	}

	@Test
	void missingCacheFailsConstruction() {
		CacheManager<Object> otherCache = TestCaches.mapBacked(DecisionCache.CACHE_NAME, new HashMap<>());

		assertThrows(ConfigurationException.class, () -> new CursorMemo(properties, otherCache, clock));
	}

	@ParameterizedTest
	@ValueSource(strings = {STAMP, ""})
	void entrySurvivesJacksonObjectSerializer(String stamp) throws ClassNotFoundException {
		Entry entry = new Entry(STORAGE_OFFSET, BOUNDARY_ID, INSTANCE, GENERATION, stamp.isEmpty() ? null : stamp,
				PREFIX_SINCE, VALID_UNTIL);
		try (ApplicationContext context =
				ApplicationContext.run(CachedDecisionSerializationTest.DEPLOYED_JACKSON_CONFIGURATION)) {
			ObjectSerializer serializer = context.findOrInstantiateBean(
					Class.forName(DecisionCache.VALUE_SERIALIZER).asSubclass(ObjectSerializer.class)).orElseThrow();

			byte[] stored = serializer.serialize(entry).orElseThrow();

			assertEquals(entry, serializer.deserialize(stored, Argument.of(Entry.class)).orElseThrow());
		}
	}

	private void record(CursorMemo recorder, Start start, long prefixSince) {
		recorder.record(key, FILTERED_OFFSET, STORAGE_OFFSET, BOUNDARY_ID, start, prefixSince, subject).block();
	}

	private Map<Object, Object> entries() {
		Map<Object, Object> entries = new HashMap<>(store);
		entries.remove(CursorMemo.STAMP_KEY);
		return entries;
	}

	private Subject subject(String identity, Map<String, Object> claims, Duration lifetime) {
		return Subject.of(identity, claims, Instant.ofEpochMilli(clock.millis()).plus(lifetime), TOKEN);
	}

	// the key ignores the expiry, so key variants need no clock
	private static Subject identified(String identity, Map<String, Object> claims) {
		return Subject.of(identity, claims, KEY_EXPIRY, TOKEN);
	}

	private static AccessPolicyProperties properties(Duration ttl, Duration decisionTtl) {
		AccessPolicyProperties properties = new AccessPolicyProperties();
		properties.setDecisionTtl(decisionTtl);
		properties.getCursorMemo().setTtl(ttl);
		return properties;
	}

	private static QueryFilter comparison(AttributePath attribute, String... values) {
		return new QueryFilter.Comparison(attribute, ComparisonOperator.EQUALS, ValueType.STRING, List.of(values));
	}

	private static EntityQuery query(QueryFilter filter, List<SortKey> sort) {
		return new EntityQuery(Object.class, filter, sort);
	}

	@SuppressWarnings("unchecked")
	private static CacheManager<Object> failingCacheManager() {
		CacheManager<Object> failing = mock(CacheManager.class);
		SyncCache<Object> syncCache = mock(SyncCache.class);
		AsyncCache<Object> asyncCache = mock(AsyncCache.class);
		IllegalStateException down = new IllegalStateException("cache down");
		when(failing.getCacheNames()).thenReturn(Set.of(CursorMemo.CACHE_NAME));
		when(failing.getCache(CursorMemo.CACHE_NAME)).thenReturn(syncCache);
		when(syncCache.async()).thenReturn(asyncCache);
		when(asyncCache.get(any(), any(Class.class))).thenReturn(CompletableFuture.failedFuture(down));
		when(asyncCache.put(any(), any())).thenReturn(CompletableFuture.failedFuture(down));
		when(asyncCache.invalidate(any())).thenReturn(CompletableFuture.failedFuture(down));
		return failing;
	}

	/**
	 * Drives the decorator end to end over {@value #STORED} offerings, every other one admitted: with the memo a deep
	 * sequential walk costs one delegate call per page and is not capped by {@code max-scan}.
	 */
	@Nested
	class SequentialWalk {

		private static final int STORED = 10_000;
		private static final int ADMITTED_EVERY = 2;
		private static final int LIMIT = 100;
		private static final int OVERFETCH_FACTOR = 2;
		private static final int MAX_WINDOW = 1000;
		private static final int MAX_SCAN = 1000;
		private static final int PAGES = STORED / ADMITTED_EVERY / LIMIT;
		/** A resumed page reads its boundary plus one window of {@code limit × overfetch-factor}. */
		private static final int MEMOISED_PAGE_READS = LIMIT * OVERFETCH_FACTOR + 1;
		private static final int MAX_WALK_READS = PAGES * MEMOISED_PAGE_READS;
		/** Page p ends at storage index {@code 200p + 198}, so a scan from offset 0 reaches it within max-scan up to 4. */
		private static final int LAST_PAGE_IN_REACH = 4;
		private static final int EARLY_WRITE_AFTER_PAGE = 2;
		private static final int LATE_WRITE_AFTER_PAGE = 25;
		private static final String ALLOWED_UID = "urn:policy:allowed";
		private static final String DENIED_UID = "urn:policy:denied";
		private static final String ID_PREFIX = "urn:ngsi-ld:product-offering:";
		private static final String PATH = "/productOffering";
		private static final EntityQuery LISTED = new EntityQuery(Offering.class, null, List.of());
		private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(30);

		private final List<Offering> stored = IntStream.range(0, STORED)
				.mapToObj(index -> new Offering(ID_PREFIX + index)).toList();
		private final List<Offering> admitted = IntStream.range(0, STORED).filter(SequentialWalk::admittedAt)
				.mapToObj(stored::get).toList();
		/** The storage offset and size of every delegate call, in order. */
		private final List<List<Integer>> fetches = new ArrayList<>();
		private EntityRepository delegate;
		private PolicyEnforcingEntityRepository repository;

		@BeforeEach
		void setUpDecorator() {
			properties.setOverfetchFactor(OVERFETCH_FACTOR);
			properties.setMaxWindow(MAX_WINDOW);
			properties.setMaxScan(MAX_SCAN);
			properties.setTotalCount(TotalCount.OMIT);
			delegate = mock(EntityRepository.class);
			when(delegate.findEntities(any(), any(), eq(Offering.class), any(), any(), any()))
					.thenAnswer(invocation -> serve(invocation.getArgument(0), invocation.getArgument(1)));
			when(delegate.updateDomainEntity(anyString(), any())).thenReturn(Mono.empty());
			PolicyCarriers carriers = mock(PolicyCarriers.class);
			when(carriers.isGoverned(Offering.class)).thenReturn(true);
			when(carriers.idOf(any())).thenAnswer(invocation -> new PolicyCarriers.ListedId(
					URI.create(invocation.getArgument(0, Offering.class).id()), null));
			PolicyResolver resolver = mock(PolicyResolver.class);
			when(resolver.resolveListed(any(), any(), eq(PolicyScope.CATALOG))).thenAnswer(invocation -> Mono.just(
					new ResolvedPolicies(Map.of(admitted(invocation.getArgument(0)) ? ALLOWED_UID : DENIED_UID,
							Map.of()), List.of())));
			DecisionCache decisions = mock(DecisionCache.class);
			when(decisions.decide(anyString(), any(), anyString(), anyString(), any(), any()))
					.thenAnswer(invocation -> Mono.just(AccessDecision.policy(
							ALLOWED_UID.equals(invocation.getArgument(0)), "verdict", invocation.getArgument(0))));
			PolicyResourceViews views = mock(PolicyResourceViews.class);
			when(views.find(Offering.class)).thenReturn(Optional.of(
					new PolicyEnforcingEntityRepositoryTest.OfferingView()));
			repository = new PolicyEnforcingEntityRepository(delegate, carriers, resolver,
					new PolicyDecider(decisions, properties), TestCaches.compositionCache(new HashMap<>()), properties,
					new PolicyResourceRenderer(JsonMapper.createDefault(), views), request -> null,
					new RecordingAuditPublisher(properties), memo);
		}

		private static boolean admittedAt(int index) {
			return index % ADMITTED_EVERY == 0;
		}

		private static boolean admitted(Offering offering) {
			return admittedAt(Integer.parseInt(offering.id().substring(ID_PREFIX.length())));
		}

		private Mono<PagedResult<Offering>> serve(int offset, int size) {
			fetches.add(List.of(offset, size));
			int from = Math.min(offset, STORED);
			return Mono.just(new PagedResult<>(stored.subList(from, Math.min(from + size, STORED)), offset, size,
					STORED));
		}

		private Mono<PagedResult<Offering>> list(int page) {
			HttpRequest<Object> request = HttpRequest.GET(PATH).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR,
					subject);
			return ServerRequestContext.with(request, (Supplier<Mono<PagedResult<Offering>>>) () -> repository
					.findEntities(page * LIMIT, LIMIT, Offering.class, LISTED, null, null));
		}

		/** Serves {@code page}, asserts it equals the page of a fresh walk, and returns its delegate calls. */
		private List<List<Integer>> served(int page) {
			int before = fetches.size();
			assertEquals(admitted.subList(page * LIMIT, (page + 1) * LIMIT),
					list(page).block(BLOCK_TIMEOUT).items(), "page " + page);
			return List.copyOf(fetches.subList(before, fetches.size()));
		}

		private void walk(int fromPage, int toPage) {
			for (int page = fromPage; page < toPage; page++) {
				served(page);
			}
		}

		private void governedWrite() {
			Offering written = stored.getFirst();
			repository.updateDomainEntity(written.id(), written).block(BLOCK_TIMEOUT);
		}

		private void failsPastMaxScan(int page) {
			StepVerifier.create(list(page)).expectError(ScanBudgetExhaustedException.class).verify(BLOCK_TIMEOUT);
		}

		@Test
		void everyPageCostsOneDelegateCall() {
			walk(0, PAGES);

			assertEquals(PAGES, fetches.size(), "One delegate call per page.");
			int read = fetches.stream().mapToInt(List::getLast).sum();
			assertTrue(read <= MAX_WALK_READS, "Read " + read + ", more than one window per page.");
		}

		@Test
		void withoutTheMemoTheWalkStopsPastMaxScan() {
			properties.getCursorMemo().setEnabled(false);

			walk(0, LAST_PAGE_IN_REACH + 1);

			failsPastMaxScan(LAST_PAGE_IN_REACH + 1);
		}

		@Test
		void aWriteWithinReachRescansOnce() {
			walk(0, EARLY_WRITE_AFTER_PAGE + 1);
			governedWrite();

			List<Integer> rescanning = new ArrayList<>();
			for (int page = EARLY_WRITE_AFTER_PAGE + 1; page < PAGES; page++) {
				if (served(page).getFirst().getFirst() == 0) {
					rescanning.add(page);
				}
			}

			assertEquals(List.of(EARLY_WRITE_AFTER_PAGE + 1), rescanning);
		}

		@Test
		void aWritePastReachResetsTheWalkToOffsetZero() {
			walk(0, LATE_WRITE_AFTER_PAGE + 1);
			governedWrite();

			failsPastMaxScan(LATE_WRITE_AFTER_PAGE + 1);

			walk(0, PAGES);
		}
	}
}
