package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.accesspolicy.PageRefill.Continuation;
import org.fiware.tmforum.accesspolicy.PageRefill.ExactDegrade;
import org.fiware.tmforum.accesspolicy.PageRefill.RefillBounds;
import org.fiware.tmforum.accesspolicy.PageRefill.RefillResult;
import org.fiware.tmforum.accesspolicy.PageRefill.Resume;
import org.fiware.tmforum.storage.PagedResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the refill arithmetic against an in-memory collection whose items are their own storage index.
 */
class PageRefillTest {

	private static final int COLLECTION_SIZE = 50;
	private static final int SMALL_LIMIT = 7;
	private static final int LIMIT_ABOVE_COLLECTION = COLLECTION_SIZE + 10;
	private static final int SMALL_MAX_WINDOW = 16;
	private static final int DEFAULT_MAX_WINDOW = 1000;
	private static final int UNBOUNDED_SCAN = 1_000_000;
	private static final int FACTOR_ONE = 1;
	private static final int FACTOR_TWO = 2;
	private static final int FACTOR_THREE = 3;
	private static final int FACTOR_FOUR = 4;
	private static final int BUDGET = 20;
	private static final int SMALL_SCAN = 50;
	private static final int LARGE_COLLECTION = 100;
	private static final int KEEP_EVERY = 10;
	private static final int HIDE_EVERY = 3;
	private static final int SHORT_BY = 1;
	private static final int SHIFT_LIMIT = 5;
	private static final int FIRST_CALL = 1;
	private static final int GROWS_ON_CALL = 3;
	private static final Duration DECISION_DELAY_STEP = Duration.ofMillis(10);
	private static final Duration VIRTUAL_HORIZON = Duration.ofHours(1);
	private static final Duration LOOP_GUARD = Duration.ofSeconds(10);
	private static final Consumer<ExactDegrade> NO_DEGRADE = reason -> { };
	private static final String ID_PREFIX = "urn:item:";
	private static final int RESUME_AT = 500;
	private static final int DEEP_COLLECTION = 3000;
	private static final int RESUME_LIMIT = 10;
	private static final int WIDE_LIMIT = 250;
	private static final int WIDE_LIMIT_ABOVE_SMALL_WINDOW = 30;
	private static final int TINY_MAX_WINDOW = 10;

	/** Which items of a collection of a given size the PDP denies. */
	enum Hiding {
		NONE, EVERY_THIRD, LEADING_HALF, TRAILING_HALF, SPARSE, ALL;

		boolean hides(int item, int size) {
			return switch (this) {
				case NONE -> false;
				case EVERY_THIRD -> item % HIDE_EVERY == 0;
				case LEADING_HALF -> item < size / 2;
				case TRAILING_HALF -> item >= size / 2;
				case SPARSE -> item % KEEP_EVERY != 0;
				case ALL -> true;
			};
		}
	}

	/** Where a page starts, relative to the permitted count. */
	enum Start {
		ZERO, MID, LAST_PAGE, AT_END, PAST_END;

		int offset(int permitted, int limit) {
			return switch (this) {
				case ZERO -> 0;
				case MID -> permitted / 2;
				case LAST_PAGE -> Math.max(permitted - limit, 0);
				case AT_END -> permitted;
				case PAST_END -> permitted + limit;
			};
		}
	}

	/** An in-memory collection 0..size-1 that records every fetch and decision; it reports its size as the total. */
	private static final class Storage {

		private final int size;
		private final Hiding hiding;
		/** The total reported by each fetch, numbered from {@link #FIRST_CALL}. */
		private IntFunction<Integer> reported;
		private final List<Integer> offsets = new ArrayList<>();
		private final List<Integer> windows = new ArrayList<>();
		private final List<Integer> returned = new ArrayList<>();
		private final List<Integer> decided = Collections.synchronizedList(new ArrayList<>());
		private final List<Integer> verified = new ArrayList<>();
		/** Items that {@link #verify} denies although {@link #hiding} permits them, e.g. a policy changed since. */
		private final List<Integer> revoked = new ArrayList<>();
		private final List<ExactDegrade> degradations = new ArrayList<>();
		private int shortOnCall;
		private IntFunction<Duration> decisionDelay;

		private Storage(int size, Hiding hiding) {
			this.size = size;
			this.hiding = hiding;
			this.reported = call -> size;
		}

		/** Reports {@code total} on every page instead of the size, e.g. null or a stale count. */
		private Storage reporting(Integer total) {
			return reportingByCall(call -> total);
		}

		private Storage reportingByCall(IntFunction<Integer> totalOnCall) {
			this.reported = totalOnCall;
			return this;
		}

		private Storage shortOnCall(int call) {
			this.shortOnCall = call;
			return this;
		}

		private Storage decisionDelay(IntFunction<Duration> delay) {
			this.decisionDelay = delay;
			return this;
		}

		private Mono<PagedResult<Integer>> fetch(int storageOffset, int window) {
			offsets.add(storageOffset);
			windows.add(window);
			int delivered = windows.size() == shortOnCall ? window - SHORT_BY : window;
			int from = Math.min(storageOffset, size);
			int to = (int) Math.min((long) from + delivered, size);
			returned.add(to - from);
			return Mono.just(new PagedResult<>(range(from, to), storageOffset, window,
					reported.apply(windows.size())));
		}

		private Mono<Boolean> admit(Integer item) {
			decided.add(item);
			Mono<Boolean> decision = Mono.just(!hiding.hides(item, size));
			return decisionDelay == null ? decision : decision.delayElement(decisionDelay.apply(item));
		}

		private Mono<Boolean> verify(Integer item) {
			verified.add(item);
			return Mono.just(!hiding.hides(item, size) && !revoked.contains(item));
		}

		private Storage revoking(int item) {
			revoked.add(item);
			return this;
		}

		private Mono<RefillResult<Integer>> refill(int offset, int limit, RefillBounds bounds, TotalCount totalCount,
				Optional<Resume> resume) {
			return PageRefill.fill(offset, limit, bounds, totalCount, this::fetch, this::admit, degradations::add,
					resume, item -> Optional.of(id(item)), this::verify);
		}

		/** Every fetch starts where the previous one's items ended, beginning at {@code start}. */
		private void assertContiguousFrom(int start) {
			int expected = start;
			for (int call = 0; call < offsets.size(); call++) {
				assertEquals(expected, offsets.get(call), "storage offset of fetch " + call);
				expected += returned.get(call);
			}
		}

		private List<Integer> permitted() {
			return IntStream.range(0, size).filter(item -> !hiding.hides(item, size)).boxed().toList();
		}

		private Mono<PagedResult<Integer>> fill(int offset, int limit, RefillBounds bounds) {
			return fill(offset, limit, bounds, TotalCount.OMIT);
		}

		private Mono<PagedResult<Integer>> fill(int offset, int limit, RefillBounds bounds, TotalCount totalCount) {
			return PageRefill.fill(offset, limit, bounds, totalCount, this::fetch, this::admit,
					degradations::add);
		}

		private PagedResult<Integer> page(int offset, int limit, RefillBounds bounds) {
			return page(offset, limit, bounds, TotalCount.OMIT);
		}

		private PagedResult<Integer> page(int offset, int limit, RefillBounds bounds, TotalCount totalCount) {
			return fill(offset, limit, bounds, totalCount).block();
		}

		private void assertDecidedAtMostOnce() {
			assertEquals(new HashSet<>(decided).size(), decided.size(), "an item was decided twice");
		}

		/** Every fetch starts where the previous one's items ended, so no entity is skipped or read twice. */
		private void assertContiguous() {
			int expected = 0;
			for (int call = 0; call < offsets.size(); call++) {
				assertEquals(expected, offsets.get(call), "storage offset of fetch " + call);
				expected += returned.get(call);
			}
		}
	}

	private static String id(int item) {
		return ID_PREFIX + item;
	}

	private static Resume resumeOf(Continuation continuation) {
		return new Resume(continuation.filteredOffset(), continuation.storageOffset(), continuation.boundaryId());
	}

	/** The continuation of the page at {@code offset}: present only when the page is full. */
	private static Optional<Continuation> expectedContinuation(List<Integer> permitted, int offset, int limit) {
		if (permitted.size() - offset < limit) {
			return Optional.empty();
		}
		int last = permitted.get(offset + limit - 1);
		return Optional.of(new Continuation(offset + limit, last + 1, id(last)));
	}

	private static List<Integer> range(int from, int to) {
		return IntStream.range(from, to).boxed().toList();
	}

	private static List<Integer> expectedPage(List<Integer> permitted, int offset, int limit) {
		int from = Math.min(offset, permitted.size());
		return permitted.subList(from, (int) Math.min((long) from + limit, permitted.size()));
	}

	static Stream<Arguments> pages() {
		return Stream.of(Hiding.values()).flatMap(hiding -> Stream.of(Start.values()).flatMap(start ->
				Stream.of(1, SMALL_LIMIT, LIMIT_ABOVE_COLLECTION).flatMap(limit ->
						Stream.of(FACTOR_ONE, FACTOR_FOUR).map(factor -> Arguments.of(hiding, start, limit, factor)))));
	}

	@ParameterizedTest(name = "{0}, start {1}, limit {2}, factor {3}")
	@MethodSource("pages")
	void pageIsTheWindowOfThePermittedSubsequence(Hiding hiding, Start start, int limit, int factor) {
		Storage storage = new Storage(COLLECTION_SIZE, hiding);
		List<Integer> permitted = storage.permitted();
		int offset = start.offset(permitted.size(), limit);

		PagedResult<Integer> page = storage.page(offset, limit,
				new RefillBounds(factor, SMALL_MAX_WINDOW, UNBOUNDED_SCAN));

		List<Integer> expected = expectedPage(permitted, offset, limit);
		assertEquals(expected, page.items());
		if (permitted.size() - offset >= limit) {
			assertEquals(limit, page.items().size(), "a full page while permitted items remain");
		}
		assertEquals(offset, page.offset());
		assertEquals(limit, page.limit());
		assertNull(page.totalCount(), "omit must not leak the hidden set");
		storage.assertContiguous();
		assertWindowsSized(storage.windows, limit, SMALL_MAX_WINDOW);
	}

	@ParameterizedTest(name = "{0}, start {1}, limit {2}, factor {3}")
	@MethodSource("pages")
	void exactTotalIsThePermittedCount(Hiding hiding, Start start, int limit, int factor) {
		Storage storage = new Storage(COLLECTION_SIZE, hiding);
		List<Integer> permitted = storage.permitted();
		int offset = start.offset(permitted.size(), limit);

		PagedResult<Integer> page = storage.page(offset, limit,
				new RefillBounds(factor, SMALL_MAX_WINDOW, UNBOUNDED_SCAN), TotalCount.EXACT);

		assertEquals(expectedPage(permitted, offset, limit), page.items());
		assertEquals(permitted.size(), page.totalCount());
		storage.assertContiguous();
		storage.assertDecidedAtMostOnce();
	}

	static Stream<Arguments> upstreamTotals() {
		return Stream.of(Hiding.NONE, Hiding.EVERY_THIRD, Hiding.ALL).flatMap(hiding ->
				Stream.of(COLLECTION_SIZE, null).map(reported -> Arguments.of(hiding, reported)));
	}

	@ParameterizedTest(name = "{0}, reported {1}")
	@MethodSource("upstreamTotals")
	void upstreamTotalIsTheUnfilteredTotal(Hiding hiding, Integer reported) {
		RefillBounds bounds = new RefillBounds(FACTOR_ONE, SMALL_MAX_WINDOW, UNBOUNDED_SCAN);
		Storage omitted = new Storage(COLLECTION_SIZE, hiding).reporting(reported);
		Storage upstream = new Storage(COLLECTION_SIZE, hiding).reporting(reported);

		PagedResult<Integer> omittedPage = omitted.page(0, SMALL_LIMIT, bounds, TotalCount.OMIT);
		PagedResult<Integer> page = upstream.page(0, SMALL_LIMIT, bounds, TotalCount.UPSTREAM);

		assertEquals(reported, page.totalCount());
		assertEquals(omittedPage.items(), page.items());
		assertEquals(omitted.windows, upstream.windows, "upstream reads no more than omit");
		assertEquals(omitted.decided.size(), upstream.decided.size(), "upstream decides no more than omit");
	}

	/** An exact refill with its hand-derived fetch windows and total; a null total means the count degraded. */
	record ExactCase(String name, int size, Integer reported, Hiding hiding, int offset, int limit, int factor,
			int maxWindow, int maxScan, List<Integer> windows, Integer total) {

		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<ExactCase> exactCounts() {
		return Stream.of(
				// remaining 15 × 4 reads all 30: skipped 10, collected 5, admitted beyond the page 5
				new ExactCase("page filled and collection exhausted in one window", 30, 30, Hiding.EVERY_THIRD, 10,
						5, FACTOR_FOUR, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN, List.of(60), 20),
				new ExactCase("counting reads max-window windows", COLLECTION_SIZE, COLLECTION_SIZE, Hiding.NONE, 0,
						5, FACTOR_ONE, SMALL_MAX_WINDOW, UNBOUNDED_SCAN, List.of(5, 16, 16, 16), COLLECTION_SIZE),
				new ExactCase("offset past the permitted count", 30, 30, Hiding.EVERY_THIRD, 25, 5, FACTOR_ONE,
						DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN, List.of(30, 10), 20),
				// 13 of 0..19 permitted; the counting window spends the budget, and the empty probe confirms the end
				new ExactCase("u == maxScan", BUDGET, BUDGET, Hiding.EVERY_THIRD, 0, 5, FACTOR_ONE,
						DEFAULT_MAX_WINDOW, BUDGET, List.of(5, 5, 10, PageRefill.PROBE_WINDOW), 13),
				// a stale total: the collection grew past the budget while counting
				new ExactCase("budget spent while counting, probe finds more", LARGE_COLLECTION, BUDGET, Hiding.NONE,
						0, 5, FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET, List.of(5, 15, PageRefill.PROBE_WINDOW), null),
				new ExactCase("u > maxScan", LARGE_COLLECTION, LARGE_COLLECTION, Hiding.EVERY_THIRD, 0, 5,
						FACTOR_ONE, DEFAULT_MAX_WINDOW, SMALL_SCAN, List.of(5, 5), null),
				new ExactCase("u == maxScan + 1", BUDGET + 1, BUDGET + 1, Hiding.EVERY_THIRD, 0, 5, FACTOR_ONE,
						DEFAULT_MAX_WINDOW, BUDGET, List.of(5, 5), null),
				new ExactCase("u == null", COLLECTION_SIZE, null, Hiding.EVERY_THIRD, 0, 5, FACTOR_ONE,
						DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN, List.of(5, 5), null));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("exactCounts")
	void exactCountsWithinTheBudget(ExactCase exactCase) {
		RefillBounds bounds = new RefillBounds(exactCase.factor(), exactCase.maxWindow(), exactCase.maxScan());
		Storage storage = new Storage(exactCase.size(), exactCase.hiding()).reporting(exactCase.reported());

		PagedResult<Integer> page = storage.page(exactCase.offset(), exactCase.limit(), bounds, TotalCount.EXACT);

		assertEquals(exactCase.total(), page.totalCount());
		assertEquals(expectedDegrades(exactCase), storage.degradations,
				"degrades once iff a reported total could not be matched");
		assertEquals(exactCase.windows(), storage.windows);
		assertEquals(expectedPage(storage.permitted(), exactCase.offset(), exactCase.limit()), page.items());
		storage.assertContiguous();
		storage.assertDecidedAtMostOnce();
	}

	/** A total within the budget that still degrades can only mean the collection grew while it was counted. */
	private static List<ExactDegrade> expectedDegrades(ExactCase exactCase) {
		if (exactCase.total() != null || exactCase.reported() == null) {
			return List.of();
		}
		return List.of(exactCase.reported() > exactCase.maxScan() ? ExactDegrade.OVER_BUDGET
				: ExactDegrade.OUTGREW_BUDGET);
	}

	static Stream<ExactCase> degradedCounts() {
		return exactCounts().filter(exactCase -> exactCase.reported() == null
				|| exactCase.reported() > exactCase.maxScan());
	}

	/** An exact refill of {@link #COLLECTION_SIZE} items, all permitted, whose reported total changes per fetch. */
	record ShiftingCase(String name, IntFunction<Integer> totalOnCall, List<Integer> windows, Integer total) {

		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<ShiftingCase> shiftingTotals() {
		return Stream.of(
				// fetch 3 reports u > maxScan: that window stops at the full page and ends the refill
				new ShiftingCase("total rises above maxScan while counting",
						call -> call < GROWS_ON_CALL ? COLLECTION_SIZE : LARGE_COLLECTION, List.of(5, 16, 16), null),
				// the latest non-null total stays within the budget, so counting reaches the budget and the probe
				new ShiftingCase("total missing after the first page",
						call -> call == FIRST_CALL ? COLLECTION_SIZE : null,
						List.of(5, 16, 16, 13, PageRefill.PROBE_WINDOW), COLLECTION_SIZE));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("shiftingTotals")
	void exactFollowsTheLatestReportedTotal(ShiftingCase shiftingCase) {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE).reportingByCall(shiftingCase.totalOnCall());

		PagedResult<Integer> page = storage.page(0, SHIFT_LIMIT,
				new RefillBounds(FACTOR_ONE, SMALL_MAX_WINDOW, SMALL_SCAN), TotalCount.EXACT);

		assertEquals(shiftingCase.total(), page.totalCount());
		assertEquals(shiftingCase.total() == null ? List.of(ExactDegrade.OVER_BUDGET) : List.of(),
				storage.degradations);
		assertEquals(shiftingCase.windows(), storage.windows);
		assertEquals(range(0, SHIFT_LIMIT), page.items());
		storage.assertContiguous();
		storage.assertDecidedAtMostOnce();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("degradedCounts")
	void degradedExactReadsAndDecidesLikeOmit(ExactCase exactCase) {
		RefillBounds bounds = new RefillBounds(exactCase.factor(), exactCase.maxWindow(), exactCase.maxScan());
		Storage omitted = new Storage(exactCase.size(), exactCase.hiding()).reporting(exactCase.reported());
		Storage exact = new Storage(exactCase.size(), exactCase.hiding()).reporting(exactCase.reported());

		PagedResult<Integer> omittedPage = omitted.page(exactCase.offset(), exactCase.limit(), bounds,
				TotalCount.OMIT);
		PagedResult<Integer> page = exact.page(exactCase.offset(), exactCase.limit(), bounds, TotalCount.EXACT);

		assertNull(page.totalCount());
		assertEquals(omittedPage.items(), page.items());
		assertEquals(omitted.windows, exact.windows);
		assertEquals(omitted.decided.size(), exact.decided.size());
	}

	private static void assertWindowsSized(List<Integer> windows, int limit, int maxWindow) {
		for (int call = 0; call < windows.size(); call++) {
			int window = windows.get(call);
			if (limit > maxWindow) {
				assertEquals(limit, window, "a limit above max-window is sent unchanged");
			} else {
				assertTrue(window <= maxWindow, "window " + window + " above max-window");
			}
			assertTrue(window >= limit, "window " + window + " below the limit");
			if (call > 0) {
				assertTrue(window <= windows.get(call - 1), "windows must shrink with the remaining work");
			}
		}
	}

	static Stream<Arguments> paging() {
		return Stream.of(Hiding.values()).flatMap(hiding -> Stream.of(1, SMALL_LIMIT, LIMIT_ABOVE_COLLECTION)
				.flatMap(limit -> Stream.of(FACTOR_ONE, FACTOR_FOUR).map(factor -> Arguments.of(hiding, limit, factor))));
	}

	@ParameterizedTest(name = "{0}, limit {1}, factor {2}")
	@MethodSource("paging")
	void consecutivePagesPartitionThePermittedSet(Hiding hiding, int limit, int factor) {
		RefillBounds bounds = new RefillBounds(factor, SMALL_MAX_WINDOW, UNBOUNDED_SCAN);
		List<Integer> union = new ArrayList<>();
		List<Integer> items;
		int offset = 0;
		do {
			items = new Storage(COLLECTION_SIZE, hiding).page(offset, limit, bounds).items();
			union.addAll(items);
			offset += limit;
		} while (items.size() == limit);

		assertEquals(union.size(), new HashSet<>(union).size(), "pages overlap");
		assertEquals(new Storage(COLLECTION_SIZE, hiding).permitted(), union);
	}

	static Stream<Arguments> shortPages() {
		return Stream.of(Hiding.EVERY_THIRD, Hiding.LEADING_HALF, Hiding.ALL).flatMap(hiding ->
				Stream.of(1, 2).map(call -> Arguments.of(hiding, call)));
	}

	@ParameterizedTest(name = "{0}, short on fetch {1}")
	@MethodSource("shortPages")
	void shortDelegatePageEndsTheRefill(Hiding hiding, int shortOnCall) {
		Storage storage = new Storage(COLLECTION_SIZE, hiding).shortOnCall(shortOnCall);

		PagedResult<Integer> page = storage.page(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN));

		assertEquals(shortOnCall, storage.windows.size(), "no fetch after a short page");
		int read = storage.returned.stream().mapToInt(Integer::intValue).sum();
		assertTrue(read < COLLECTION_SIZE, "the collection continues past the short page");
		List<Integer> admittedInRead = storage.permitted().stream().filter(item -> item < read).toList();
		assertEquals(expectedPage(admittedInRead, 0, SMALL_LIMIT), page.items());
	}

	/** One refill with its hand-derived fetch windows. */
	record FetchCase(String name, int size, Hiding hiding, int offset, int limit, int factor, int maxWindow,
			List<Integer> windows) {

		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<FetchCase> fetchCounts() {
		return Stream.of(
				// remaining 5010 × 4 saturates max-window until the offset is skipped; limit × factor alone needs 126
				new FetchCase("deep offset", 6000, Hiding.NONE, 5000, 10, FACTOR_FOUR, DEFAULT_MAX_WINDOW,
						List.of(1000, 1000, 1000, 1000, 1000, 40)),
				// remaining 5,4,3,2,2,1,1 × 2, never below the limit
				new FetchCase("sparse", 100, Hiding.SPARSE, 0, 5, FACTOR_TWO, DEFAULT_MAX_WINDOW,
						List.of(10, 8, 6, 5, 5, 5, 5)),
				new FetchCase("hidden leading block", 100, Hiding.LEADING_HALF, 5, 5, FACTOR_TWO, DEFAULT_MAX_WINDOW,
						List.of(20, 20, 20)),
				new FetchCase("all hidden", 30, Hiding.ALL, 0, 10,
						FACTOR_FOUR, DEFAULT_MAX_WINDOW, List.of(40)),
				new FetchCase("page ends exactly at the end", 40, Hiding.NONE, 30, 10, FACTOR_ONE, DEFAULT_MAX_WINDOW,
						List.of(40)),
				new FetchCase("offset at the end", 40, Hiding.NONE, 40, 10, FACTOR_ONE, DEFAULT_MAX_WINDOW,
						List.of(50)),
				new FetchCase("limit above max-window", 100, Hiding.NONE, 0, 30, FACTOR_FOUR, 10, List.of(30)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("fetchCounts")
	void fetchesExactlyTheDerivedWindows(FetchCase fetchCase) {
		Storage storage = new Storage(fetchCase.size(), fetchCase.hiding());

		PagedResult<Integer> page = storage.page(fetchCase.offset(), fetchCase.limit(),
				new RefillBounds(fetchCase.factor(), fetchCase.maxWindow(), UNBOUNDED_SCAN));

		assertEquals(fetchCase.windows(), storage.windows);
		assertEquals(expectedPage(storage.permitted(), fetchCase.offset(), fetchCase.limit()), page.items());
		storage.assertContiguous();
	}

	/** One refill against a scan budget of {@link #BUDGET}; a null page means the refill must fail. */
	record BudgetCase(String name, int size, Hiding hiding, int offset, int limit, int factor, List<Integer> windows,
			boolean probed, List<Integer> page) {

		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<BudgetCase> budgets() {
		return Stream.of(
				new BudgetCase("probe finds an entity, all permitted", BUDGET + 1, Hiding.NONE, BUDGET, 5,
						FACTOR_ONE, List.of(BUDGET, PageRefill.PROBE_WINDOW), true, null),
				new BudgetCase("probe finds an entity, all hidden", BUDGET + 1, Hiding.ALL, 0, 5, FACTOR_ONE,
						List.of(5, 5, 5, 5, PageRefill.PROBE_WINDOW), true, null),
				new BudgetCase("last regular window clamped", 100, Hiding.ALL, 0, 5, FACTOR_THREE,
						List.of(15, 5, PageRefill.PROBE_WINDOW), true, null),
				new BudgetCase("limit above the budget is clamped to it", 100, Hiding.NONE, 0, BUDGET + 10,
						FACTOR_ONE, List.of(BUDGET, PageRefill.PROBE_WINDOW), true, null),
				new BudgetCase("limit above the budget, collection ends within it", BUDGET - 5, Hiding.NONE, 0,
						BUDGET + 10, FACTOR_ONE, List.of(BUDGET), false, range(0, BUDGET - 5)),
				new BudgetCase("probe empty, offset past the permitted count", BUDGET, Hiding.NONE, BUDGET + 5, 5,
						FACTOR_ONE, List.of(BUDGET, PageRefill.PROBE_WINDOW), true, List.of()),
				new BudgetCase("probe empty, offset inside", BUDGET, Hiding.NONE, BUDGET - 2, 5, FACTOR_ONE,
						List.of(BUDGET, PageRefill.PROBE_WINDOW), true, List.of(BUDGET - 2, BUDGET - 1)),
				new BudgetCase("budget spent exactly as the limit is reached", 30, Hiding.NONE, BUDGET - 5, 5,
						FACTOR_ONE, List.of(BUDGET), false, range(BUDGET - 5, BUDGET)),
				new BudgetCase("budget clamps a short last page", BUDGET - 2, Hiding.ALL, 0, 5, FACTOR_THREE,
						List.of(15, 5), false, List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("budgets")
	void scanBudgetBoundsTheRefill(BudgetCase budgetCase) {
		Storage storage = new Storage(budgetCase.size(), budgetCase.hiding());
		Mono<PagedResult<Integer>> refill = storage.fill(budgetCase.offset(), budgetCase.limit(),
				new RefillBounds(budgetCase.factor(), DEFAULT_MAX_WINDOW, BUDGET));

		if (budgetCase.page() == null) {
			StepVerifier.create(refill)
					.expectErrorSatisfies(error -> {
						ScanBudgetExhaustedException exhausted = (ScanBudgetExhaustedException) error;
						assertEquals(budgetCase.offset(), exhausted.offset());
						assertEquals(budgetCase.limit(), exhausted.limit());
						assertEquals(BUDGET, exhausted.budget());
					})
					.verify();
		} else {
			StepVerifier.create(refill)
					.assertNext(page -> assertEquals(budgetCase.page(), page.items()))
					.verifyComplete();
		}

		assertEquals(budgetCase.windows(), storage.windows);
		int requested = storage.windows.stream().mapToInt(Integer::intValue).sum();
		assertTrue(requested <= BUDGET + PageRefill.PROBE_WINDOW);
		if (budgetCase.probed()) {
			int probedOffset = storage.offsets.getLast();
			assertFalse(storage.decided.contains(probedOffset), "the probed entity must not be decided");
		}
	}

	static Stream<Arguments> unfillablePages() {
		return budgets().filter(budgetCase -> budgetCase.page() == null).flatMap(budgetCase ->
				Stream.of(TotalCount.values()).map(totalCount -> Arguments.of(budgetCase, totalCount)));
	}

	@ParameterizedTest(name = "{0}, {1}")
	@MethodSource("unfillablePages")
	void onlyAnUnfillablePageExhaustsTheBudget(BudgetCase budgetCase, TotalCount totalCount) {
		// a stale total within the budget keeps exact counting, so only the unfilled page can raise
		Storage storage = new Storage(budgetCase.size(), budgetCase.hiding()).reporting(BUDGET);

		StepVerifier.create(storage.fill(budgetCase.offset(), budgetCase.limit(),
						new RefillBounds(budgetCase.factor(), DEFAULT_MAX_WINDOW, BUDGET), totalCount))
				.expectError(ScanBudgetExhaustedException.class)
				.verify();
		assertEquals(budgetCase.windows(), storage.windows);
	}

	static Stream<Arguments> outOfOrderDecisions() {
		return Stream.of(Hiding.NONE, Hiding.EVERY_THIRD).flatMap(hiding ->
				Stream.of(1, SMALL_LIMIT).map(limit -> Arguments.of(hiding, limit)));
	}

	@ParameterizedTest(name = "{0}, limit {1}")
	@MethodSource("outOfOrderDecisions")
	void decisionsCompletingOutOfOrderKeepStorageOrder(Hiding hiding, int limit) {
		// later items decide sooner, so completion order is the reverse of storage order
		Storage storage = new Storage(COLLECTION_SIZE, hiding)
				.decisionDelay(item -> DECISION_DELAY_STEP.multipliedBy(COLLECTION_SIZE - item));
		List<Integer> expected = expectedPage(storage.permitted(), 0, limit);

		StepVerifier.withVirtualTime(() -> storage.fill(0, limit,
						new RefillBounds(FACTOR_FOUR, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN)))
				.thenAwait(VIRTUAL_HORIZON)
				.assertNext(page -> assertEquals(expected, page.items()))
				.verifyComplete();

		int lastAdmitted = expected.getLast();
		long decidedAfter = storage.decided.stream().filter(item -> item > lastAdmitted).count();
		assertTrue(decidedAfter <= PageRefill.DECISION_CONCURRENCY - 1,
				decidedAfter + " decisions after the limit-th admitted item");
	}

	static Stream<Arguments> extremes() {
		return Stream.of(TotalCount.values()).flatMap(totalCount -> Stream.of(
				Arguments.of(Integer.MAX_VALUE, Integer.MAX_VALUE, List.of(), totalCount),
				Arguments.of(Integer.MAX_VALUE, 1, List.of(), totalCount),
				Arguments.of(0, Integer.MAX_VALUE, range(0, COLLECTION_SIZE), totalCount),
				Arguments.of(1, Integer.MAX_VALUE, range(1, COLLECTION_SIZE), totalCount)));
	}

	@ParameterizedTest(name = "offset {0}, limit {1}, {3}")
	@MethodSource("extremes")
	void extremeValuesNeitherOverflowNorLoop(int offset, int limit, List<Integer> expected, TotalCount totalCount) {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		RefillBounds bounds = new RefillBounds(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);

		PagedResult<Integer> page = assertTimeoutPreemptively(LOOP_GUARD,
				() -> storage.page(offset, limit, bounds, totalCount));

		assertEquals(expected, page.items());
		assertEquals(List.of(Integer.MAX_VALUE), storage.windows);
		assertEquals(totalCount == TotalCount.OMIT ? null : COLLECTION_SIZE, page.totalCount());
	}

	enum Bound {
		OVERFETCH_FACTOR, MAX_WINDOW, MAX_SCAN;

		RefillBounds with(int value) {
			return switch (this) {
				case OVERFETCH_FACTOR -> new RefillBounds(value, DEFAULT_MAX_WINDOW, BUDGET);
				case MAX_WINDOW -> new RefillBounds(FACTOR_ONE, value, BUDGET);
				case MAX_SCAN -> new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, value);
			};
		}
	}

	static Stream<Arguments> invalidBounds() {
		return Stream.of(Bound.values()).flatMap(bound ->
				Stream.of(RefillBounds.MIN_BOUND - 1, -1, Integer.MIN_VALUE).map(value -> Arguments.of(bound, value)));
	}

	@ParameterizedTest(name = "{0} = {1}")
	@MethodSource("invalidBounds")
	void boundsBelowOneAreRejected(Bound bound, int value) {
		assertThrows(IllegalArgumentException.class, () -> bound.with(value));
	}

	@ParameterizedTest(name = "{0} = 1 is accepted")
	@EnumSource(Bound.class)
	void boundOfOneIsAccepted(Bound bound) {
		bound.with(RefillBounds.MIN_BOUND);
	}

	static Stream<Arguments> invalidPages() {
		return Stream.of(Arguments.of(-1, SMALL_LIMIT), Arguments.of(0, 0), Arguments.of(0, -1));
	}

	@ParameterizedTest(name = "offset {0}, limit {1}")
	@MethodSource("invalidPages")
	void invalidOffsetOrLimitIsRejected(int offset, int limit) {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		assertThrows(IllegalArgumentException.class, () -> storage.fill(offset, limit,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET)));
	}

	@ParameterizedTest(name = "fetch fails: {0}")
	@ValueSource(booleans = {true, false})
	void errorsPropagateUnchanged(boolean fetchFails) {
		RuntimeException failure = new IllegalStateException("storage down");
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		Mono<PagedResult<Integer>> refill = PageRefill.fill(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET), TotalCount.OMIT,
				(offset, window) -> fetchFails ? Mono.error(failure) : storage.fetch(offset, window),
				item -> fetchFails ? Mono.just(true) : Mono.error(failure), NO_DEGRADE);

		StepVerifier.create(refill).expectErrorSatisfies(error -> assertSame(failure, error)).verify();
	}

	@ParameterizedTest(name = "fetch fails: {0}")
	@ValueSource(booleans = {true, false})
	void errorsWhileCountingPropagateUnchanged(boolean fetchFails) {
		RuntimeException failure = new IllegalStateException("storage down");
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		// the first window fills the page, so each failure hits the counting scan
		Mono<PagedResult<Integer>> refill = PageRefill.fill(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN), TotalCount.EXACT,
				(offset, window) -> fetchFails && offset >= SMALL_LIMIT
						? Mono.error(failure) : storage.fetch(offset, window),
				item -> !fetchFails && item >= SMALL_LIMIT ? Mono.error(failure) : Mono.just(true), NO_DEGRADE);

		StepVerifier.create(refill).expectErrorSatisfies(error -> assertSame(failure, error)).verify();
	}

	@Test
	void fetchWithoutPageFails() {
		Mono<PagedResult<Integer>> refill = PageRefill.fill(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET), TotalCount.OMIT,
				(offset, window) -> Mono.empty(), item -> Mono.just(true), NO_DEGRADE);

		StepVerifier.create(refill).expectError(IllegalStateException.class).verify();
	}

	static Stream<Arguments> resumedWalks() {
		return Stream.of(Hiding.values()).flatMap(hiding -> Stream.of(1, SMALL_LIMIT).flatMap(limit ->
				Stream.of(FACTOR_ONE, FACTOR_FOUR).flatMap(factor -> Stream.of(TotalCount.OMIT, TotalCount.EXACT)
						.map(totalCount -> Arguments.of(hiding, limit, factor, totalCount)))));
	}

	@ParameterizedTest(name = "{0}, limit {1}, factor {2}, {3}")
	@MethodSource("resumedWalks")
	void resumedPagesEqualFreshPages(Hiding hiding, int limit, int factor, TotalCount totalCount) {
		RefillBounds bounds = new RefillBounds(factor, SMALL_MAX_WINDOW, UNBOUNDED_SCAN);
		List<Integer> permitted = new Storage(COLLECTION_SIZE, hiding).permitted();
		Optional<Continuation> previous = Optional.empty();
		for (int offset = 0; offset == 0 || previous.isPresent(); offset += limit) {
			RefillResult<Integer> fresh = new Storage(COLLECTION_SIZE, hiding)
					.refill(offset, limit, bounds, totalCount, Optional.empty()).block();
			assertEquals(expectedContinuation(permitted, offset, limit), fresh.next(), "continuation at " + offset);
			if (previous.isPresent()) {
				Resume resume = resumeOf(previous.get());
				Storage storage = new Storage(COLLECTION_SIZE, hiding);

				RefillResult<Integer> resumed = storage.refill(offset, limit, bounds, totalCount, Optional.of(resume))
						.block();

				assertEquals(fresh, resumed, "resumed page at " + offset);
				int boundary = resume.storageOffset() - 1;
				assertEquals(List.of(boundary), storage.verified, "only the boundary is verified");
				assertFalse(storage.decided.contains(boundary), "the boundary must not be admitted");
				storage.assertContiguousFrom(boundary);
				storage.assertDecidedAtMostOnce();
				storage.windows.forEach(window -> assertTrue(window <= SMALL_MAX_WINDOW, "window " + window));
			}
			previous = fresh.next();
		}
	}

	/** How a recorded boundary no longer matches storage. */
	enum Staleness {
		SHIFTED, DELETED, DENIED;

		/** Storage behind a resume at filtered and storage offset {@link #SHIFT_LIMIT}, all items permitted. */
		Storage storage() {
			return switch (this) {
				case SHIFTED, DENIED -> new Storage(COLLECTION_SIZE, Hiding.NONE);
				case DELETED -> new Storage(SHIFT_LIMIT - 1, Hiding.NONE);
			};
		}

		Resume resume() {
			int boundary = this == SHIFTED ? SHIFT_LIMIT - 2 : SHIFT_LIMIT - 1;
			return new Resume(SHIFT_LIMIT, SHIFT_LIMIT, id(boundary));
		}
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Staleness.class)
	void staleResumeFailsBeforeAnyAdmit(Staleness staleness) {
		Storage storage = staleness.storage();
		if (staleness == Staleness.DENIED) {
			storage.revoking(SHIFT_LIMIT - 1);
		}

		StepVerifier.create(storage.refill(SHIFT_LIMIT, SMALL_LIMIT,
						new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN), TotalCount.EXACT,
						Optional.of(staleness.resume())))
				.expectError(StaleResumeException.class)
				.verify();

		assertEquals(List.of(), storage.decided, "admit must not be called");
		assertEquals(staleness == Staleness.DENIED ? List.of(SHIFT_LIMIT - 1) : List.of(), storage.verified);
		assertEquals(1, storage.windows.size());
	}

	@Test
	void fullPageWithoutIdHasNoContinuation() {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);

		RefillResult<Integer> result = PageRefill.fill(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, UNBOUNDED_SCAN), TotalCount.OMIT, storage::fetch,
				storage::admit, NO_DEGRADE, Optional.empty(), item -> Optional.empty(), storage::verify).block();

		assertEquals(range(0, SMALL_LIMIT), result.page().items());
		assertEquals(Optional.empty(), result.next());
	}

	static Stream<Arguments> deepResumes() {
		return Stream.of(Arguments.of(Hiding.NONE, SHIFT_LIMIT), Arguments.of(Hiding.EVERY_THIRD, SHIFT_LIMIT),
				Arguments.of(Hiding.SPARSE, 2));
	}

	@ParameterizedTest(name = "{0}, limit {1}")
	@MethodSource("deepResumes")
	void resumedRefillReadsMaxScanPastTheBoundary(Hiding hiding, int limit) {
		RefillBounds bounds = new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET);
		List<Integer> permitted = new Storage(LARGE_COLLECTION, hiding).permitted();
		// the first permitted item past twice the budget, so neither the boundary nor the page is within max-scan
		int filteredOffset = (int) permitted.stream().takeWhile(item -> item < 2 * BUDGET).count() + 1;
		int boundary = permitted.get(filteredOffset - 1);
		Resume resume = new Resume(filteredOffset, boundary + 1, id(boundary));
		Storage storage = new Storage(LARGE_COLLECTION, hiding);

		RefillResult<Integer> resumed = storage.refill(filteredOffset, limit, bounds, TotalCount.OMIT,
				Optional.of(resume)).block();

		assertEquals(expectedPage(permitted, filteredOffset, limit), resumed.page().items());
		int read = storage.returned.stream().mapToInt(Integer::intValue).sum();
		assertTrue(read - 1 <= BUDGET, read + " reads past the boundary");
		storage.assertContiguousFrom(boundary);
		StepVerifier.create(new Storage(LARGE_COLLECTION, hiding).fill(filteredOffset, limit, bounds))
				.expectError(ScanBudgetExhaustedException.class)
				.verify();
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(value = TotalCount.class)
	void resumedRefillOutOfBudgetReportsMaxScan(TotalCount totalCount) {
		// items 0, 10, 20 admitted before the boundary 20; the budget reads 21..40, admitting only 30 and 40
		int boundary = 2 * KEEP_EVERY;
		int filteredOffset = 3;
		Storage storage = new Storage(LARGE_COLLECTION, Hiding.SPARSE);

		StepVerifier.create(storage.refill(filteredOffset, SHIFT_LIMIT,
						new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET), totalCount,
						Optional.of(new Resume(filteredOffset, boundary + 1, id(boundary)))))
				.expectErrorSatisfies(error -> {
					ScanBudgetExhaustedException exhausted = (ScanBudgetExhaustedException) error;
					assertEquals(filteredOffset, exhausted.offset());
					assertEquals(SHIFT_LIMIT, exhausted.limit());
					assertEquals(BUDGET, exhausted.budget());
				})
				.verify();
		int requested = storage.windows.stream().mapToInt(Integer::intValue).sum();
		assertEquals(BUDGET + 1 + PageRefill.PROBE_WINDOW, requested);
	}

	/** The first fetch of a refill resumed at {@link #RESUME_AT}, with the boundary on top of the regular window. */
	record ResumeWindowCase(String name, int limit, int factor, int maxWindow, int firstWindow) {

		@Override
		public String toString() {
			return name;
		}
	}

	static Stream<ResumeWindowCase> resumeWindows() {
		return Stream.of(
				new ResumeWindowCase("window equals max-window", WIDE_LIMIT, FACTOR_FOUR, DEFAULT_MAX_WINDOW,
						DEFAULT_MAX_WINDOW),
				new ResumeWindowCase("boundary on top of a smaller window", RESUME_LIMIT, FACTOR_FOUR,
						DEFAULT_MAX_WINDOW, RESUME_LIMIT * FACTOR_FOUR + 1),
				new ResumeWindowCase("limit equals max-window", SMALL_MAX_WINDOW, FACTOR_ONE, SMALL_MAX_WINDOW,
						SMALL_MAX_WINDOW),
				new ResumeWindowCase("limit above max-window", WIDE_LIMIT_ABOVE_SMALL_WINDOW, FACTOR_FOUR,
						TINY_MAX_WINDOW, WIDE_LIMIT_ABOVE_SMALL_WINDOW));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("resumeWindows")
	void resumeFetchNeverExceedsTheRegularCap(ResumeWindowCase windowCase) {
		RefillBounds bounds = new RefillBounds(windowCase.factor(), windowCase.maxWindow(), UNBOUNDED_SCAN);
		Storage storage = new Storage(DEEP_COLLECTION, Hiding.NONE);
		Storage fresh = new Storage(DEEP_COLLECTION, Hiding.NONE);

		RefillResult<Integer> resumed = storage.refill(RESUME_AT, windowCase.limit(), bounds, TotalCount.OMIT,
				Optional.of(new Resume(RESUME_AT, RESUME_AT, id(RESUME_AT - 1)))).block();
		fresh.page(0, windowCase.limit(), bounds);

		assertEquals(windowCase.firstWindow(), storage.windows.getFirst());
		assertEquals(range(RESUME_AT, RESUME_AT + windowCase.limit()), resumed.page().items());
		if (windowCase.limit() <= windowCase.maxWindow()) {
			storage.windows.forEach(window -> assertTrue(window <= windowCase.maxWindow(), "window " + window));
		} else {
			assertEquals(fresh.windows.getFirst(), storage.windows.getFirst(), "as large as the non-resumed fetch");
		}
	}

	static Stream<Arguments> invalidResumes() {
		return Stream.of(Arguments.of(0, 0), Arguments.of(SHIFT_LIMIT, SHIFT_LIMIT - 1), Arguments.of(-1, SHIFT_LIMIT));
	}

	@ParameterizedTest(name = "filtered offset {0}, storage offset {1}")
	@MethodSource("invalidResumes")
	void invalidResumeIsRejected(int filteredOffset, int storageOffset) {
		assertThrows(IllegalArgumentException.class, () -> new Resume(filteredOffset, storageOffset, id(0)));
	}

	@Test
	void resumeOfAnotherOffsetIsRejected() {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		assertThrows(IllegalArgumentException.class, () -> storage.refill(SHIFT_LIMIT + 1, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET), TotalCount.OMIT,
				Optional.of(new Resume(SHIFT_LIMIT, SHIFT_LIMIT, id(SHIFT_LIMIT - 1)))));
	}
}
