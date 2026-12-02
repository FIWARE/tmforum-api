package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.accesspolicy.PageRefill.RefillBounds;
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
	private static final int KEEP_EVERY = 10;
	private static final int HIDE_EVERY = 3;
	private static final int SHORT_BY = 1;
	private static final Duration DECISION_DELAY_STEP = Duration.ofMillis(10);
	private static final Duration VIRTUAL_HORIZON = Duration.ofHours(1);
	private static final Duration LOOP_GUARD = Duration.ofSeconds(10);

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

	/** An in-memory collection 0..size-1 that records every fetch and decision. */
	private static final class Storage {

		private final int size;
		private final Hiding hiding;
		private final List<Integer> offsets = new ArrayList<>();
		private final List<Integer> windows = new ArrayList<>();
		private final List<Integer> returned = new ArrayList<>();
		private final List<Integer> decided = Collections.synchronizedList(new ArrayList<>());
		private int shortOnCall;
		private IntFunction<Duration> decisionDelay;

		private Storage(int size, Hiding hiding) {
			this.size = size;
			this.hiding = hiding;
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
			return Mono.just(new PagedResult<>(range(from, to), storageOffset, window, size));
		}

		private Mono<Boolean> admit(Integer item) {
			decided.add(item);
			Mono<Boolean> decision = Mono.just(!hiding.hides(item, size));
			return decisionDelay == null ? decision : decision.delayElement(decisionDelay.apply(item));
		}

		private List<Integer> permitted() {
			return IntStream.range(0, size).filter(item -> !hiding.hides(item, size)).boxed().toList();
		}

		private Mono<PagedResult<Integer>> fill(int offset, int limit, RefillBounds bounds) {
			return PageRefill.fill(offset, limit, bounds, this::fetch, this::admit);
		}

		private PagedResult<Integer> page(int offset, int limit, RefillBounds bounds) {
			return fill(offset, limit, bounds).block();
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
		assertNull(page.totalCount(), "the total must not leak the hidden set");
		storage.assertContiguous();
		assertWindowsSized(storage.windows, limit, SMALL_MAX_WINDOW);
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
		return Stream.of(
				Arguments.of(Integer.MAX_VALUE, Integer.MAX_VALUE, List.of()),
				Arguments.of(Integer.MAX_VALUE, 1, List.of()),
				Arguments.of(0, Integer.MAX_VALUE, range(0, COLLECTION_SIZE)),
				Arguments.of(1, Integer.MAX_VALUE, range(1, COLLECTION_SIZE)));
	}

	@ParameterizedTest(name = "offset {0}, limit {1}")
	@MethodSource("extremes")
	void extremeValuesNeitherOverflowNorLoop(int offset, int limit, List<Integer> expected) {
		Storage storage = new Storage(COLLECTION_SIZE, Hiding.NONE);
		RefillBounds bounds = new RefillBounds(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);

		PagedResult<Integer> page = assertTimeoutPreemptively(LOOP_GUARD, () -> storage.page(offset, limit, bounds));

		assertEquals(expected, page.items());
		assertEquals(List.of(Integer.MAX_VALUE), storage.windows);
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
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET),
				(offset, window) -> fetchFails ? Mono.error(failure) : storage.fetch(offset, window),
				item -> fetchFails ? Mono.just(true) : Mono.error(failure));

		StepVerifier.create(refill).expectErrorSatisfies(error -> assertSame(failure, error)).verify();
	}

	@Test
	void fetchWithoutPageFails() {
		Mono<PagedResult<Integer>> refill = PageRefill.fill(0, SMALL_LIMIT,
				new RefillBounds(FACTOR_ONE, DEFAULT_MAX_WINDOW, BUDGET), (offset, window) -> Mono.empty(),
				item -> Mono.just(true));

		StepVerifier.create(refill).expectError(IllegalStateException.class).verify();
	}
}
