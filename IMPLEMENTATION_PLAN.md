# Implementation Plan: TMForum - Access Policies - 20 - The cursor memo

## Overview
Add the cursor memo (`ARCHITECTURE.md` § Pagination, cost-control item 2, ticket AP-19) to the enforced page
refill of `PolicyEnforcingEntityRepository`. After it serves a full page, the refill records where the next filtered
offset begins in storage, keyed by subject and query. The next sequential page resumes there, which costs about one
window. Each entry carries evidence that is checked before use, so a stale entry costs a rescan from storage offset
0, never a wrong page. Sequential paging is then no longer capped by `max-scan` while no governed entity is
written, which lifts the AP-12 known deviation for that case only. Any governed write anywhere in the cluster makes
every entry recorded before it stale, so the next deep sequential page falls back to the `max-scan` bound (and
answers `400` past it) until the client restarts from offset 0, which rebuilds the entries. On an active catalog
this is the common case, and the docs (Step 5) must say so.

## Design (binding for every step)

**Entry.** `CursorMemo.Entry(int storageOffset, String boundaryId, String instance, long generation, String stamp,
long prefixSince, long validUntil)` is stored under the key `(memo key, filtered offset F)`:
- `storageOffset` S is the storage index right after the F-th admitted entity (the last item of the page just
  served), so filtered offset F begins at S.
- `boundaryId` is the id of that F-th admitted entity, which sits at storage index S-1.
- `instance` is the recording `CursorMemo`'s id, a random UUID drawn once per bean (so once per process).
- `generation` is that instance's process-local write counter and `stamp` is the shared write stamp. Both are read
  when the scan that produced the entry **starts**, so a write during that scan makes the entry stale. The
  generation means something only to the instance that recorded it (see the Stamp rule).
- `prefixSince` is the start time (epoch millis) of the **walk origin**: the scan from storage offset 0 that first
  decided the prefix [0, S). A scan from 0 records its own start. A resumed scan decides only [S_prev - 1, S) and
  carries the prefix count of the entry it resumed from, so it records that entry's `prefixSince`, never its own
  start. The time evidence therefore chains the way the stamp and the generation do (see Chaining below).
- `validUntil` is `min(prefixSince + cursor-memo.ttl, prefixSince + decision-ttl, subject.expiresAt)`, in epoch
  millis, using the same rule as `CachedDecision` but measured from the walk origin, not from the recording scan.
  No memoised prefix count is used later than `min(ttl, decision-ttl)` after the oldest scan it rests on, however
  many pages were chained since. The admit path sees only the `AccessDecision`, not when a cached decision was made,
  so the origin scan may use a decision cached almost `decision-ttl` before it started. A memoised count can
  therefore rest on a decision up to about **2 × `decision-ttl`** old, against `decision-ttl` for a rescan through
  the decision cache. This bound now holds for the whole prefix of every entry, chained or not. It is accepted and
  documented (Step 5); it is not narrowed by threading the cache's expiry through the admit path.

**Chaining.** A deep sequential walk is a chain of entries, each recorded by a scan that resumed from the previous
one. Every piece of evidence must cover the whole prefix, not only the window the recording scan decided:
- `stamp` and `generation`: a hit requires them to be unchanged since the resumed entry was recorded, and `start()`
  runs before `lookup`, so the values the resumed scan records are those of the walk origin unless a write landed
  in between, in which case the new entry is already stale. They chain without extra rules.
- time: `prefixSince` is carried over as described above, so `validUntil` of every chained entry is measured from
  the walk origin.

The consequence, stated in Step 5: memoised pages past the `max-scan` reach must all be served within
`min(ttl, decision-ttl)` (default 60 s) of the last scan from offset 0, that is of the last page a rescan could still
reach. A miss inside that reach rescans from 0 and starts a new origin. A deep page requested after the lifetime has
run out finds no usable entry, falls back to the `max-scan` bound and answers `400`, and the client restarts from
offset 0, as after a governed write. A scripted walk (one delegate call per page) finishes well within the default;
a human clicking through more than `max-scan` entities may not, and raising the lifetime means raising
`decision-ttl` too, which accepts staler decisions everywhere. Decoupling `cursor-memo.ttl` from the `decision-ttl`
cap was considered and rejected: it would let a prefix count rest on decisions older than the decision cache itself
allows, which the previous review round ruled out.

The entry must be a Jackson-serialisable record of plain fields, because Redis stores it through
`JacksonObjectSerializer`.

**Memo key.** The memo key is a hex SHA-256 from `CanonicalJson.digest`, so no identity or filter reaches the cache
key space. It covers:
- `subject.identity()` and `subject.credentialFingerprint()`, as in `DecisionKey`. Anonymous callers share one key,
  which is safe because they get identical decisions.
- the list kind (`findEntities` or `findEntitiesPolymorphic`), the entity class name or the `types` string, `ids`,
  `types`, and the `EntityQuery` (filter **and** sort), with `PolicyScope.CATALOG` and `ACTION_READ`.

`CanonicalJson.digest` takes only JSON-shaped maps, never records, so the `EntityQuery` is first encoded into one by
a package-private `QueryKeyEncoding` (or a static method of `CursorMemo`). The encoding is injective and spelled out
here, so that two different queries never share a key:
- the query: `{"queryClass": queryClass.getName(), "filter": <node or null>, "sort": [<sort key>, ...]}`.
- a filter node, chosen by an exhaustive `switch` over the sealed `QueryFilter` (a new variant fails to compile), each
  with an explicit `kind` discriminator:
  - `{"kind": "comparison", "attribute": <attribute>, "operator": operator.name(), "valueType": valueType.name(),
    "values": [v1, v2, ...]}`, the values as a JSON list in their order, never joined into one string;
  - `{"kind": "allOf", "filters": [<node>, ...]}` and `{"kind": "anyOf", "filters": [<node>, ...]}`.
- an attribute: `{"segments": [s1, s2, ...], "declared": true|false}`.
- a sort key: `{"attribute": <attribute>, "valueType": valueType.name() or null, "descending": true|false}`.

The outer key map holds the subject parts, the list kind, the resource types, `ids`, `types` (null kept as null,
which `CanonicalJson` tells apart from an absent entry), the encoded query (or null), the scope and the action, each
under a named constant.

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
| any create, update or delete of a governed entity through this process (an entity's own policy, or a catalog, category or specification policy it inherits; governed means a type in `properties.governedTypes()`, so `additional-governed-types` included) | for an entry this instance recorded, `generation` differs from the current local counter; for any entry, `stamp` differs once the stamp put lands |
| the same write through another process sharing the Redis cache | `stamp` differs from the current stamp |
| decision changes the decorator cannot see (PDP-side logic, time-dependent ODRL constraints, a write in a process with its own in-memory cache) | bounded by `validUntil`, which is never later than `min(ttl, decision-ttl)` after `prefixSince`, the start of the walk origin's scan from offset 0 (carried over by every chained entry); with a decision the origin scan took from `DecisionCache`, the memoised prefix rests on a verdict up to about 2 × `decision-ttl` old (residual, documented in Step 5) |
| writes that bypass the API entirely (another NGSI-LD client writing to the broker, a manual SQL change) | positional shifts by the boundary check; a policy change in the prefix without a net shift only by `validUntil`, measured from `prefixSince` as above (residual, documented in Step 5) |
| a transient decision in the producing scan (a `PDP_FAILURE` admitted under `fail-open`) | not possible: such a scan records no entry (see Recording below) |

Any mismatch removes the entry and rescans from storage offset 0 with the normal `max-scan` budget. A failing cache
read or write counts as a miss and never fails the list.

The generation and the stamp are global, not per entry. A governed write therefore makes **every** entry of every
subject stale, and the rescan from offset 0 cannot reach a page that begins past `max-scan` storage entities: that
page answers `400`, exactly as without the memo. The client recovers by paging again from offset 0, which records
fresh entries. Per-type or per-entry write evidence could narrow this, but it needs the inheritance graph of the
policy carriers and is out of scope for this ticket.

**Recording.** An entry is recorded only from a scan whose decisions are all reproducible: if any decision in the
producing scan (the boundary re-decision included) has source `PDP_FAILURE`, nothing is recorded. Under `fail-open`
such a grant is not a verdict, and `DecisionCache` refuses to cache it for the same reason; a prefix count built on
it would keep shifting pages after the PDP recovers. Under fail-closed a `PDP_FAILURE` already ends the list. The
other non-`POLICY` sources (`DEFAULT`, `UNREADABLE_POLICY`, `ENTITY_UNRENDERABLE`) are functions of the stored data,
so the write evidence above covers them.

Offset pagination is not snapshot-stable, with or without the memo. A client paging during writes can see
duplicates or skips either way, and the memo does not change that.

**Stamp rule.** A governed write increments `generation` and then puts a fresh UUID under `STAMP_KEY`. An entry is
usable when all of the following hold:
- `now < validUntil`,
- if `entry.instance` equals the local instance id: `generation` equals the current local counter. An entry from
  another instance (another replica on the same Redis cache) is never compared by generation, because the two
  counters are unrelated; the stamp alone carries that instance's writes and this one's,
- the current stamp is absent or equal to `entry.stamp`.

Only an entry that fails one of these is invalidated. In particular, `lookup` never deletes another instance's entry
over a generation difference, so replica B cannot evict an entry that replica A still serves. The local generation
check exists for the window between a local write and its stamp put, and for a stamp put that fails.

"Absent" is safe because the stamp is written with the cache's `expire-after-write` (`cursor-memo.ttl`), which is
at least every entry's lifetime, after any write that could make an entry stale. So the stamp outlives every entry
recorded before that write. Two failures leave other instances' entries undetected until their `validUntil`, and
both are documented residuals:
- Redis evicts the stamp under `maxmemory`;
- the stamp `put` on a write fails (a Redis error or timeout), which `entityChanged` swallows like any cache error.
The writing instance itself is still covered by its generation.

**Resume mechanics.** Only exact hits are used: offset O is looked up as `(memo key, O)`. A UI pages
O → O + limit, and each served full page records an entry for `O + collected`.

On a hit, the refill:
1. Starts with `scanned = S - 1` (the absolute storage index, as `windowSize()` already treats it), `skipped = F`
   and `budget = (S - 1) + 1 + max-scan`. The boundary is one read of the budget, and `max-scan` reads remain for
   the payload.
2. Fetches its first window from S-1 with size `min(window + 1, max(max-window, limit), budget - scanned)`, where
   `window` is the normal `windowSize()` (`remaining × overfetch-factor`, floored at `limit`). The boundary is part
   of the window: when the cap applies, the payload shrinks by one. With `limit <= max-window` (the normal case) no
   fetch asks for more than `max-window` (the backend's page cap); the existing `limit` floor stays unchanged.
3. Checks that the first item's id equals `boundaryId` and that the item is still admitted, before any other item
   of the window is decided. The boundary's decision is not audited (see Step 3, Audit). If either check fails, the
   entry is stale and nothing of the window has been decided or audited. Otherwise the boundary is neither
   counted nor collected, and `remaining = limit`.

A resumed scan that spends its budget before the page is full raises the existing `ScanBudgetExhaustedException`,
but with `bounds.maxScan()` as its budget, never the absolute index `(S - 1) + 1 + max-scan`. The exception documents
`budget()` as `max-scan` entities read, and `ScanBudgetExhaustedExceptionHandler` logs that number as the scan
budget operators should raise. `PageRefill` therefore keeps the absolute limit in its own field.

A failed verification costs one window of at most `max-window` reads and is followed by a full-budget rescan from 0,
so one request does at most `max-window + max-scan` reads plus the probe.

A page that is short (end of the collection) records nothing. When the boundary entity has no usable id (for
example an ungoverned type in a polymorphic list), or the scan saw a `PDP_FAILURE` decision, nothing is recorded
either.

**What stays as it is.**
- `observe` mode and the `limit == null` path never use the memo.
- `total-count: exact` keeps its rule `upstream <= max-scan`. On resume, total = F + collected + admittedBeyond.
- A deep random `offset` without an entry takes today's path and stays bounded by `max-scan`.
- Because `cursor-memo.enabled` defaults to `true`, an existing test that pages sequentially up to the `max-scan`
  edge and expects `400` on the next sequential page now gets a memo hit and `200`. Such a test checks the AP-12
  bound, not the memo, so it turns the memo off (`access-policy.cursor-memo.enabled=false`) rather than changing its
  expectation. The known case is the degraded case of `AccessPolicyPaginationIT` (Step 4); Steps 3 and 4 check the
  unit tests and ITs for others.

**Configuration** (`access-policy.cursor-memo.*`, nested `@ConfigurationProperties("cursor-memo")` in
`AccessPolicyProperties`):
- `enabled` (default `true`). It is read per call, like `mode`, so ITs and unit tests can compare memo on and off.
- `ttl` (default `60s`, equal to the `decision-ttl` default, must be positive). It bounds the age of a memoised
  prefix, measured from the walk origin (`prefixSince`), not the gap between two pages: every memoised page must be
  served within `min(ttl, decision-ttl)` of the last scan from offset 0 (see Chaining). A larger `ttl` has no
  effect beyond `decision-ttl`.

The new keys go into the typed-key list of `AccessPolicyConfigurationGuard`.

**Cache.** Micronaut cache `cursor-memo` (`CursorMemo.CACHE_NAME`), declared next to `decisions` in every
`application-in-memory.yaml` and `application-redis.yaml`, main and test (76 files today: find them with
`git grep -l "decisions:" -- '*application-*.yaml'`):
- In-memory: `maximumSize: 10000` and `expire-after-write: ${access-policy.cursor-memo.ttl:60s}`.
- Redis: the same `expire-after-write` and `value-serializer: io.micronaut.jackson.serialize.JacksonObjectSerializer`
  (`DecisionCache.VALUE_SERIALIZER`).

A shared cache, not a module-local map, so that sequential paging across replicas behind a load balancer still hits
with Redis. This relies on the instance rule above: a replica accepts another replica's entry on the stamp alone. Like `DecisionCache`, the bean is `@Context` and fails startup when the cache is not configured.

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
    - `Mono<Start> start()`: captures the instance id, the generation, the stamp and the scan start time before a
      scan.
    - `Mono<Entry> lookup(MemoKey, int filteredOffset)`: empty on a miss, an invalid entry or a cache error. An
      expired or stale entry is also invalidated.
    - `Mono<Void> record(MemoKey, int filteredOffset, int storageOffset, String boundaryId, Start, long
      prefixSince, Subject)`: the caller passes `start.startedAt()` for a scan from 0 and the resumed entry's
      `prefixSince` for a resumed scan. `validUntil` is derived from `prefixSince`; an entry already expired at
      record time is not stored.
    - `Mono<Void> invalidate(MemoKey, int filteredOffset)`
    - `Mono<Void> entityChanged(URI id)`: increments the generation and writes a new stamp, only when the id's type
      segment (`PolicyCarriers.typeSegment`) is in `properties.governedTypes()`, that is `GovernedEntityTypes.ALL`
      plus `access-policy.additional-governed-types`, the same test as `GovernedExternalReferences.validatesLocally`.
      Not `GovernedEntityTypes` alone and not `PolicyCarriers.isGovernedId`, which knows only the carriers
      registered in this module: a type governed by a third-party carrier must move the memo too. Writes of
      ungoverned types leave the memo alone, so order traffic never breaks paging.
  - The `EntityQuery` encoding of the Memo key section (kind discriminators, value lists, sort keys,
    `queryClass.getName()`).
  - Keep `Entry`, `MemoKey` (record of the hex digest) and `Start` as small records, either nested or in their own
    files. Named constants only, no magic strings for key parts.
- `AccessPolicyProperties`: add the nested `CursorMemo` properties (`enabled`, `ttl`) with
  `DEFAULT_CURSOR_MEMO_TTL = DEFAULT_DECISION_TTL`. Add the keys to `AccessPolicyConfigurationGuard`, which
  rejects a non-positive `ttl`.
- Declare the `cursor-memo` cache in all 76 `application-{in-memory,redis}.yaml` files, as described under Cache
  above, with a one-line comment in the style of the `decisions` entry. Also update
  `access-policy/src/test/.../TestCaches.java` (and any test context helper that lists the caches) so that context
  tests still start.
- `CursorMemoTest` (`access-policy/src/test/...`), parameterized where possible:
  - a hit
  - a miss
  - F = 0 is never stored
  - expiry at `validUntil`: at `ttl`, at `decision-ttl` when that is shorter, and at token `expiresAt` when that
    is earlier still, each measured from `prefixSince`
  - chained expiry (parameterized over `ttl` < `decision-ttl` and the reverse): an entry recorded at origin + 50 s
    with the resumed entry's `prefixSince` = origin expires at origin + `min(ttl, decision-ttl)`, not 50 s later;
    an entry whose `prefixSince` is already past its lifetime at record time is not stored
  - generation mismatch after `entityChanged` on a governed id, no change for an ungoverned id
  - with `additional-governed-types` configured, a write to that type invalidates the memo (generation and stamp
    move), although no carrier in the test context governs it
  - stamp mismatch written by a second `CursorMemo` on the same `CacheManager` (simulating another process)
  - cross-instance hit: memo A sees a governed write (its generation moves past B's), then records an entry, and
    memo B on the same `CacheManager` gets a hit for it; after B's lookup, A still gets a hit (B did not
    invalidate it)
  - an entry of the local instance with an old generation is a miss and is invalidated, even with an unchanged stamp
    (the stamp put failed)
  - an absent stamp is accepted
  - key separation: identity, credential fingerprint, filter, sort, ids, types and list kind each change the key;
    so do `AllOf` vs `AnyOf` over the same comparisons, one literal `"a,b"` vs the two values `"a"`, `"b"`, a
    declared vs an undeclared attribute with the same segments, ascending vs descending sort, and a different
    `queryClass`; a query whose `queryClass` is a `Class` digests without error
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

- `PageRefill.fill(...)` gets an optional `Resume(int filteredOffset, int storageOffset, String boundaryId)` input,
  an `idOf` function (`Function<T, Optional<String>>`) and a `verify` function (`Function<T, Mono<Boolean>>`) that
  decides the boundary only (see Step 3, Audit). Its result gains a `Continuation(int filteredOffset, int
  storageOffset, String boundaryId)`. Return a small `RefillResult<T>(PagedResult<T> page, Optional<Continuation>
  next)` record and keep a thin overload with the old signature for existing callers and tests.
- Track the storage index of every decided item, for example by deciding `(index, item)` pairs through `admitted`
  while keeping `flatMapSequential` order. `count` can then remember the index and id of the last collected item.
  The continuation is `(offset + collected.size(), lastIndex + 1, lastId)`, produced only when the page is full and
  the last item's id is present.
- With a `Resume` (see Resume mechanics in the Design):
  - `scanned` starts at `storageOffset - 1` (absolute), `skipped` at `filteredOffset`, and `budget` at
    `(storageOffset - 1) + 1 + maxScan`.
  - The first window is `min(window + 1, max(maxWindow, limit), budget - scanned)`, and its first item is the
    boundary. When the cap applies, the payload is one entity smaller. The cap keeps the existing floor of
    `windowSize()` (`Math.max(wanted, limit)`) as it is: with `limit <= maxWindow` no fetch exceeds `maxWindow`, and
    with `limit > maxWindow` the resume fetch is never larger than the `limit`-sized fetch a non-resumed refill
    already makes. Do not change `windowSize()` itself.
  - The boundary is verified before any other item of that window is decided: first its id against `boundaryId`
    (no decision), then, alone, through `verify`, not `admit`. Only after it passes are the window's remaining items
    passed to `admit`. The boundary is neither counted nor collected. A stale resume therefore calls `admit` for
    nothing.
  - A `ScanBudgetExhaustedException` from a resumed scan carries `bounds.maxScan()` as its budget, not the
    absolute index.
  - On a mismatch, an absent item, or a denied boundary, the refill errors with a package-private
    `StaleResumeException`, before anything is collected or any error of the page is raised.
- `PageRefillTest` (parameterized):
  - a resumed page equals the page a fresh refill from 0 returns, over several admit patterns, limits and window
    sizes
  - each verification failure (shifted boundary, deleted boundary, denied boundary) raises
    `StaleResumeException`, and `admit` is never called (the boundary goes through `verify` only, and a shifted or
    deleted boundary is not decided at all)
  - the continuation is absent on a short page and present with the right values on a full page, including under
    `exact` counting where windows run past the page
  - a resumed refill past `max-scan` storage entities succeeds, and the payload reads after the boundary never
    exceed `maxScan` (the boundary counts against the budget)
  - a resumed refill that runs out of budget raises `ScanBudgetExhaustedException` whose `budget()` equals `maxScan`
  - with `window == maxWindow` (e.g. `limit` 250, factor 4, `maxWindow` 1000) the resume fetch asks for exactly
    `maxWindow`; in every case with `limit <= maxWindow`, no recorded fetch asks for more than `maxWindow`, and in a
    case with `limit > maxWindow` the resume fetch asks for exactly `limit`, as large as the non-resumed fetch

Acceptance: `mvn test -pl access-policy` is green, and the existing `PageRefillTest` cases are unchanged.

### Step 3: Wire the memo into `PolicyEnforcingEntityRepository`
- Inject `CursorMemo`. In `enforced(...)` (enforce mode, `limit != null`, `cursor-memo.enabled` read per call):
  1. Build the `MemoKey` in `list(...)` on the request thread, where the subject is known. `findEntities` and
     `findEntitiesPolymorphic` pass their list kind, types, query, ids and types through to `list`.
  2. Call `memo.start()` before any fetch.
  3. If `offset > 0`, call `memo.lookup(key, offset)`. On a hit, run `PageRefill.fill` with the `Resume`. On
     `StaleResumeException`, invalidate the entry, log one `DEBUG` line (path, offset, limit; never the filter or
     the identity), and rerun the refill from 0 with a fresh `Start`.
  4. On success with a continuation, `memo.record(...)` and then return the page, passing `prefixSince` =
     `start.startedAt()` after a scan from 0 (including the rescan after a stale resume) and the resumed entry's
     `prefixSince` after a resumed scan. A record failure is swallowed.
     Nothing is recorded when the scan saw a transient decision: the admit function (where `failOnPdpOutage`
     runs) sets a per-request flag when a decision's source is `PDP_FAILURE`, and `record` is skipped while it is
     set.
- `idOf` for the refill is `policyCarriers.idOf(entity).id()`, mapped to a string, or empty for an ungoverned or
  unusable entity.
- Audit. `verify` is an admit variant that decides the boundary like `admit` (same decider, same per-request
  `PDP_FAILURE` flag) but never calls `listAudit.record`, never calls `failOnPdpOutage` (a boundary that is not
  permitted is just stale, and the rescan from 0 meets the outage itself) and never logs an observe line. So:
  - a resumed page's `ListSummary` and per-entity records cover exactly the entities decided after the boundary.
    The boundary was audited on the page that recorded the entry, and the memoised prefix [0, S) is not decided
    and not audited at all;
  - a stale resume audits nothing of the discarded window, so the summary of a request that fell back equals that
    of the same request without the memo;
  - a resumed page's summary is therefore smaller than the summary of the same page served by a rescan from 0,
    which audits the whole prefix. Step 5 documents this.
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
  - chained lifetime, on a fake clock with `ttl` = `decision-ttl` = 60 s: page 0 at t0, then each page 20 s after
    the previous one. The entry recorded by the resumed page at t0 + 40 s carries `prefixSince` = t0 and expires at
    t0 + 60 s, so the page requested at t0 + 60 s is a miss and rescans from 0 (and answers
    `ScanBudgetExhaustedException` when it lies past the `max-scan` reach), although its own entry was recorded only
    20 s earlier; a walk that restarts from offset 0 then gets a new origin and hits again
  - under `fail-open` with the PDP failing for one entity of the page, the page is served but no entry is
    recorded, and the next page after the PDP recovers equals the page a fresh refill returns
  - audit, with `audit.enabled` and `list-detail: all` on a capturing sink: a resumed page publishes no record for
    the boundary id, and its summary counts (`decided`, `permitted`, `denied`) equal the entities decided after
    the boundary; a stale resume (shifted boundary, and denied boundary) publishes a summary and records equal to
    those of the same request with `cursor-memo.enabled=false`
- Add a nested group to `CursorMemoTest` that drives the decorator end to end. It uses a counting fake delegate over
  **10 000** offerings with every other one admitted, `limit` 100, `overfetch-factor` 2, `max-window` 1000,
  `max-scan` 1000, and `total-count: omit`:
  - Paging front to back with the memo serves all 50 pages and issues exactly one delegate call per page. Assert
    the exact count, plus an upper bound derived from the bounds, as named constants.
  - With `cursor-memo.enabled=false`, the same walk fails with `ScanBudgetExhaustedException` at the first page
    past `max-scan`.
  - Page p collects the admitted entities at storage 200p..200p+198, so a rescan from 0 reaches it within
    `max-scan` 1000 only for p <= 4. A governed write after page 2 is served makes page 3 rescan once, and the
    remaining pages still equal those of a fresh walk.
  - A governed write after page 25 is served makes page 26 fail with `ScanBudgetExhaustedException` (the
    documented reset). Restarting the walk from offset 0 then serves all 50 pages again.

Acceptance: `mvn test -pl access-policy` is green, including the ArchUnit tests (`DomainBoundaryTest`,
`StorageAdapterInjectionTest`).

### Step 4: Paging IT asserting the delegate-call count
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyCursorMemoIT.java`, modelled on
  `AccessPolicyScanBudgetIT` and `AccessPolicyPaginationIT`, using `AccessPolicyTestSupport` and
  `StubPolicyDecisionPoint`:
  - Use `max-scan` 20 with margin, `limit` 5 and the default `overfetch-factor` 4, over a shared fixture of 100
    offerings (5 × `max-scan`) whose deny pattern **strictly alternates in the backend's list order**. Creation
    order need not be list order on every backend, so derive the pattern from the list itself: create the fixture,
    list it once in `observe` mode, register the stub rules by position (even positions permitted, odd positions
    denied, so list position 0 is permitted), and clear the `decisions` cache before the first enforced request.
    Each page then spans 10 storage entities (page p ends at storage index 10p + 8), the resumed first window is
    `min(20 + 1, max(max-window, 5), 21) = 21`, and no run of denials or boundary read can exhaust the budget. A
    rescan from 0 reaches only pages 0 and 1: page 1 needs 19 reads (its last entity sits at index 18), one read of
    slack under `max-scan` 20, and page 2 needs 29.
  - Page front to back. Every page answers `200`, including pages 2 to 9, which begin past `max-scan` storage
    entities. Their concatenation equals the permitted set in list order, and no id appears twice.
  - A direct request with a deep `offset` off the walk grid (e.g. 17; entries only exist for multiples of the
    limit 5) still answers `400` (the unchanged random-offset path). Invalidate the `cursor-memo` cache before it
    as well, so the test does not depend on the walk's entries.
  - With `access-policy.cursor-memo.enabled=false`, flipped on the properties bean, the deep sequential page
    answers `400` again.
  - An offering created after page 0 makes page 1 rescan, and page 1 answers `200` with 5 items and equals the same
    request with the memo off. Register the new offering as **permitted** in the stub before creating it: it may
    land anywhere in the list order, and a permitted insert inside the first 19 positions only shortens the page-1
    rescan, so the rescan stays within `max-scan` and the comparison cannot pass vacuously as two `400`s.
  - An offering created after page 4 (also registered as permitted) makes page 5 answer `400` (the documented reset
    after a governed write; the page-5 rescan needs about 59 reads wherever the insert lands).
    Restarting from offset 0 then walks to the end again.
  - Runs on every backend. Each memoised walk must finish within `min(ttl, decision-ttl)` of its page-0 scan
    (Chaining); on a slow CI node raise both `access-policy.cursor-memo.ttl` and `access-policy.decision-ttl` in the
    IT's properties rather than relying on the 60 s default.
- The call-count assertion uses `BrokerRequestRecorder` (enabled through
  `test.broker-request-recorder.enabled=true`). It counts only list requests for the offering type: `.../entities`
  without an id path segment **and** with the `type` query parameter equal to the product offering's NGSI-LD type.
  `PolicyResolver`'s container-index scan (`delegate.findEntities` for catalogs, categories, specifications) also
  issues `/entities` list requests, and an index reload during the walk would otherwise make the count flaky. It
  asserts a bounded number per page, for example at most 2. Gate that one test so it runs only on the
  NGSI-LD backends, with `BrokerOnly` / `StorageTags`, because PostgreSQL has no broker requests to count.
- Make sure the new IT does not break the following IT classes: shared fixtures are removed by the next class's
  cleanup, as in `AccessPolicyScanBudgetIT`.
- Adapt `AccessPolicyPaginationIT`. In its degraded case (`TotalCount.EXACT`, `DEGRADED_MAX_SCAN` 50),
  `pagesWithinTheBudgetFillAndThenFail` pages sequentially with full pages, each of which records an entry, and its
  final `pastTheBudget` request is the next sequential offset, so with the memo on it hits and answers `200`
  instead of the asserted `400` (limits 1, 5 and 7; the memo key ignores `limit`, so test order does not help).
  Add a `cursorMemo` component to `PaginationCase`, `false` for the degraded case and `true` for the other three,
  and put it under `access-policy.cursor-memo.enabled` in `start`'s properties. The degraded case keeps testing
  the AP-12 bound unchanged, and the three other cases, which page within the budget, keep their assertions and
  now also run with the memo on. `AccessPolicyScanBudgetIT` needs no change: its only sequential request is offset 0,
  which records an entry for F = 5 at most, never for its `DEEP_OFFSET` 15, and its exact-fixture request uses its
  own tag (another memo key).

Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCursorMemoIT -DskipTests` is green on
`orion-ld`, and also with `-Dcache=redis` (to cover entry serialisation) and `-Dbroker=postgresql`.
`AccessPolicyPaginationIT` (with the memo off in its degraded case only) and `AccessPolicyScanBudgetIT` (unchanged)
stay green.

### Step 5: Documentation
Update `doc/access-policies/`:
- `ARCHITECTURE.md`:
  - § Pagination item 2: describe what was built, namely the entry, the key, verification, the correctness model
    table and the stamp rule.
  - § Scan budget: a page past about `max-scan` storage entities is reachable by sequential paging while no
    governed entity is written, and still answers `400` for a random deep `offset` without an entry. Any governed
    write anywhere in the cluster resets deep sequential paging to the `max-scan` bound until the client restarts
    from offset 0; on an active catalog that is the common case. So does running out of the entry lifetime:
    memoised pages must be served within `min(ttl, decision-ttl)` of the last scan from offset 0 (Chaining), which a
    scripted walk meets and a slow human walk may not. Add the `max-window + max-scan` per-request bound
    and state that the boundary counts against the budget and is inside `max-window`.
  - The "accepted risk until AP-19 and AP-20" paragraph: the memo **does not close** either oracle. The `400`
    channel moves from "the whole match set exceeds `max-scan`" to "the matches after the last memoised boundary
    exceed `max-scan`", and the `exact` header rule is unchanged. Both channels remain until AP-20. The memo's
    storage offsets are never exposed to the client.
  - § Caching table row: key (subject identity + credential fingerprint + query digest + filtered offset),
    invalidation (`ttl`, `decision-ttl` and token expiry, the first two measured from the walk origin
    `prefixSince`; local generation for the recording instance's own entries, shared stamp, boundary check).
  - Configuration table: rows for `cursor-memo.enabled` and `cursor-memo.ttl` (the age bound of a memoised prefix
    measured from the walk origin, capped at `decision-ttl`; not a per-page gap).
  - Note the residuals: Redis eviction of the stamp, a separate process with its own in-memory cache, and writes
    that bypass the API (another NGSI-LD client writing to the broker, a manual SQL change), which are detected
    only through a positional shift at the boundary and otherwise bounded by `min(ttl, decision-ttl)` from the walk
    origin, a failed stamp `put` on a write (detected by the writing instance's generation only), and the staleness
    bound of about 2 × `decision-ttl` for the whole memoised prefix (the origin scan may use a decision cached up to
    `decision-ttl` before it, and every chained entry expires `min(ttl, decision-ttl)` after that scan). Note that a scan with a
    `fail-open` grant records nothing, and that replicas sharing Redis use each other's entries on the stamp
    alone. State that `entityChanged` treats `additional-governed-types` as governed.
  - § Audit, "`observe` and `enforce`" paged-lists bullet: a resumed page's summary and per-entity records cover
    only the entities read after the memoised boundary; the boundary's verification and a stale resume's
    discarded window are not audited. Per-request summary counts therefore differ between a memo hit and a
    rescan of the same page, so compare per entity, not per request.
- `TICKETS.md`:
  - AP-12 known deviation: lifted by AP-19 for sequential paging without an intervening governed write that
    finishes within the entry lifetime, and still present for a random deep offset, for the first deep page after
    any governed write in the cluster, and for a deep page requested after `min(ttl, decision-ttl)` from the walk
    origin.
  - AP-12 residual risk: rewrite the last sentence, which says AP-19 reduces the risk, to the oracle shift above.
  - AP-19: list what shipped and its tests.
- `USE_CASES.md` UC-12 "Past the scan bound": sequential paging works past `max-scan`, a deep random offset
  answers `400`, and after a governed write, or once the walk outlives `min(ttl, decision-ttl)` from its last scan
  from offset 0, the next deep page answers `400` until the client restarts at offset 0.
- `AGENTS.md` (repo root): in the `access-policy/` line, mention `CursorMemo` (cache `cursor-memo`, declared in
  every `application-{in-memory,redis}.yaml`, main and test) and `PageRefill` resume.

Acceptance: the docs agree with the code (property names, defaults, cache name, the `decision-ttl` cap, the
lifetime measured from the walk origin `prefixSince`, and the 2 × `decision-ttl` staleness bound for the whole
prefix), no remaining text says that a sequential page past `max-scan` always answers `400`, and no text claims it never does
(the governed-write reset is stated wherever sequential paging past `max-scan` is mentioned).
