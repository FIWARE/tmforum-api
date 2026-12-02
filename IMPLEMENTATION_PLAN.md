# Implementation Plan: TMForum - Access Policies - 14 - Page refill for findEntities

## Overview
`PolicyEnforcingEntityRepository` (`access-policy`) decides only `get` today. All three list methods pass
straight to the delegate. This ticket (AP-12, `doc/access-policies/TICKETS.md`, UC-12 in `USE_CASES.md`,
§ Pagination in `ARCHITECTURE.md`) makes them refill pages, so that the client's `offset`/`limit` index the
**permitted** subsequence. In `enforce`, each list reads windows sized from the work still remaining ×
`overfetch-factor`, clamped to a backend-safe `max-window`. It decides every entity on the existing
`decide`/`admits` path, stops on a short delegate page, fails explicitly when `max-scan` runs out first, and
returns `new PagedResult<>(items, clientOffset, clientLimit, total)`. `observe` makes one delegate call, as with the
feature off. Neither `AbstractApiController` nor `PaginationFilter` changes.

### Decisions settled here
- **Entity id for a list item.** `get` receives its id, but a listed entity does not. `access-policy` must not
  depend on `common` (enforcer rule `below-common`), so it cannot call `EntityWithId#getId`. The carrier that
  already walks the domain object exposes the id (Step 1).
- **A list read must keep the policy, and Step 1 proves it.** `admit` decides a listed item from the object
  `findEntities` returns, so `policyResolver.resolve` reads the carried policy from that object.
  `AP-01_FINDINGS.md` ("Not covered") says AP-12 must not assume a list read keeps it: only reads by id were
  tested. A lost policy resolves to `ResolvedPolicies.NONE`, and under the shipped `default-decision: allow` a
  restricted entity would then be listed to everyone, with no error. The paths do differ: on NGSI-LD a list is
  `queryEntities` mapped by `zipToList`, never the `entities` cache that a `get` reads through. So Step 1 adds a
  list-read level to both policy round-trip ITs, on every run, before any code relies on it. **Fallback**, if a
  run's list level loses a policy that its `STORE_READ` level keeps: Step 3 decides each listed item of the
  affected class on `delegate.get(id, entityClass)`, the object `get` already decides on, and still returns the
  listed object. An empty re-read (deleted meanwhile) drops the item. This costs one extra storage read per scanned
  governed item, not counted against `max-scan`. The finding, the affected classes and the chosen fallback go
  into `AP-01_FINDINGS.md` and the Step 1 commit. Failing closed for the type was rejected, because it makes a
  governed type unlistable. If no run deviates, which this plan expects (both paths map with the same
  `EntityVOMapper`, and PostgreSQL reads the same document), Step 3 decides on the listed object, and
  `AP-01_FINDINGS.md` moves list reads from "Not covered" to the covered levels.
- **Interim `total`.** AP-13 owns `total-count` (`exact`/`omit`/`upstream`). Until then a refilled list returns
  `null` as its total (the `omit` behaviour). This never leaks the size of the hidden set. `PaginationFilter`
  then leaves out `X-Total-Count` and `last`, keeps `200`, and infers `next` from `returnedCount == limit`.
  That inference is correct because pages are refilled, which is also why a page cut short by the scan
  budget must never be returned (see below).
- **`observe` does not refill.** It must stay safe to switch on in production, so it is behaviour-identical to
  the feature being off. It makes **one** delegate call with the client's `offset`/`limit`, decides each
  returned item and logs it through `admits` (`OBSERVED_DENIAL`), and returns the delegate's `PagedResult`
  unchanged, total included. The logged denials are exactly the items the caller received. `PageRefill`
  is used only in `enforce`.
- **Window size.** `window = max(min(remaining × overfetch-factor, max-window), limit)`, where
  `remaining = (offset − skipped) + (limit − collected)` is the work still to do. It is then clamped to the scan
  budget left. Sizing from the remaining work, not from `limit` alone, means a deep offset costs about
  `offset / max-window` round trips, not `offset / (limit × factor)`. The window never drops below the client's
  `limit`, so a request that works today keeps working.
- **`max-window`, a backend page cap.** New `access-policy.max-window`, default `1000`
  (`DEFAULT_MAX_WINDOW`). Orion-LD and Scorpio both cap the NGSI-LD `limit` at 1000 by default (Orion-LD rejects a
  larger one with 400; Scorpio's `scorpio.entity.max-limit` defaults to 1000). Step 4 verified this against
  the k3s images: `limit=1000` is accepted by both, and `limit=1001` is rejected by Orion-LD 1.9.0 with `400` and
  by Scorpio 5.0.3 with `403 TooManyResults`. Neither truncates. A request above the cap would fail only because access-policy is on. A backend that
  silently truncated instead would make `items < window` look like the end of the collection. PostgreSQL has
  no cap, so an operator can raise the value there. A client `limit` above the cap is sent unchanged, as today.
- **Scan budget exhausted.** `max-scan` counts entities read from the delegate per request. The effective
  budget is `max(max-scan, limit)`, so one window of the client's own size is always allowed. If the
  budget runs out before `limit` items are collected and the last delegate page was full (the collection is
  not exhausted), `PageRefill` first reads one **probe** of `PROBE_WINDOW = 1` entity at the next storage
  offset. If the probe is empty, the match set ended exactly at the budget, and the page collected so far is
  emitted (for an offset past the permitted count that is `[]` with `200`, as the ticket requires). If the
  probe returns an entity, the request **fails** with a new `ScanBudgetExhaustedException` (`access-policy`,
  public). The probed entity is not decided, so the probe costs at most one storage entity and no PDP call.
  A short page with a `null` total looks exactly like the last page to `PaginationFilter` (no `next`, `200`),
  and that would silently truncate the collection. `common/.../exception/ScanBudgetExhaustedExceptionHandler`
  maps it to `400` with `ErrorDetails` that tell the caller to narrow the filter or use a smaller offset, and the
  operator to raise `access-policy.max-scan`. It is logged at `WARN` with the class, offset, limit and budget.
  This is a known deviation from the feature being off: a page that starts past roughly `max-scan` storage
  entities is unreachable until the cursor memo (AP-19) exists. Step 4 documents it in `TICKETS.md`.
- **One budget for refill and total, and AP-13's criterion is amended.** `TICKETS.md` AP-13 currently says
  "Past `max-scan`, `X-Total-Count` and `last` are omitted, the status is `200`, and paging still works." With
  this plan, that holds for a page that starts within about `max-scan` storage entities (its refill fits the
  budget, and only the total degrades to `omit`), but a deeper page answers `400`, even when every entity is
  permitted or no policy is attached under `default-decision: allow`. With the default `10000` that is page
  1001 at `limit=10`. A separate refill budget (`max-refill-scan`) was considered and rejected: it would keep
  AP-13's sentence literally true, but the `400` cliff would still exist, just at another number, and
  operators would get a second knob to size against the same backend cost. So `max-scan` stays the single
  per-request bound, and Step 4 amends AP-13's criterion to "paging still works for pages that start within
  `max-scan` storage entities; a deeper page answers `400` (AP-12 deviation) until AP-19". An AP-13 IT that pages a
  collection larger than `max-scan` must set `max-scan` above its fixture, or assert the `400` past it.
  wistefan should confirm this trade-off when merging. If he prefers, a separate `max-refill-scan` property
  and guard key is a small change in Step 3 (plus the Step 4 doc lines).
- **Decisions run concurrently, in order.** Each decision may cost a policy resolution and, on a
  `DecisionCache` miss, a PDP round trip of up to `pdp.timeout`. Strictly sequential deciding (`concatMap`) would
  make a sparse or deep request cost up to `max-scan` round trips in series. `PageRefill` therefore decides with
  `flatMapSequential(admit, DECISION_CONCURRENCY)` (`DECISION_CONCURRENCY = 8`, a named constant in
  `PageRefill`), which keeps the output order and costs about `scanned / 8` round trips. The price is at most
  `DECISION_CONCURRENCY − 1` decisions beyond the `limit`-th admitted item (their results are discarded, and in
  `enforce` a denial among them may be audit-logged although that item is not returned, as items skipped
  for the offset already are). Concurrent misses on one key share one PDP call (`DecisionCache.inFlight`).
- **Rendering runs off the event loop.** `decide` calls `PolicyResourceRenderer.render` synchronously. It
  serialises and re-parses the entity, and `BaseMapper` may load a `@schemaLocation` schema through
  `IriResourceLoader`, a blocking HTTP call when `general.schema-cache` is off or misses. `get` does this once
  per request, but a refill does it for up to `max-scan` entities, on whatever thread the delegate emits on, which
  for NGSI-LD is the HTTP client's event loop. So the decorator's list `admit` (both modes) wraps each decision
  in `Mono.defer(() -> decide(...)).subscribeOn(Schedulers.boundedElastic())`. That keeps blocking schema
  loads off the event loop and lets `DECISION_CONCURRENCY` parallelise the CPU-bound rendering too, bounded at 8
  workers per request. `flatMapSequential` still keeps the storage order. `PageRefill` stays scheduler-agnostic,
  and `get` is unchanged. The subject is resolved on the calling thread before the offload, and the renderer
  already strips any propagated request, so the worker thread needs no request context.
- **Range checks.** `overfetch-factor`, `max-scan` and `max-window` must be `>= 1`.
  `AccessPolicyConfigurationGuard` rejects anything smaller at boot, as it already rejects bad keys, and
  `PageRefill` rejects it with `IllegalArgumentException`. A window of `0` or less would otherwise loop forever
  on empty pages, or reach the broker as a negative `limit`.
- **No cursor memo and no predicate push-down.** Both are later items (ARCHITECTURE cost-control items 2 and 3, AP-19 and AP-20).
  Every refill starts at storage offset `0`.
- **The `EntityQuery`** (filter and sort) passes to every delegate call untouched. The backend sorts the
  unfiltered set, and filtering preserves relative order.

## Steps

### Step 1: Expose the entity id through `PolicyCarrier`, and prove list reads keep the policy
List items need an id for `decide(entity, type, id, subject)` and for `resourceType(id, class)`.
- `access-policy/.../PolicyCarrier.java`: add the abstract method `URI id(T entity)` with a one-line Javadoc. It
  returns the NGSI-LD id and must only walk the domain object. Do not give it a default, so every carrier has
  to implement it.
- `access-policy/.../PolicyCarriers.java`: add `Optional<URI> idOf(Object entity)`. It is empty for a null
  entity, an ungoverned entity, an ambiguous carrier match, a null id, or a carrier that throws. It never throws.
- Implement `id` as `entity.getId()` in `product-shared-models/.../ProductOfferingPolicyCarrier`,
  `ProductSpecificationPolicyCarrier` and `service-shared-models/.../ServiceSpecificationPolicyCarrier`.
- Update the test carriers so they compile: `PolicyCarrierTest.TestCarrier`, `PolicyCarriersTest.FixedCarrier`
  and its anonymous carrier, `PolicyResolverTest.NodeCarrier`/`BrokenCarrier`, and
  `PolicyEnforcingEntityRepositoryContextTest.WiringNodeCarrier`.
- `PolicyCarriersTest`: add a parameterized `idOf` case for each empty outcome and one present outcome.
- List-read levels (see Decisions, "A list read must keep the policy"): in
  `product-catalog/.../ProductOfferingPolicyRoundTripIT` (ProductOffering and ProductSpecification) and
  `service-catalog/.../ServiceSpecificationPolicyRoundTripIT`, add `LIST_READ` and `POLYMORPHIC_LIST_READ` to
  `Level`. After the `STORE_READ` check, read the created entity through the port with
  `entityReadRepository.findEntities(0, 1, domainClass, null, id, type)` and with
  `findEntitiesPolymorphic(0, 1, type, null, id, t -> domainClass)`, assert exactly one item, and run the same
  probes on it. Expect both levels on `ALL_RUNS` (the list never reads the `entities` cache, so there is no cached
  list level). Their expected outcome is the case's `STORE_READ` outcome, including its per-run deviations, so a
  list that loses more than a `get` fails the IT. A run-specific lossy shape is pinned through the existing
  `OBSERVED_FORMAT` run-and-level files.
- `doc/access-policies/AP-01_FINDINGS.md`: record the list-read result per run, and remove list reads from
  "Not covered", or record the deviation and the fallback chosen for it.
- Acceptance: `mvn test -pl access-policy,product-shared-models,service-shared-models -am` is green. No behaviour
  change. `mvn integration-test -pl product-catalog,service-catalog -Dit.test='*PolicyRoundTripIT' -DskipTests` is
  green with the default broker, `-Dbroker=scorpio`, `-Dbroker=postgresql` and `-Dcache=redis`.

### Step 2: `PageRefill`, the pure refill arithmetic, with `PageRefillTest`
Put the loop in a package-private, storage-agnostic class so the arithmetic can be unit-tested without a PDP,
a resolver or a request context. The ticket expects the bugs to be here.
- New `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PageRefill.java` (final, static API, short
  class Javadoc). Suggested signature:
  `static <T> Mono<PagedResult<T>> fill(int offset, int limit, RefillBounds bounds,
  BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit)`.
  `RefillBounds` is a small record `(int overfetchFactor, int maxWindow, int maxScan)` whose compact constructor
  rejects values below `1` with `IllegalArgumentException` (`MIN_BOUND = 1`). `fetch` takes the storage offset and
  the window size. The returned total is always `null` (enforce only, see Decisions), so no `total` function.
- New `access-policy/.../ScanBudgetExhaustedException.java` (public, `RuntimeException`): carries the
  client's offset and limit and the budget, for the handler and the log.
- The algorithm, fully reactive with no `block()` (use `Mono.expand`/recursive `flatMap`). Do all arithmetic in
  `long`, so `offset + limit` and `× factor` cannot overflow:
  - `budget = max(maxScan, limit)`.
  - `remaining = (offset − skipped) + (limit − collected)`;
    `window = min(max(min(remaining × factor, maxWindow), limit), budget − scanned)`, cast to `int` only after
    the clamp.
  - Decide items concurrently but emit **in order** (`flatMapSequential(admit, DECISION_CONCURRENCY)`, see
    Decisions). Count admitted items into `skipped` until `skipped == offset`, then collect them until
    `collected == limit`. Cancel the window's decision stream as soon as `limit` items are collected
    (`takeUntil`), so at most `DECISION_CONCURRENCY − 1` further decisions have started.
  - After each window, `scanned += page.items().size()` and the storage offset advances by the same amount.
    Stop and emit when `collected == limit`, or when `page.items().size() < window` (the match set is exhausted,
    which also covers an empty page). Otherwise, if `scanned >= budget`, probe: call
    `fetch(storageOffset, PROBE_WINDOW)` without deciding its items. Emit the page collected so far if the probe
    is empty, else error with `ScanBudgetExhaustedException`. Never emit a short page that is not the end of the
    collection.
  - Return `new PagedResult<>(collected, offset, limit, null)` and emit a page, an empty one too, whenever the
    collection is exhausted. Errors from `fetch`/`admit` propagate unchanged, so `StorageException(LIST, …)`
    stays intact.
  - The class Javadoc says that the bounds count `fetch` calls, not backend round trips. On NGSI-LD each window
    is a `queryEntities` with `count=true`, and an empty page at a storage offset above `0` (the probe, or a
    last window past the end) makes `NgsiLdEntityRepository.totalCount` send one more count query. Relationship
    resolution in `zipToList` may add reads per item.
- New `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PageRefillTest.java`, heavily
  parameterized (`@MethodSource` cartesian products, `@ParameterizedTest(name = …)`). It uses an in-memory
  collection of N ids with a hiding predicate (none, every k-th, a leading or trailing hidden block, all hidden)
  and a counting `fetch`. Assert:
  - the page equals `permitted.subList(offset, min(offset + limit, permitted.size()))`, computed
    independently from the predicate, across offsets (`0`, mid, last page, exactly at the end, past the end),
    limits (`1`, a small value, larger than the collection), hidden fractions and overfetch factors (`1`, `4`);
  - a full page holds exactly `limit` items while permitted items remain;
  - consecutive pages are disjoint and their union is the permitted set;
  - short pages: a `fetch` that returns fewer than `window` items stops after that call, also mid-collection;
  - a bounded number of `fetch` calls, as exact expected counts from a hand-derived argument table rather than
    a loose upper bound. Include a sparse collection, and a deep offset where sizing from the remaining
    work matters (for example offset 5000, limit 10, factor 4, max-window 1000, all permitted: 6 calls, not 126);
  - window sizing: every requested window is `<= maxWindow` unless the client's `limit` is larger, in which
    case it equals `limit`; it shrinks as the remaining work shrinks; and it never drops below `limit` except
    where the budget clamps it;
  - scan budget: the summed window sizes requested never exceed `max(maxScan, limit) + PROBE_WINDOW`, the
    last regular window is clamped, and the probe is requested only after a full last page with
    `collected < limit`. A table row per outcome, with the budget at 20 (a named constant):
    - collection size 21 (the probe finds an entity), `collected < limit`: the `Mono` errors with
      `ScanBudgetExhaustedException`, also when every entity is permitted (StepVerifier);
    - collection size equal to the budget, full last page, an offset past the permitted count: the probe is
      empty and an empty page is emitted; with an offset inside, the page collected so far is emitted;
    - the budget runs out exactly as `limit` is reached, or on a short last page: a page is emitted and no
      probe is made;
    - `admit` is never called for the probed entity;
  - `admit` is called for at most `DECISION_CONCURRENCY − 1` items after the `limit`-th admitted one, and the
    page is still in storage order when `admit` completes out of order (an `admit` whose delay depends on the
    item, driven by virtual time);
  - the returned `offset`/`limit` are the client's values, and the total is `null`;
  - `limit × factor` overflow (`Integer.MAX_VALUE` limit and offset) neither overflows nor loops;
  - `RefillBounds` rejects `0` and a negative value for each of its three fields (parameterized).
- Use named constants for every number, as the project requires (no magic constants).
- Acceptance: `mvn test -pl access-policy -Dtest=PageRefillTest` is green, and no production caller exists yet.

### Step 3: Refill the decorator's list methods
`access-policy/.../PolicyEnforcingEntityRepository.java`:
- `findEntities(offset, limit, Class, EntityQuery, ids, types)`: read `ServerRequestContext.currentRequest()` on
  the calling thread, as `get` does. If there is no request or the class is ungoverned, call the delegate
  unchanged. Both modes share one `admit` function:
  - `admit` takes the id from `policyCarriers.idOf(entity)` and runs
    `decide(entity, resourceType(id, entity.getClass()), id, subject).map(d -> admits(d, method, type, id, subject))`.
    If the Step 1 list levels deviate for the item's class, `decide` gets the re-read object instead (see
    Decisions, fallback).
  - an entity without an id never reaches `resourceType`, `policyResolver.resolve` or `decide`, since all three
    need the id (`resourceType` calls `id.toString()`). Its type is `entity.getClass().getSimpleName()` and its
    decision is `AccessDecision.entityUnrenderable(MISSING_ID_REASON)` (a named constant). It is logged at `WARN`
    with its class only, then passed to `admits` with a null id like any other decision: enforce drops it (fails
    closed), observe admits it and logs `OBSERVED_DENIAL`. `admits` logs the id as
    `Objects.toString(id, ABSENT_ID)` (`ABSENT_ID = "absent"`), so a null id never throws;
  - the subject is `SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS)`, as in `get`.
  - each decision runs as `Mono.defer(() -> decide(...)).subscribeOn(Schedulers.boundedElastic())` (see
    Decisions, "Rendering runs off the event loop"). An ungoverned polymorphic item is admitted without the
    offload, since nothing is rendered for it.
  - `observe`: one delegate call with the client's `offset`/`limit` and the unchanged `query`, `ids` and `types`.
    Run `admit` over its items (`flatMapSequential` with `PageRefill.DECISION_CONCURRENCY`, results ignored; it
    only logs), then return that
    `PagedResult` as is, total included.
  - `enforce`: `PageRefill.fill(offset, limit, bounds, fetch, admit)`, where `fetch` calls the delegate's same
    overload with `(storageOffset, window)` and the unchanged `query`, `ids` and `types`. The delegate still asks
    for a count on every window (see Step 2), whose result `PageRefill` discards. Turning it off would need a
    port change and is left to AP-13, which owns the total.
  - Null `offset`/`limit`: the port takes `Integer` and allows null (`PostgresEntityRepositoryIT` calls
    `findEntities(null, null, …)`; `PostgresExportSource` passes values through), so the decorator must not unbox
    them. Both are null-checked before `PageRefill`. A null `offset` becomes `0` (both adapters already treat it
    so). A null `limit` means unpaged on PostgreSQL and the broker's default page on NGSI-LD, so there is no client
    page to refill: `enforce` makes **one** delegate call with the original `offset` and the null `limit`, filters
    its items with the shared `admit` (same order, same concurrency), and returns
    `new PagedResult<>(admitted, page.offset(), page.limit(), null)`. Its items are never passed through undecided.
    `observe` needs nothing extra, as it already makes one call with the caller's values. No controller hits this
    path today (`AbstractApiController#list` applies `DEFAULT_OFFSET`/`DEFAULT_LIMIT`).
- `findEntities(offset, limit, entityType, Class, EntityQuery)`: route it through the refilling full overload
  (`findEntities(offset, limit, entityClass, query, null, entityType)`), so the logic exists only once.
- `findEntitiesPolymorphic(...)`: if there is no request, or none of the classes `typeToClass` yields for the
  comma-separated `types` is governed, call the delegate unchanged. Otherwise refill. An item whose
  **runtime class** is ungoverned is admitted without a decision. It must not reach `decide`, because there
  `ResolvedPolicies.NONE` would apply `default-decision: deny` to a type that `get` never governs. Observe
  is handled as in the full overload: one delegate call, returned unchanged. So is a null `offset` or `limit`.
- Build `RefillBounds` from `properties.getOverfetchFactor()`/`getMaxWindow()`/`getMaxScan()` once per call.
- Javadoc: drop "and so do lists until AP-12" from the class comment and say that lists are refilled in
  `enforce` and only logged in `observe`. Rewrite the `(AP-12)` remark on the renderer line in `decide` to
  "once per entity, shared by every carried policy; synchronous and may load a @schemaLocation schema, so list
  callers run decide on boundedElastic". Keep the file's tab indentation and sparse comments.

`access-policy/.../AccessPolicyProperties.java` and `AccessPolicyConfigurationGuard.java`:
- Add `maxWindow` (`DEFAULT_MAX_WINDOW = 1000`, Javadoc: "Largest window one storage call may request,
  so it stays within the backend's page cap. Never applied below the client's `limit`.").
- Widen `maxScan` to "Maximum number of entities one list request reads from storage, to refill a page or compute
  an exact total. A refill that runs out of it fails rather than return a truncated page."
- Correct the `failOpen` Javadoc, which says a list then "answers an empty page". In `enforce` with the PDP down,
  every governed entity is denied, so a governed match set larger than `max-scan` answers `400`
  (`ScanBudgetExhaustedException`) instead. New text: "Whether an unreachable PDP allows. Off by default: it
  denies, so a governed list answers an empty page, or `400` once it has scanned `max-scan` entities."
- Guard: add `max-window` to `TYPED_KEYS` as `Integer`, and reject `max-scan`, `overfetch-factor` and `max-window`
  below `MIN_POSITIVE = 1` at boot with the existing `invalid(key, raw, "must be at least 1")`.
- `AccessPolicyPropertiesTest`: extend `defaultsAreApplied` and `validValuesAreBound` with `max-window`, and
  `invalidValuesFailStartup` with `0` and `-1` for each of the three keys plus a non-integer `max-window`.

`common/.../exception/ScanBudgetExhaustedExceptionHandler.java`: a new `ExceptionHandler` mapping the
exception to `400` with `ErrorDetails` (see Decisions). It carries `@Requires(classes = ScanBudgetExhaustedException.class)`
like `StorageExceptionHandler`. Add a unit test for the status and the body.

`doc/access-policies/ARCHITECTURE.md`: add `max-window: 1000` to the configuration example next to
`overfetch-factor`, and one sentence in cost-control item 1 that the window is sized from the remaining work and
capped by `max-window`.
- `PolicyEnforcingEntityRepositoryTest`: add parameterized list cases for both overloads and the polymorphic one:
  - a list outside a request passes through, identical to the delegate result;
  - an ungoverned class passes through with the delegate's total;
  - an enforced list drops denied entities and returns a `null` total, with the client's offset and limit;
  - observe mode calls the delegate exactly once with the client's `offset`/`limit`, returns its `PagedResult`
    unchanged (same items, same total), and logs `OBSERVED_DENIAL` for each denied item it returned;
  - a polymorphic list with an ungoverned item under `default-decision: deny` keeps that item;
  - null `offset`/`limit` in enforce (parameterized: both null, only `offset` null, only `limit` null): no
    exception; a null `offset` is refilled from `0`; a null `limit` makes exactly one delegate call with a null
    `limit`, drops the denied items and returns a `null` total;
  - an id-less governed entity is dropped in enforce and kept in observe; in both modes the renderer, the
    resolver and the PDP stub are never called for it, and in observe `OBSERVED_DENIAL` is logged with its
    simple class name as the type and `absent` as the id;
  - in enforce, the first window passed to the delegate is
    `max(min((offset + limit) × overfetch-factor, max-window), limit)`;
  - an exhausted scan budget surfaces as `ScanBudgetExhaustedException`;
  - rendering runs off the delegate's thread: the delegate emits on a single-thread test scheduler, a stub
    renderer records `Thread.currentThread().getName()`, and every recorded name starts with `boundedElastic`
    in both modes; the page keeps storage order when the stub delays renders out of order;
  - the query, ids and types are passed through untouched.
- `product-catalog/.../storage/PolicyEnforcingEntityRepositoryContractIT`: the existing
  `listOfTheGovernedTypeEmitsAnEmptyPage` must stay green. Update its comment only if it now reads wrongly.
- Acceptance: `mvn test -pl access-policy,common` is green, and
  `mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT,PolicyEnforcingEntityRepositoryContractIT' -DskipTests` is green.

### Step 4: `AccessPolicyPaginationIT`, the body half of UC-12
New `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyPaginationIT.java`. Model it on
`AccessPolicyProductOfferingIT`: `@MicronautTest(packages = …, contextBuilder = FirstMatchConfigContextBuilder.class)`,
`@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`, `AccessPolicyTestSupport` tokens and
terms, and `StubPolicyDecisionPoint` per uid+identity rules. It runs on every backend.
- Fixture: create N offerings (for example 25, as named constants) that share a run-unique `name` or another
  filterable attribute, so the list ignores other tests' data. About 40 % carry a term whose access-policy uid
  the stub denies to identity B. The rest carry a policy that is permitted, or none. Clean up through
  `AbstractApiIT`.
- Parameterize over `limit` (for example `1`, `5`, `7`), with identity B paging `GET /productOffering?…&offset=k·limit&limit=…`:
  - every page except the last holds exactly `limit` items, all of them permitted;
  - pages are disjoint, and their union is the permitted set: no denied id ever appears, and no permitted id is missing;
  - `offset` equal to or past the permitted count returns `[]` with `200`;
  - `X-Result-Count` equals the page size. Do **not** assert `X-Total-Count`, `last` or `206`, which AP-13 owns.
    For the past-the-end case, note in a comment that a non-null total will make `PaginationFilter.isPartial`
    return `206`, and that AP-13 must handle it.
- Identity A, permitted by every policy, pages the same filter and sees all N.
- Broker page cap: identity B lists with a `limit` whose `limit × overfetch-factor` exceeds `1000`
  (for example `LIMIT_ABOVE_BROKER_CAP = 300`, so the uncapped window would be 1200). The list answers `200` with the whole permitted
  set on every backend. Before writing the plan's `DEFAULT_MAX_WINDOW` into code, confirm on the k3s Orion-LD and
  Scorpio that `limit=1001` is rejected and `limit=1000` is accepted. If either cap differs, use the lower one as
  the default and correct the Decisions entry.
- Scan budget: a second, small `AccessPolicyScanBudgetIT` (same setup, plus
  `@Property(name = "access-policy.max-scan", value = …)` set below the fixture size, as a named constant) asserts
  that a page needing more than the budget answers `400` with the handler's `ErrorDetails`, and that the first
  page within the budget still answers `200`. A second fixture whose match set is exactly `max-scan`
  entities asserts that an `offset` past the permitted count answers `[]` with `200` (the probe case).
- Sort preservation is asserted on PostgreSQL only. With a `sort` parameter (as `ListQueryIT` uses it), the
  concatenated permitted pages equal the permitted subsequence of the unfiltered sorted list (identity A's
  pages). Gate it the way `ListQueryIT` does (`environment.getActiveNames().contains(POSTGRESQL_ENVIRONMENT)`
  with an assumption), and add a comment citing `KnownDeviation.SORT_IS_IGNORED` for Orion-LD and Scorpio.
- Acceptance: `mvn integration-test -pl product-catalog -Dit.test='AccessPolicyPaginationIT,AccessPolicyScanBudgetIT' -DskipTests`
  is green on the default broker, with `-Dbroker=scorpio`, and with `-Dbroker=postgresql`.
- Docs, `doc/access-policies/TICKETS.md`:
  - AP-13: one line saying that AP-12 returns a `null` total for a refilled list, and that the past-the-end
    `206` must be handled there. Amend the acceptance criterion "Past `max-scan`, … paging still works" to
    "paging still works for pages that start within `max-scan` storage entities; a deeper page answers `400`
    (AP-12 known deviation) until AP-19", linking the AP-12 line below (see Decisions, "One budget").
  - AP-12: one line recording the known deviation. A page that starts past about `max-scan` storage entities
    answers `400` (`ScanBudgetExhaustedException`), even when everything is permitted, and `observe` does not refill.
    A match set that ends exactly at the budget is not affected: a one-entity probe detects the end and answers `200`.
  - AP-19 (cursor memo): one line saying that it is what lifts that deviation for sequential paging.
