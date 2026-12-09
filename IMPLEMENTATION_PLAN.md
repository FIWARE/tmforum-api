# Implementation Plan: TMForum - Access Policies - 20 - The cursor memo

## Overview
Add the cursor memo (`ARCHITECTURE.md` § Pagination, cost-control item 2, ticket AP-19) to the enforced page
refill of `PolicyEnforcingEntityRepository`. After it serves a full page, the refill records where the next filtered
offset begins in storage, keyed by subject and query. The next sequential page resumes there, which costs about one
window. Each entry carries evidence that is checked before use, so a stale entry costs a rescan from storage offset
0, never a wrong page. Sequential paging is then no longer capped by `max-scan`, which lifts the AP-12 known
deviation for that case only.

## Design (binding for every step)

**Entry.** `CursorMemo.Entry(int storageOffset, String boundaryId, long generation, String stamp, long validUntil)`
is stored under the key `(memo key, filtered offset F)`:
- `storageOffset` S is the storage index right after the F-th admitted entity (the last item of the page just
  served), so filtered offset F begins at S.
- `boundaryId` is the id of that F-th admitted entity, which sits at storage index S-1.
- `generation` is the process-local write counter and `stamp` is the shared write stamp. Both are read when the
  scan that produced the entry **starts**, so a write during that scan makes the entry stale.
- `validUntil` is `min(scan start + cursor-memo.ttl, subject.expiresAt)`, in epoch millis, using the same rule as
  `CachedDecision`.

The entry must be a Jackson-serialisable record of plain fields, because Redis stores it through
`JacksonObjectSerializer`.

**Memo key.** The memo key is a hex SHA-256 from `CanonicalJson.digest`, so no identity or filter reaches the cache
key space. It covers:
- `subject.identity()` and `subject.credentialFingerprint()`, as in `DecisionKey`. Anonymous callers share one key,
  which is safe because they get identical decisions.
- the list kind (`findEntities` or `findEntitiesPolymorphic`), the entity class name or the `types` string, `ids`,
  `types`, and the `EntityQuery` (filter **and** sort), with `PolicyScope.CATALOG` and `ACTION_READ`.

The cache key is `digest(memo key, F)`. Two keys are reserved:
- `CursorMemo.STAMP_KEY` holds the shared stamp.
- No entry is ever stored for F = 0, because offset 0 always scans from storage offset 0.

**Correctness model.** A memoised page must equal the page that a rescan from storage offset 0 would return on the
current storage contents, using the decisions the decision cache would serve. The memo does not observe the prefix
[0, S) directly. Instead, every change that can move the prefix's admitted count must be detected:

| Change upstream of the boundary | Detected by |
|---|---|
| insert or delete that shifts storage positions | the entity at S-1 no longer has `boundaryId` |
| the boundary entity itself became denied | the boundary is re-decided on resume (normally a cache hit) |
| any create, update or delete of a governed entity through this process (an entity's own policy, or a catalog, category or specification policy it inherits) | `generation` differs from the current local counter |
| the same write through another process sharing the Redis cache | `stamp` differs from the current stamp |
| decision changes the decorator cannot see (PDP-side logic, time-dependent ODRL constraints, a write in a process with its own in-memory cache) | bounded by `cursor-memo.ttl`, the same kind of staleness `decision-ttl` already accepts |

Any mismatch removes the entry and rescans from storage offset 0 with the normal `max-scan` budget. A failing cache
read or write counts as a miss and never fails the list.

Offset pagination is not snapshot-stable, with or without the memo. A client paging during writes can see
duplicates or skips either way, and the memo does not change that.

**Stamp rule.** A governed write increments `generation` and then puts a fresh UUID under `STAMP_KEY`. An entry is
usable when all of the following hold:
- `now < validUntil`,
- `generation` equals the current local counter,
- the current stamp is absent or equal to `entry.stamp`.

"Absent" is safe because the stamp is written with the same TTL as the entries, after any write that could make an
entry stale. So the stamp outlives every entry recorded before that write. If Redis evicts the stamp under
`maxmemory`, other processes' writes can go undetected until the TTL. This is a documented residual.

**Resume mechanics.** Only exact hits are used: offset O is looked up as `(memo key, O)`. A UI pages
O → O + limit, and each served full page records an entry for `O + collected`.

On a hit, the refill:
1. Fetches from S-1, with the normal window plus one entity.
2. Checks that the first item's id equals `boundaryId` and that the item is still admitted. Otherwise the entry is
   stale.
3. Starts with `skipped = F`, so `remaining = limit` and the window is about `limit × overfetch-factor`.

The `max-scan` budget counts from the resume point. A failed verification (one wasted window) is followed by a
full-budget rescan, so one request does at most `window + 1 + max-scan` reads plus the probe.

A page that is short (end of the collection) records nothing. When the boundary entity has no usable id (for
example an ungoverned type in a polymorphic list), nothing is recorded either.

**What stays as it is.**
- `observe` mode and the `limit == null` path never use the memo.
- `total-count: exact` keeps its rule `upstream <= max-scan`. On resume, total = F + collected + admittedBeyond.
- A deep random `offset` without an entry takes today's path and stays bounded by `max-scan`.

**Configuration** (`access-policy.cursor-memo.*`, nested `@ConfigurationProperties("cursor-memo")` in
`AccessPolicyProperties`):
- `enabled` (default `true`). It is read per call, like `mode`, so ITs and unit tests can compare memo on and off.
- `ttl` (default `300s`, must be positive). Sequential paging must reach the next page within this time.

The new keys go into the typed-key list of `AccessPolicyConfigurationGuard`.

**Cache.** Micronaut cache `cursor-memo` (`CursorMemo.CACHE_NAME`), declared next to `decisions` in every
`application-in-memory.yaml` and `application-redis.yaml`, main and test (76 files today: find them with
`git grep -l "decisions:" -- '*application-*.yaml'`):
- In-memory: `maximumSize: 10000` and `expire-after-write: ${access-policy.cursor-memo.ttl:300s}`.
- Redis: the same `expire-after-write` and `value-serializer: io.micronaut.jackson.serialize.JacksonObjectSerializer`
  (`DecisionCache.VALUE_SERIALIZER`).

A shared cache, not a module-local map, so that sequential paging across replicas behind a load balancer still hits
with Redis. Like `DecisionCache`, the bean is `@Context` and fails startup when the cache is not configured.

## Steps

### Step 1: `CursorMemo` component, configuration and cache declarations
Add the memo itself, without any caller yet.

- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/CursorMemo.java`:
  - Annotate it `@Context` and `@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`, and
    make it implement `EntityChangeListener`.
  - Constructor: `(AccessPolicyProperties, PolicyCarriers, CacheManager<?>, Clock)`, with an `@Inject` overload
    using `Clock.systemUTC()`. It fails with `ConfigurationException` when `cursor-memo` is missing, exactly like
    `DecisionCache`.
  - API, all reactive and never erroring:
    - `MemoKey key(Subject, String listKind, String resourceTypes, EntityQuery, String ids, String types)`
    - `Mono<Start> start()`: captures the generation, the stamp and the scan start time before a scan.
    - `Mono<Entry> lookup(MemoKey, int filteredOffset)`: empty on a miss, an invalid entry or a cache error. An
      expired or stale entry is also invalidated.
    - `Mono<Void> record(MemoKey, int filteredOffset, int storageOffset, String boundaryId, Start, Subject)`
    - `Mono<Void> invalidate(MemoKey, int filteredOffset)`
    - `Mono<Void> entityChanged(URI id)`: increments the generation and writes a new stamp, only for a governed type
      segment (`PolicyCarriers.typeSegment`, `GovernedEntityTypes`). Writes of ungoverned types leave the memo
      alone, so order traffic never breaks paging.
  - Keep `Entry`, `MemoKey` (record of the hex digest) and `Start` as small records, either nested or in their own
    files. Named constants only, no magic strings for key parts.
- `AccessPolicyProperties`: add the nested `CursorMemo` properties (`enabled`, `ttl`) with
  `DEFAULT_CURSOR_MEMO_TTL = Duration.ofSeconds(300)`. Add the keys to `AccessPolicyConfigurationGuard`, which
  rejects a non-positive `ttl`.
- Declare the `cursor-memo` cache in all 76 `application-{in-memory,redis}.yaml` files, as described under Cache
  above, with a one-line comment in the style of the `decisions` entry. Also update
  `access-policy/src/test/.../TestCaches.java` (and any test context helper that lists the caches) so that context
  tests still start.
- `CursorMemoTest` (`access-policy/src/test/...`), parameterized where possible:
  - a hit
  - a miss
  - F = 0 is never stored
  - expiry at `validUntil`, and at token `expiresAt` when that is earlier
  - generation mismatch after `entityChanged` on a governed id, no change for an ungoverned id
  - stamp mismatch written by a second `CursorMemo` on the same `CacheManager` (simulating another process)
  - an absent stamp is accepted
  - key separation: identity, credential fingerprint, filter, sort, ids, types and list kind each change the key
  - a failing cache read or write is a miss
  - a missing cache fails construction
  - `Entry` survives a round trip through `JacksonObjectSerializer`
- Extend `AccessPolicyPropertiesTest` (the guard's tests) with the new keys and the non-positive `ttl` rejection.

Acceptance: `mvn test -pl access-policy` is green, and `mvn install -DskipTests -DskipITs` builds every module.
`PolicyEnforcingEntityRepositoryContextTest` (or the closest context test) shows the bean starts when
`access-policy.enabled=true` and does not exist when it is off.

### Step 2: Resumable `PageRefill`
Teach the pure refill to start from a memo entry and to report where the page ended. There is no memo dependency
in this step.

- `PageRefill.fill(...)` gets an optional `Resume(int filteredOffset, int storageOffset, String boundaryId)` input
  and an `idOf` function (`Function<T, Optional<String>>`). Its result gains a `Continuation(int filteredOffset, int
  storageOffset, String boundaryId)`. Return a small `RefillResult<T>(PagedResult<T> page, Optional<Continuation>
  next)` record and keep a thin overload with the old signature for existing callers and tests.
- Track the storage index of every decided item, for example by deciding `(index, item)` pairs through `admitted`
  while keeping `flatMapSequential` order. `count` can then remember the index and id of the last collected item.
  The continuation is `(offset + collected.size(), lastIndex + 1, lastId)`, produced only when the page is full and
  the last item's id is present.
- With a `Resume`:
  - `scanned` starts at `storageOffset - 1` and `skipped` at `filteredOffset`.
  - The first window is one entity larger, and its first item is the boundary. It is verified against
    `boundaryId` and re-admitted, but it is neither counted nor collected.
  - On a mismatch, an absent item, or a denied boundary, the refill errors with a package-private
    `StaleResumeException`, before anything is collected or any error of the page is raised.
  - The budget counts from the resume point.
- `PageRefillTest` (parameterized):
  - a resumed page equals the page a fresh refill from 0 returns, over several admit patterns, limits and window
    sizes
  - each verification failure (shifted boundary, deleted boundary, denied boundary) raises
    `StaleResumeException`
  - the continuation is absent on a short page and present with the right values on a full page, including under
    `exact` counting where windows run past the page
  - a resumed refill past `max-scan` storage entities succeeds

Acceptance: `mvn test -pl access-policy` is green, and the existing `PageRefillTest` cases are unchanged.

### Step 3: Wire the memo into `PolicyEnforcingEntityRepository`
- Inject `CursorMemo`. In `enforced(...)` (enforce mode, `limit != null`, `cursor-memo.enabled` read per call):
  1. Build the `MemoKey` in `list(...)` on the request thread, where the subject is known. `findEntities` and
     `findEntitiesPolymorphic` pass their list kind, types, query, ids and types through to `list`.
  2. Call `memo.start()` before any fetch.
  3. If `offset > 0`, call `memo.lookup(key, offset)`. On a hit, run `PageRefill.fill` with the `Resume`. On
     `StaleResumeException`, invalidate the entry, log one `DEBUG` line (path, offset, limit; never the filter or
     the identity), and rerun the refill from 0 with a fresh `Start`.
  4. On success with a continuation, `memo.record(...)` and then return the page. A record failure is swallowed.
- `idOf` for the refill is `policyCarriers.idOf(entity).id()`, mapped to a string, or empty for an ungoverned or
  unusable entity.
- Direct writes (`createDomainEntity`, `updateDomainEntity`, `deleteDomainEntity`) also call
  `memo.entityChanged(id)` after the write commits, next to `compositionCache.evict`. API writes reach it through
  `EntityChangeListener`.
- Extend `PolicyEnforcingEntityRepositoryTest`:
  - a sequential page is served from one delegate call
  - a stale entry rescans and returns the unmemoised page
  - observe mode and `limit == null` never touch the memo
  - `cursor-memo.enabled=false` behaves exactly as before
  - two subjects never share an entry
  - a direct governed write invalidates
- Add a nested group to `CursorMemoTest` that drives the decorator end to end. It uses a counting fake delegate over
  **10 000** offerings with every other one admitted, `limit` 100, `overfetch-factor` 2, `max-window` 1000,
  `max-scan` 1000, and `total-count: omit`:
  - Paging front to back with the memo serves all 50 pages and issues exactly one delegate call per page. Assert
    the exact count, plus an upper bound derived from the bounds, as named constants.
  - With `cursor-memo.enabled=false`, the same walk fails with `ScanBudgetExhaustedException` at the first page
    past `max-scan`.
  - A write in the middle of the walk causes one rescan, and the pages still equal those of a fresh walk.

Acceptance: `mvn test -pl access-policy` is green, including the ArchUnit tests (`DomainBoundaryTest`,
`StorageAdapterInjectionTest`).

### Step 4: Paging IT asserting the delegate-call count
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyCursorMemoIT.java`, modelled on
  `AccessPolicyScanBudgetIT` and `AccessPolicyPaginationIT`, using `AccessPolicyTestSupport` and
  `StubPolicyDecisionPoint`:
  - Use a small `max-scan` (for example 10) and a shared fixture of about 60 offerings, half of them denied
    for the IT's subject.
  - Page front to back with `limit` 5. Every page answers `200`, including the pages that begin past `max-scan`
    storage entities. Their concatenation equals the permitted set in storage order, and no id appears twice.
  - A direct request with a deep `offset` that has no memo entry still answers `400` (the unchanged random-offset
    path).
  - With `access-policy.cursor-memo.enabled=false`, flipped on the properties bean, the deep sequential page
    answers `400` again.
  - After an offering is created mid-walk, the next page is still correct, which proves the rescan path.
  - Runs on every backend.
- The call-count assertion uses `BrokerRequestRecorder` (enabled through
  `test.broker-request-recorder.enabled=true`). It counts only list requests (`.../entities` without an id path
  segment) and asserts a bounded number per page, for example at most 2. Gate that one test so it runs only on the
  NGSI-LD backends, with `BrokerOnly` / `StorageTags`, because PostgreSQL has no broker requests to count.
- Make sure the new IT does not break the following IT classes: shared fixtures are removed by the next class's
  cleanup, as in `AccessPolicyScanBudgetIT`.

Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCursorMemoIT -DskipTests` is green on
`orion-ld`, and also with `-Dcache=redis` (to cover entry serialisation) and `-Dbroker=postgresql`.
`AccessPolicyPaginationIT` and `AccessPolicyScanBudgetIT` stay green.

### Step 5: Documentation
Update `doc/access-policies/`:
- `ARCHITECTURE.md`:
  - § Pagination item 2: describe what was built, namely the entry, the key, verification, the correctness model
    table and the stamp rule.
  - § Scan budget: a page past about `max-scan` storage entities is reachable by sequential paging, and still
    answers `400` for a random deep `offset` without an entry. Add the `window + 1 + max-scan` per-request bound.
  - The "accepted risk until AP-19 and AP-20" paragraph: the memo **does not close** either oracle. The `400`
    channel moves from "the whole match set exceeds `max-scan`" to "the matches after the last memoised boundary
    exceed `max-scan`", and the `exact` header rule is unchanged. Both channels remain until AP-20. The memo's
    storage offsets are never exposed to the client.
  - § Caching table row: key (subject identity + credential fingerprint + query digest + filtered offset),
    invalidation (`ttl`, token expiry, local generation, shared stamp, boundary check).
  - Configuration table: rows for `cursor-memo.enabled` and `cursor-memo.ttl`.
  - Note the Redis-eviction and separate-in-memory-process residuals.
- `TICKETS.md`:
  - AP-12 known deviation: lifted for sequential paging by AP-19, and still present for a random deep offset.
  - AP-12 residual risk: rewrite the last sentence, which says AP-19 reduces the risk, to the oracle shift above.
  - AP-19: list what shipped and its tests.
- `USE_CASES.md` UC-12 "Past the scan bound": sequential paging works past `max-scan`, and a deep random offset
  answers `400`.
- `AGENTS.md` (repo root): in the `access-policy/` line, mention `CursorMemo` (cache `cursor-memo`, declared in
  every `application-{in-memory,redis}.yaml`, main and test) and `PageRefill` resume.

Acceptance: the docs agree with the code (property names, defaults, cache name), and no remaining text says that a
sequential page past `max-scan` answers `400`.
