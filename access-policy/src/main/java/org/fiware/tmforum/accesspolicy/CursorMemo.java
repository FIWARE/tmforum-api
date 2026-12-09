package org.fiware.tmforum.accesspolicy;

import io.micronaut.cache.AsyncCache;
import io.micronaut.cache.CacheManager;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.storage.EntityChangeListener;
import org.fiware.tmforum.storage.query.EntityQuery;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@value #CACHE_NAME} cache: per subject and query, where filtered offset F begins in storage, so a sequential
 * page resumes there instead of rescanning from 0. Entries carry write and time evidence checked on every lookup, see
 * doc/access-policies/ARCHITECTURE.md § Pagination. Eager, so a missing cache fails the startup. Never errors.
 */
@Slf4j
@Context
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class CursorMemo implements EntityChangeListener {

	public static final String CACHE_NAME = "cursor-memo";
	/** Holds the shared write stamp; never a hex digest, so no entry key collides with it. */
	public static final String STAMP_KEY = "#cursor-memo-stamp";

	private static final String NO_CACHE_CONFIGURED = "No cache configured for name: ";
	private static final String IDENTITY = "identity";
	private static final String FINGERPRINT = "fingerprint";
	private static final String LIST_KIND = "listKind";
	private static final String RESOURCE_TYPES = "resourceTypes";
	private static final String IDS = "ids";
	private static final String TYPES = "types";
	private static final String QUERY = "query";
	private static final String SCOPE = "scope";
	private static final String ACTION = "action";
	private static final String MEMO = "memo";
	private static final String FILTERED_OFFSET = "filteredOffset";

	private final AccessPolicyProperties properties;
	private final AsyncCache<?> cache;
	private final Clock clock;
	private final String instance = UUID.randomUUID().toString();
	private final AtomicLong generation = new AtomicLong();

	/** Takes the guard first, so an invalid configuration fails on its message. */
	@Inject
	public CursorMemo(AccessPolicyConfigurationGuard guard, AccessPolicyProperties properties,
			CacheManager<?> cacheManager) {
		this(properties, cacheManager, Clock.systemUTC());
	}

	CursorMemo(AccessPolicyProperties properties, CacheManager<?> cacheManager, Clock clock) {
		this.properties = properties;
		// Caffeine's dynamic cache manager would otherwise create an unconfigured cache silently
		if (!cacheManager.getCacheNames().contains(CACHE_NAME)) {
			throw new ConfigurationException(NO_CACHE_CONFIGURED + CACHE_NAME);
		}
		this.cache = cacheManager.getCache(CACHE_NAME).async();
		this.clock = clock;
	}

	/** The memo key of one list request; a hex digest, so no identity or filter reaches the cache's key space. */
	public MemoKey key(Subject subject, String listKind, String resourceTypes, EntityQuery query, String ids,
			String types) {
		Objects.requireNonNull(subject, "subject");
		Map<String, Object> parts = new LinkedHashMap<>();
		parts.put(IDENTITY, subject.identity());
		parts.put(FINGERPRINT, subject.credentialFingerprint());
		parts.put(LIST_KIND, listKind);
		parts.put(RESOURCE_TYPES, resourceTypes);
		parts.put(IDS, ids);
		parts.put(TYPES, types);
		parts.put(QUERY, QueryKeyEncoding.encode(query));
		parts.put(SCOPE, PolicyScope.CATALOG.value());
		parts.put(ACTION, PolicyDecider.ACTION_READ);
		return new MemoKey(CanonicalJson.digest(parts));
	}

	/** The evidence a scan records, taken before its first fetch; an unreadable stamp reads as absent. */
	public Mono<Start> start() {
		return Mono.defer(() -> {
			long startedAt = clock.millis();
			long currentGeneration = generation.get();
			return stamp().map(stamp -> new Start(instance, currentGeneration, stamp.orElse(null), startedAt))
					.onErrorResume(error -> {
						logFailure("Reading", STAMP_KEY, error);
						return Mono.just(new Start(instance, currentGeneration, null, startedAt));
					});
		});
	}

	/** The usable entry for {@code filteredOffset}; empty otherwise. An expired or stale entry is also invalidated. */
	public Mono<Entry> lookup(MemoKey key, int filteredOffset) {
		if (filteredOffset <= 0) {
			return Mono.empty();
		}
		String entryKey = entryKey(key, filteredOffset);
		return Mono.defer(() -> Mono.fromFuture(cache.get(entryKey, Entry.class)))
				.flatMap(Mono::justOrEmpty)
				.flatMap(entry -> stamp().flatMap(stamp -> usable(entry, stamp.orElse(null))
						? Mono.just(entry)
						: remove(entryKey).then(Mono.<Entry>empty())))
				.onErrorResume(error -> {
					logFailure("Reading", entryKey, error);
					return Mono.empty();
				});
	}

	/**
	 * Stores where {@code filteredOffset} begins. {@code prefixSince} is the start of the scan from offset 0 the prefix
	 * rests on: the start's own time for such a scan, the resumed entry's for a resumed one. Expired entries are dropped.
	 */
	public Mono<Void> record(MemoKey key, int filteredOffset, int storageOffset, String boundaryId, Start start,
			long prefixSince, Subject subject) {
		if (filteredOffset <= 0 || boundaryId == null) {
			return Mono.empty();
		}
		return Mono.defer(() -> {
			long validUntil = validUntil(prefixSince, subject);
			if (clock.millis() >= validUntil) {
				return Mono.empty();
			}
			Entry entry = new Entry(storageOffset, boundaryId, start.instance(), start.generation(), start.stamp(),
					prefixSince, validUntil);
			String entryKey = entryKey(key, filteredOffset);
			return Mono.fromFuture(cache.put(entryKey, entry))
					.onErrorResume(error -> {
						logFailure("Writing", entryKey, error);
						return Mono.empty();
					})
					.then();
		});
	}

	/** Drops the entry for {@code filteredOffset}. */
	public Mono<Void> invalidate(MemoKey key, int filteredOffset) {
		return remove(entryKey(key, filteredOffset));
	}

	/**
	 * Makes every entry recorded so far stale when {@code id} is of a governed type, {@code additional-governed-types}
	 * included: the local generation moves at once, other instances see the new stamp once its put lands.
	 */
	@Override
	public Mono<Void> entityChanged(URI id) {
		return Mono.defer(() -> {
			if (id == null || PolicyCarriers.typeSegment(id.toString())
					.filter(properties.governedTypes()::contains).isEmpty()) {
				return Mono.empty();
			}
			generation.incrementAndGet();
			return Mono.defer(() -> Mono.fromFuture(cache.put(STAMP_KEY, UUID.randomUUID().toString())))
					.onErrorResume(error -> {
						logFailure("Writing", STAMP_KEY, error);
						return Mono.empty();
					})
					.then();
		});
	}

	// another instance's generation counts differently, so only the shared stamp carries its writes
	private boolean usable(Entry entry, String currentStamp) {
		if (clock.millis() >= entry.validUntil()) {
			return false;
		}
		if (instance.equals(entry.instance()) && entry.generation() != generation.get()) {
			return false;
		}
		return currentStamp == null || currentStamp.equals(entry.stamp());
	}

	// same bound as CachedDecision, but measured from the walk origin rather than the recording scan
	private long validUntil(long prefixSince, Subject subject) {
		Duration lifetime = min(properties.getCursorMemo().getTtl(), properties.getDecisionTtl());
		long bound = prefixSince + lifetime.toMillis();
		return subject != null && subject.expiresAt() != null
				? Math.min(bound, subject.expiresAt().toEpochMilli())
				: bound;
	}

	private static Duration min(Duration first, Duration second) {
		return first.compareTo(second) <= 0 ? first : second;
	}

	private Mono<Optional<String>> stamp() {
		return Mono.defer(() -> Mono.fromFuture(cache.get(STAMP_KEY, String.class)));
	}

	private Mono<Void> remove(String entryKey) {
		return Mono.defer(() -> Mono.fromFuture(cache.invalidate(entryKey)))
				.onErrorResume(error -> {
					logFailure("Invalidating", entryKey, error);
					return Mono.empty();
				})
				.then();
	}

	private static String entryKey(MemoKey key, int filteredOffset) {
		Map<String, Object> parts = new LinkedHashMap<>();
		parts.put(MEMO, key.value());
		parts.put(FILTERED_OFFSET, filteredOffset);
		return CanonicalJson.digest(parts);
	}

	private static void logFailure(String operation, String key, Throwable error) {
		log.warn("{} the cursor memo at {} failed, treating it as a miss: {}", operation, key, error.toString());
	}

	/** One request's memo key: a hex SHA-256 over subject, list and query. */
	public record MemoKey(String value) {

		public MemoKey {
			Objects.requireNonNull(value, "value");
		}
	}

	/** Write evidence and start time of one scan, taken before its first fetch; {@code stamp} is null when absent. */
	public record Start(String instance, long generation, String stamp, long startedAt) {
	}

	/**
	 * Filtered offset F begins at storage index {@code storageOffset}, right after {@code boundaryId}. Epoch millis
	 * throughout. Plain components, so Jackson binds it for the Redis backend.
	 */
	public record Entry(int storageOffset, String boundaryId, String instance, long generation, String stamp,
			long prefixSince, long validUntil) {
	}
}
