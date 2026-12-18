package org.fiware.tmforum.accesspolicy;

import org.fiware.tmforum.accesspolicy.AccessPolicyProperties.TotalCount;
import org.fiware.tmforum.storage.PagedResult;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * Refills a list page so that the client's offset and limit index the admitted subsequence of the storage order.
 * The bounds count {@code fetch} calls and the entities they return, not backend round trips: on NGSI-LD an empty
 * page past storage offset 0 costs an extra count query, and relationship resolution and the policy resolver's
 * composition reads may add reads per item. {@code maxScan} is the budget whatever the client's limit, so a limit
 * above it can only be served when the collection ends within it. An {@code exact} total keeps deciding past the
 * full page within the same budget. A refill can resume from a known storage offset of its filtered offset, verifying
 * the entity just before it first.
 */
final class PageRefill {

	/** Decisions in flight per window; the output keeps the storage order. */
	static final int DECISION_CONCURRENCY = 8;
	/** Entities read past a spent budget to tell an exhausted collection from a truncated one. */
	static final int PROBE_WINDOW = 1;

	private static final int MIN_OFFSET = 0;
	private static final int MIN_LIMIT = 1;
	private static final String INVALID_PAGE = "Invalid offset %d or limit %d.";
	private static final String NO_PAGE = "fetch completed without a page";
	private static final String RESUME_ELSEWHERE = "Resume at filtered offset %d cannot serve offset %d.";
	/** The boundary entity read before a resumed page's payload. */
	private static final int BOUNDARY_READS = 1;

	private PageRefill() {
	}

	/** Why an {@code exact} total was dropped although the storage reported one. */
	enum ExactDegrade {
		/** The storage reported a total above {@code maxScan}, so counting was not attempted. */
		OVER_BUDGET,
		/** The storage total was within {@code maxScan}, but the collection continued past the spent budget. */
		OUTGREW_BUDGET
	}

	/**
	 * The sizes that bound a refill; each must be at least {@link #MIN_BOUND}.
	 */
	record RefillBounds(int overfetchFactor, int maxWindow, int maxScan) {

		static final int MIN_BOUND = 1;
		private static final String TOO_SMALL = "%s must be at least %d, was %d";

		RefillBounds {
			requireAtLeastMin("overfetchFactor", overfetchFactor);
			requireAtLeastMin("maxWindow", maxWindow);
			requireAtLeastMin("maxScan", maxScan);
		}

		private static void requireAtLeastMin(String name, int value) {
			if (value < MIN_BOUND) {
				throw new IllegalArgumentException(String.format(TOO_SMALL, name, MIN_BOUND, value));
			}
		}
	}

	/**
	 * Where filtered offset {@code filteredOffset} begins in storage: at {@code storageOffset}, right after the entity
	 * {@code boundaryId}, which was the {@code filteredOffset}-th admitted one.
	 */
	record Resume(int filteredOffset, int storageOffset, String boundaryId) {

		private static final int MIN_FILTERED_OFFSET = 1;
		private static final String INVALID_RESUME = "Invalid resume at filtered offset %d, storage offset %d.";

		Resume {
			Objects.requireNonNull(boundaryId, "boundaryId");
			if (filteredOffset < MIN_FILTERED_OFFSET || storageOffset < filteredOffset) {
				throw new IllegalArgumentException(String.format(INVALID_RESUME, filteredOffset, storageOffset));
			}
		}
	}

	/** Where the page after a full page begins: the {@link Resume} a later refill of that offset can use. */
	record Continuation(int filteredOffset, int storageOffset, String boundaryId) {
	}

	/** A page and, when it is full and its last item has an id, where the next one begins. */
	record RefillResult<T>(PagedResult<T> page, Optional<Continuation> next) {
	}

	/**
	 * The refill from storage offset 0, without a continuation; see
	 * {@link #fill(int, int, RefillBounds, TotalCount, BiFunction, Function, Consumer, Optional, Function, Function)}.
	 */
	static <T> Mono<PagedResult<T>> fill(int offset, int limit, RefillBounds bounds, TotalCount totalCount,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
			Consumer<ExactDegrade> degraded) {
		return fill(offset, limit, bounds, totalCount, fetch, admit, degraded, Optional.empty(),
				item -> Optional.empty(), admit).map(RefillResult::page);
	}

	/**
	 * Reads windows through {@code fetch(storageOffset, window)} and keeps the items {@code admit} accepts. The total
	 * is null for {@code omit}, the fetched pages' unfiltered total for {@code upstream}, and for {@code exact} the
	 * admitted count of the whole collection, or null when the storage reports no total, reports one above
	 * {@code maxScan}, or the budget runs out while counting; {@code degraded} gets the reason once for the last two. Errors with
	 * {@link ScanBudgetExhaustedException} only when the budget is spent before the page is full and the collection
	 * continues; other errors, including those of the counting scan, propagate unchanged.
	 * <p>A {@code resume} of {@code offset} starts at the boundary, which must carry the id {@code idOf} reports and pass
	 * {@code verify} (never {@code admit}); otherwise the refill errors with {@link StaleResumeException} before any
	 * other item is decided. The resumed scan gets {@code maxScan} reads past the boundary.
	 */
	static <T> Mono<RefillResult<T>> fill(int offset, int limit, RefillBounds bounds, TotalCount totalCount,
			BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
			Consumer<ExactDegrade> degraded, Optional<Resume> resume, Function<T, Optional<String>> idOf,
			Function<T, Mono<Boolean>> verify) {
		if (offset < MIN_OFFSET || limit < MIN_LIMIT) {
			throw new IllegalArgumentException(String.format(INVALID_PAGE, offset, limit));
		}
		resume.filter(start -> start.filteredOffset() != offset).ifPresent(start -> {
			throw new IllegalArgumentException(String.format(RESUME_ELSEWHERE, start.filteredOffset(), offset));
		});
		return Mono.defer(() -> new Refill<>(offset, limit, bounds, totalCount, fetch, admit, degraded,
				resume.orElse(null), idOf, verify).run());
	}

	/** The items {@code admit} accepts, decided {@link #DECISION_CONCURRENCY} at a time and kept in their order. */
	static <T> Flux<T> admitted(Iterable<T> items, Function<T, Mono<Boolean>> admit) {
		return Flux.fromIterable(items).flatMapSequential(
				item -> admit.apply(item).filter(Boolean::booleanValue).map(admitted -> item), DECISION_CONCURRENCY)
				// decisions failing together arrive combined; keep the first, so it still maps to its status
				.onErrorMap(Exceptions::isMultiple, error -> Exceptions.unwrapMultiple(error).getFirst());
	}

	/** The mutable state of one subscription; signals are serial, so no field is shared across threads at once. */
	private static final class Refill<T> {

		private final int offset;
		private final int limit;
		private final RefillBounds bounds;
		private final TotalCount totalCount;
		private final BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch;
		private final Function<T, Mono<Boolean>> admit;
		private final Consumer<ExactDegrade> degraded;
		private final Function<T, Optional<String>> idOf;
		private final Function<T, Mono<Boolean>> verify;
		/** The absolute storage index the scan may read up to; {@code maxScan} past the start (and the boundary). */
		private final int budget;
		private final List<T> collected = new ArrayList<>();
		/** The resume whose boundary the next window starts with; null once verified, or without a resume. */
		private Resume pendingBoundary;
		/** The storage index of the last collected item. */
		private int lastIndex;
		private int scanned;
		private int skipped;
		/** Admitted items past the full page, decided only while counting. */
		private int admittedBeyond;
		/** The latest non-null unfiltered total a fetched page reported. */
		private Integer upstream;
		/** False once a window was decided without counting, so the admitted count is incomplete. */
		private boolean countable = true;
		/** The counting scan ran out of budget while the collection continued. */
		private boolean truncated;
		private boolean done;

		private Refill(int offset, int limit, RefillBounds bounds, TotalCount totalCount,
				BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
				Consumer<ExactDegrade> degraded, Resume resume, Function<T, Optional<String>> idOf,
				Function<T, Mono<Boolean>> verify) {
			this.offset = offset;
			this.limit = limit;
			this.bounds = bounds;
			this.totalCount = totalCount;
			this.fetch = fetch;
			this.admit = admit;
			this.degraded = degraded;
			this.idOf = idOf;
			this.verify = verify;
			this.pendingBoundary = resume;
			if (resume == null) {
				this.budget = bounds.maxScan();
			} else {
				this.scanned = resume.storageOffset() - BOUNDARY_READS;
				this.skipped = resume.filteredOffset();
				// storage offsets are ints, so a budget past Integer.MAX_VALUE is unreachable anyway
				this.budget = (int) Math.min((long) scanned + BOUNDARY_READS + bounds.maxScan(), Integer.MAX_VALUE);
			}
		}

		private Mono<RefillResult<T>> run() {
			// repeat resubscribes iteratively, so a long run of small windows cannot overflow the stack
			return Mono.defer(this::nextWindow)
					.repeat(() -> !done)
					.then(Mono.fromSupplier(this::result));
		}

		private RefillResult<T> result() {
			Integer total = total();
			// a storage total that exact cannot match means the match set exceeds the budget
			if (totalCount == TotalCount.EXACT && total == null && upstream != null) {
				degraded.accept(truncated ? ExactDegrade.OUTGREW_BUDGET : ExactDegrade.OVER_BUDGET);
			}
			return new RefillResult<>(new PagedResult<>(List.copyOf(collected), offset, limit, total), continuation());
		}

		private Optional<Continuation> continuation() {
			if (!pageFull()) {
				return Optional.empty();
			}
			return idOf.apply(collected.getLast())
					.map(id -> new Continuation(offset + collected.size(), lastIndex + 1, id));
		}

		private Mono<Void> nextWindow() {
			Resume boundary = pendingBoundary;
			pendingBoundary = null;
			int window = boundary == null ? windowSize() : resumeWindowSize();
			return fetchPage(window).flatMap(page -> {
				List<T> items = page.items();
				int firstIndex = scanned;
				scanned += items.size();
				boolean exhausted = items.size() < window;
				countable &= counting();
				Mono<Void> decided = boundary == null ? decide(items, firstIndex)
						: verifyBoundary(boundary, items).then(Mono.defer(() ->
								decide(items.subList(BOUNDARY_READS, items.size()), firstIndex + BOUNDARY_READS)));
				return decided.then(Mono.defer(() -> afterWindow(exhausted)));
			});
		}

		/**
		 * The regular window plus the boundary, capped at {@code max(maxWindow, limit)}, so the boundary never makes a
		 * fetch larger than a non-resumed refill's.
		 */
		private int resumeWindowSize() {
			long withBoundary = (long) windowSize() + BOUNDARY_READS;
			long cap = Math.max(bounds.maxWindow(), limit);
			return (int) Math.min(Math.min(withBoundary, cap), (long) budget - scanned);
		}

		/** Errors with {@link StaleResumeException} unless the first item is the boundary and {@code verify} keeps it. */
		private Mono<Void> verifyBoundary(Resume boundary, List<T> items) {
			boolean present = !items.isEmpty()
					&& idOf.apply(items.getFirst()).filter(boundary.boundaryId()::equals).isPresent();
			if (!present) {
				return Mono.error(() -> new StaleResumeException(boundary));
			}
			return verify.apply(items.getFirst())
					.filter(Boolean::booleanValue)
					.switchIfEmpty(Mono.error(() -> new StaleResumeException(boundary)))
					.then();
		}

		/**
		 * {@code max(min(remaining × factor, maxWindow), limit)} while the page fills and {@code maxWindow} while
		 * counting past it, clamped to the budget left.
		 */
		private int windowSize() {
			long left = (long) budget - scanned;
			if (pageFull()) {
				return (int) Math.min(bounds.maxWindow(), left);
			}
			long remaining = ((long) offset - skipped) + ((long) limit - collected.size());
			// remaining at or above maxWindow saturates the window anyway, and the capped product fits a long
			long wanted = Math.min(Math.min(remaining, bounds.maxWindow()) * bounds.overfetchFactor(),
					bounds.maxWindow());
			return (int) Math.min(Math.max(wanted, limit), left);
		}

		/** An exact total within the budget; {@code u > maxScan} degrades, as counting would run out of budget. */
		private boolean counting() {
			return totalCount == TotalCount.EXACT && upstream != null && upstream <= bounds.maxScan();
		}

		private boolean pageFull() {
			return collected.size() >= limit;
		}

		private Mono<Void> decide(List<T> items, int firstIndex) {
			List<Indexed<T>> indexed = IntStream.range(0, items.size())
					.mapToObj(position -> new Indexed<>(firstIndex + position, items.get(position)))
					.toList();
			Flux<Indexed<T>> decided = admitted(indexed, entry -> admit.apply(entry.item())).doOnNext(this::count);
			return (countable ? decided : decided.takeUntil(entry -> pageFull())).then();
		}

		private void count(Indexed<T> admitted) {
			if (skipped < offset) {
				skipped++;
			} else if (!pageFull()) {
				collected.add(admitted.item());
				lastIndex = admitted.index();
			} else {
				admittedBeyond++;
			}
		}

		private Mono<Void> afterWindow(boolean exhausted) {
			boolean full = pageFull();
			if (exhausted || (full && !countable)) {
				done = true;
				return Mono.empty();
			}
			if (scanned < budget) {
				return Mono.empty();
			}
			return fetchPage(PROBE_WINDOW).flatMap(probe -> {
				if (!probe.items().isEmpty()) {
					if (!full) {
						// the absolute index of a resumed scan is no budget an operator could raise
						return Mono.error(new ScanBudgetExhaustedException(offset, limit, bounds.maxScan()));
					}
					truncated = true;
				}
				done = true;
				return Mono.empty();
			});
		}

		private Integer total() {
			return switch (totalCount) {
				case OMIT -> null;
				case UPSTREAM -> upstream;
				case EXACT -> countable && !truncated ? skipped + collected.size() + admittedBeyond : null;
			};
		}

		private Mono<PagedResult<T>> fetchPage(int window) {
			return fetch.apply(scanned, window)
					.switchIfEmpty(Mono.error(() -> new IllegalStateException(NO_PAGE)))
					.doOnNext(page -> {
						if (page.totalCount() != null) {
							upstream = page.totalCount();
						}
					});
		}
	}

	/** An item with its storage index. */
	private record Indexed<T>(int index, T item) {
	}
}
