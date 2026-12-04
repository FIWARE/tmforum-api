package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.EntityChangeListener;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@value #CACHE_NAME} cache of {@link PolicyResolver}'s walk: one {@link CompositionNode} per composed entity id
 * and the {@link ContainerIndex}, bounded by {@code decision-ttl}. Eager, so a deployment without the cache fails at
 * startup. Every cache failure is logged and treated as a miss, never as an error; a failed stamp read, or a missing
 * stamp this process failed to write, keeps the local index copy instead, for at most {@code decision-ttl} after it
 * was adopted. Concurrent misses of one key share one load, so a process scans at most once at a time. As an
 * {@link EntityChangeListener} it evicts what a write this process commits can make stale (see {@link #evict(String)}),
 * and a load that overlaps such a write is not stored (an index scan is cancelled and its callers retry once); a write
 * in another process is only seen through a shared Redis, else after the TTL.
 */
@Slf4j
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CompositionCache implements EntityChangeListener {

	public static final String CACHE_NAME = "policy-compositions";
	// never an entity id, so neither collides with a node
	static final String CONTAINER_INDEX_KEY = "#container-index";
	static final String CONTAINER_INDEX_STAMP_KEY = "#container-index-stamp";
	// bounds the scans a persistently failing index costs, and how long contained entities stay closed after recovery;
	// doubled after each further failure up to the maximum, so a broker too slow for the scan is not rescanned every 5 s
	static final Duration INDEX_FAILURE_RETRY_INTERVAL = Duration.ofSeconds(5);
	static final Duration INDEX_FAILURE_MAX_RETRY_INTERVAL = Duration.ofSeconds(60);
	static final String INDEX_RECENTLY_FAILED = "the container index failed to load less than %s ago";
	static final String INDEX_LOAD_SUPERSEDED = "a catalog or category write superseded the container index load";
	// ends a node read in flight that never terminates (a hung storage or cache call), so its key does not stay wedged;
	// an index read has its own, configurable bound and counts as a failed load when it times out
	static final Duration LOAD_TIMEOUT = Duration.ofSeconds(60);
	private static final String NO_CACHE_CONFIGURED = "No cache configured for name: ";
	// bounds the node puts that seed a freshly scanned index's containers
	private static final int SEED_CONCURRENCY = 16;

	private final AsyncCache<?> cache;
	private final PolicyCarriers policyCarriers;
	private final Clock clock;
	// bounds how long a copy is served while the stamp cannot be read, like the TTL bounds a cache entry
	private final Duration localIndexTtl;
	private final Duration loadTimeout;
	private final Duration indexLoadTimeout;
	// moved by a container write, which changes the containers of entities it does not name
	private final AtomicLong generation = new AtomicLong();
	private final ConcurrentHashMap<String, InFlight<?>> inFlight = new ConcurrentHashMap<>();
	private final AtomicReference<LocalCopy> localIndex = new AtomicReference<>();
	private final AtomicReference<IndexFailure> indexFailure = new AtomicReference<>();

	/** Takes the guard first, so an invalid configuration fails on its message before this one. */
	@Inject
	public CompositionCache(AccessPolicyConfigurationGuard guard, AccessPolicyProperties properties,
			CacheManager<?> cacheManager, PolicyCarriers policyCarriers) {
		this(cacheManager, policyCarriers, Clock.systemUTC(), properties.getDecisionTtl(), LOAD_TIMEOUT,
				properties.getIndexLoadTimeout());
	}

	CompositionCache(CacheManager<?> cacheManager, PolicyCarriers policyCarriers, Clock clock,
			Duration localIndexTtl, Duration loadTimeout, Duration indexLoadTimeout) {
		// Caffeine's dynamic cache manager would otherwise create an unconfigured cache silently
		if (!cacheManager.getCacheNames().contains(CACHE_NAME)) {
			throw new ConfigurationException(NO_CACHE_CONFIGURED + CACHE_NAME);
		}
		this.cache = cacheManager.getCache(CACHE_NAME).async();
		this.policyCarriers = policyCarriers;
		this.clock = clock;
		this.localIndexTtl = localIndexTtl;
		this.loadTimeout = loadTimeout;
		this.indexLoadTimeout = indexLoadTimeout;
	}

	/**
	 * The cached node of {@code reference}, else {@code load}'s, which is stored. An empty or failing {@code load} is
	 * passed through and never stored, so a miss or an outage is not pinned for the TTL.
	 */
	public Mono<CompositionNode> node(ComposedReference reference, Mono<CompositionNode> load) {
		String id = reference.id();
		// a timed-out node read is retried by the next read, like a failed one
		return singleFlight(id, entry -> cached(id, CompositionNode.class).switchIfEmpty(Mono.defer(
						() -> load.flatMap(node -> guardedPut(entry, id, node).thenReturn(node)))),
				loadTimeout, entry -> {
				});
	}

	/**
	 * The cached container index, else {@code load}'s, which is stored like a node after its containers' nodes, so a
	 * caller holding the index finds them cached. A warm read costs one read of the small stamp entry; when that read
	 * fails, the local copy is served while younger than {@code decision-ttl}. Within
	 * the retry interval of a failed load no load starts: it errors unless another process stored an index meanwhile. A
	 * caller whose scan a container write cancelled retries once, so a write during the scan does not fail it.
	 */
	public Mono<ContainerIndex> index(Mono<ScannedIndex> load) {
		return indexOnce(load).onErrorResume(SupersededLoadException.class, superseded -> indexOnce(load));
	}

	private Mono<ContainerIndex> indexOnce(Mono<ScannedIndex> load) {
		return cachedStamp().flatMap(stamp -> localMatching(stamp).map(Mono::just)
				.orElseGet(() -> singleFlight(CONTAINER_INDEX_KEY, entry -> readIndex(entry, load),
						indexLoadTimeout, this::rememberFailure)));
	}

	/**
	 * Drops what a write to {@code id} can make stale: {@code id}'s node, plus the index for a container (its links
	 * change other entities' containers, which only the index holds), nothing for an ungoverned id. Completes once the
	 * cache has, and empty instead of erroring when it cannot.
	 */
	public Mono<Void> evict(String id) {
		return Mono.defer(() -> {
			if (policyCarriers.isContainerId(id)) {
				generation.incrementAndGet();
				InFlight<?> scan = markStale(CONTAINER_INDEX_KEY);
				markStale(id);
				localIndex.set(null);
				indexFailure.set(null);
				// the scan is cancelled only once the old index is gone, so its callers' retry cannot read that back
				return Flux.just(id, CONTAINER_INDEX_KEY, CONTAINER_INDEX_STAMP_KEY)
						.concatMap(key -> invalidating(key, () -> cache.invalidate(key)))
						.then(Mono.fromRunnable(() -> {
							if (scan != null) {
								scan.superseded.tryEmitEmpty();
							}
						}));
			}
			if (!policyCarriers.isGovernedId(id)) {
				return Mono.empty();
			}
			markStale(id);
			return invalidating(id, () -> cache.invalidate(id));
		});
	}

	/** Detaches {@code key}'s read in flight, if any, so its result is not stored and the next read loads anew. */
	private InFlight<?> markStale(String key) {
		InFlight<?> entry = inFlight.get(key);
		if (entry != null) {
			entry.stale = true;
			inFlight.remove(key, entry);
		}
		return entry;
	}

	@Override
	public Mono<Void> entityChanged(URI id) {
		return evict(id.toString());
	}

	private Mono<ContainerIndex> readIndex(InFlight<ContainerIndex> entry, Mono<ScannedIndex> load) {
		// read again: a load that finished after the caller's read has replaced the local copy
		return cachedStamp().flatMap(stamp -> localMatching(stamp).map(Mono::just)
				.orElseGet(() -> cached(CONTAINER_INDEX_KEY, ContainerIndex.class)
						.flatMap(found -> repairStamp(entry, found, stamp).map(confirmed -> {
							adopt(entry, found, confirmed);
							return found;
						}))
						.switchIfEmpty(Mono.defer(() -> loadIndex(entry, load)))));
	}

	private Mono<ContainerIndex> loadIndex(InFlight<ContainerIndex> entry, Mono<ScannedIndex> load) {
		IndexFailure failure = indexFailure.get();
		if (failure != null && clock.instant().isBefore(failure.at().plus(failure.retryInterval()))) {
			return Mono.error(new IllegalStateException(INDEX_RECENTLY_FAILED.formatted(failure.retryInterval())));
		}
		// a scan a container write overlaps cannot be stored, so it stops rather than run beside the next one; once it has
		// finished, the store goes on and only skips its puts
		Mono<ScannedIndex> scan = Mono.firstWithSignal(load,
				entry.superseded.asMono().then(Mono.<ScannedIndex>error(SupersededLoadException::new)));
		// a scan failing because a container write changed what it pages through (COUNT_CHANGED, SHORT_PAGE) is retried
		// like a cancelled one, since that write made its result useless anyway
		return scan.flatMap(scanned -> storeIndex(entry, scanned).thenReturn(scanned.index()))
				.onErrorMap(error -> !entry.current() && !(error instanceof SupersededLoadException),
						error -> new SupersededLoadException())
				.doOnError(error -> rememberFailure(entry));
	}

	// the containers' nodes, then the index, then the stamp naming it, so a stamp never names an index that was not
	// written; a container write moves the generation, so the index's guard covers its containers' nodes too
	private Mono<Void> storeIndex(InFlight<ContainerIndex> entry, ScannedIndex scanned) {
		ContainerIndex index = scanned.index();
		return Flux.fromIterable(scanned.containers().entrySet())
				.flatMap(container -> guardedPut(entry, container.getKey(), container.getValue()), SEED_CONCURRENCY)
				.then(guardedPut(entry, CONTAINER_INDEX_KEY, index))
				.flatMap(stored -> stored
						? guardedPut(entry, CONTAINER_INDEX_STAMP_KEY, index.stamp())
						: Mono.just(false))
				.doOnNext(stampStored -> {
					if (adopt(entry, index, stampStored)) {
						indexFailure.set(null);
					}
				})
				.then();
	}

	/**
	 * Rewrites a stamp that concurrent rebuilds left naming another index, else every process would miss it on each
	 * read. False when the stamp should name {@code found} but could not be written.
	 */
	private Mono<Boolean> repairStamp(InFlight<ContainerIndex> entry, ContainerIndex found, StampRead stamp) {
		if (stamp.failed() || found.stamp() == null || stamp.value().filter(found.stamp()::equals).isPresent()) {
			return Mono.just(true);
		}
		return guardedPut(entry, CONTAINER_INDEX_STAMP_KEY, found.stamp());
	}

	/**
	 * Makes {@code index} the local copy unless a write overlapped; true when it did. {@code confirmed} is false when
	 * the stamp naming it could not be written, so a missing stamp is not another process's invalidation.
	 */
	private boolean adopt(InFlight<?> entry, ContainerIndex index, boolean confirmed) {
		if (!entry.current()) {
			return false;
		}
		LocalCopy copy = new LocalCopy(index, clock.instant(), confirmed);
		localIndex.set(copy);
		// a container evict between the check and the set has cleared the copy already
		if (!entry.current()) {
			localIndex.compareAndSet(copy, null);
			return false;
		}
		return true;
	}

	private void rememberFailure(InFlight<?> entry) {
		if (!entry.current()) {
			return;
		}
		Instant now = clock.instant();
		IndexFailure failed = indexFailure.updateAndGet(previous -> new IndexFailure(now,
				previous == null ? 1 : previous.consecutive() + 1));
		if (!entry.current()) {
			indexFailure.compareAndSet(failed, null);
		}
	}

	// an unreadable stamp, or a missing one this process could not write, keeps a young local copy: rebuilding on every
	// decision would only add scans, but another process's container write cannot arrive through a broken cache (and
	// its invalidation looks like the unwritten stamp), so past the TTL the copy is rebuilt
	private Optional<ContainerIndex> localMatching(StampRead stamp) {
		LocalCopy local = localIndex.get();
		if (local == null) {
			return Optional.empty();
		}
		boolean valid = stamp.value()
				.map(local.index().stamp()::equals)
				.orElseGet(() -> (stamp.failed() || !local.confirmed())
						&& clock.instant().isBefore(local.adoptedAt().plus(localIndexTtl)));
		return valid ? Optional.of(local.index()) : Optional.empty();
	}

	private Mono<StampRead> cachedStamp() {
		return Mono.defer(() -> Mono.fromFuture(cache.get(CONTAINER_INDEX_STAMP_KEY, String.class)))
				.map(StampRead::read)
				.onErrorResume(error -> {
					logReadFailure(CONTAINER_INDEX_STAMP_KEY, error);
					return Mono.just(StampRead.FAILED);
				});
	}

	/**
	 * Joins the read of {@code key} in flight, or starts one running {@code sequence}. The entry stays until the
	 * sequence, its store included, has terminated, so no later read loads while a result is on its way into the cache.
	 * A sequence still running after {@code timeout} errors, so its callers get no value, {@code onTimeout} runs and
	 * the next read loads.
	 */
	@SuppressWarnings("unchecked")
	private <V> Mono<V> singleFlight(String key, Function<InFlight<V>, Mono<V>> sequence, Duration timeout,
			Consumer<InFlight<V>> onTimeout) {
		return Mono.defer(() -> {
			InFlight<V> entry = (InFlight<V>) inFlight.get(key);
			if (entry == null) {
				InFlight<V> created = new InFlight<>(generation.get());
				entry = (InFlight<V>) inFlight.putIfAbsent(key, created);
				if (entry == null) {
					entry = created;
					created.start(Mono.defer(() -> sequence.apply(created))
							.timeout(timeout)
							.doOnError(TimeoutException.class, error -> {
								log.warn("Reading {} took longer than {}; its callers resolve as unreadable (denied, or "
										+ "permitted under fail-open)", key, timeout);
								onTimeout.accept(created);
							}), () -> inFlight.remove(key, created));
				}
			}
			return entry.result.asMono();
		});
	}

	/**
	 * Stores unless a write overlapped the load; a write between the check and the put invalidates it again. True when
	 * the value was stored and still stands.
	 */
	private Mono<Boolean> guardedPut(InFlight<?> entry, String key, Object value) {
		return Mono.defer(() -> entry.current()
				? put(key, value).flatMap(stored -> entry.current() ? Mono.just(stored)
						: invalidating(key, () -> cache.invalidate(key)).thenReturn(false))
				: Mono.just(false));
	}

	private <V> Mono<V> cached(String key, Class<V> type) {
		return Mono.defer(() -> Mono.fromFuture(cache.get(key, type)))
				.flatMap(Mono::justOrEmpty)
				.onErrorResume(error -> {
					logReadFailure(key, error);
					return Mono.empty();
				});
	}

	private static void logReadFailure(String key, Throwable error) {
		log.warn("Reading {} from the {} cache failed, reading it from storage: {}", key, CACHE_NAME, error.toString());
	}

	private Mono<Boolean> put(String key, Object value) {
		return Mono.defer(() -> Mono.fromFuture(cache.put(key, value)))
				.thenReturn(true)
				.onErrorResume(error -> {
					log.warn("Writing {} to the {} cache failed: {}", key, CACHE_NAME, error.toString());
					return Mono.just(false);
				});
	}

	private Mono<Void> invalidating(String id, Supplier<CompletableFuture<Boolean>> invalidation) {
		return Mono.defer(() -> Mono.fromFuture(invalidation.get()))
				.onErrorResume(error -> {
					log.warn("Evicting {} from the {} cache failed, it ages out with the TTL: {}", id, CACHE_NAME,
							error.toString());
					return Mono.empty();
				})
				.then();
	}

	/** A freshly scanned index and the node of every container the scan read, by id. */
	public record ScannedIndex(ContainerIndex index, Map<String, CompositionNode> containers) {
	}

	/** The stamp entry as read: its value, or {@code failed} when the cache could not be read (not a missing entry). */
	private record StampRead(Optional<String> value, boolean failed) {

		private static final StampRead FAILED = new StampRead(Optional.empty(), true);

		private static StampRead read(Optional<String> value) {
			return new StampRead(value, false);
		}
	}

	/** The last failed index load and how many failed in a row, which sets the wait before the next one. */
	private record IndexFailure(Instant at, int consecutive) {

		private Duration retryInterval() {
			Duration interval = INDEX_FAILURE_RETRY_INTERVAL;
			for (int failure = 1; failure < consecutive && interval.compareTo(INDEX_FAILURE_MAX_RETRY_INTERVAL) < 0;
					failure++) {
				interval = interval.multipliedBy(2);
			}
			return interval.compareTo(INDEX_FAILURE_MAX_RETRY_INTERVAL) < 0 ? interval : INDEX_FAILURE_MAX_RETRY_INTERVAL;
		}
	}

	/** An index load a container write cancelled; its callers retry once. */
	private static final class SupersededLoadException extends IllegalStateException {

		private SupersededLoadException() {
			super(INDEX_LOAD_SUPERSEDED);
		}
	}

	/** The process-local index copy, when it was adopted, and whether the stamp entry was written to name it. */
	private record LocalCopy(ContainerIndex index, Instant adoptedAt, boolean confirmed) {
	}

	/**
	 * One read in flight: the generation it started under, whether a write has made it stale (completing
	 * {@code superseded}), and its result.
	 */
	private final class InFlight<V> {

		private final long startGeneration;
		private final Sinks.One<V> result = Sinks.one();
		private final Sinks.Empty<Void> superseded = Sinks.empty();
		private volatile boolean stale;

		private InFlight(long startGeneration) {
			this.startGeneration = startGeneration;
		}

		private boolean current() {
			return !stale && generation.get() == startGeneration;
		}

		// runs to the end whoever cancels, so a caller that has its page does not cancel the load for the others; done
		// runs before the callers hear the result, so a read they start next never joins this finished entry
		private void start(Mono<V> sequence, Runnable done) {
			sequence.materialize().subscribe(signal -> {
				done.run();
				if (signal.isOnNext()) {
					result.tryEmitValue(signal.get());
				} else if (signal.isOnError()) {
					result.tryEmitError(signal.getThrowable());
				} else {
					result.tryEmitEmpty();
				}
			});
		}
	}
}
