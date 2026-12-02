# Implementation Plan: TMForum - Access Policies - 14 - Page refill for findEntities

## Overview
`PolicyEnforcingEntityRepository` (`access-policy`) decides only `get` today. All three list methods pass
straight to the delegate. This ticket (AP-12, `doc/access-policies/TICKETS.md`, UC-12 in `USE_CASES.md`,
§ Pagination in `ARCHITECTURE.md`) makes them refill pages, so that the client's `offset`/`limit` index the
**permitted** subsequence. Each list reads windows of `limit × overfetch-factor`, decides every entity on the
existing `decide`/`admits` path, stops on a short delegate page or at `max-scan`, and returns
`new PagedResult<>(items, clientOffset, clientLimit, total)`. Neither `AbstractApiController` nor `PaginationFilter` changes.

### Decisions settled here
- **Entity id for a list item.** `get` receives its id, but a listed entity does not. `access-policy` must not
  depend on `common` (enforcer rule `below-common`), so it cannot call `EntityWithId#getId`. The carrier that
  already walks the domain object exposes the id (Step 1).
- **Interim `total`.** AP-13 owns `total-count` (`exact`/`omit`/`upstream`). Until then a refilled list returns
  `null` as its total (the `omit` behaviour). This never leaks the size of the hidden set. `PaginationFilter`
  then leaves out `X-Total-Count` and `last`, keeps `200`, and infers `next` from `returnedCount == limit`.
  That inference is correct because pages are refilled. In `mode: observe` nothing is dropped, so the
  delegate's total of the first window is passed through unchanged.
- **`max-scan` reached mid-refill.** Return the permitted items collected so far, which may be a short page.
  `max-scan` counts entities read from the delegate per request, and the last window is clamped so the count
  never exceeds it.
- **No cursor memo and no predicate push-down.** Both are later items (ARCHITECTURE cost-control items 2 and 3, AP-20).
  Every refill starts at storage offset `0`.
- **The `EntityQuery`** (filter and sort) passes to every delegate call untouched. The backend sorts the
  unfiltered set, and filtering preserves relative order.

## Steps

### Step 1: Expose the entity id through `PolicyCarrier`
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
- Acceptance: `mvn test -pl access-policy,product-shared-models,service-shared-models -am` is green. No behaviour change.

### Step 2: `PageRefill`, the pure refill arithmetic, with `PageRefillTest`
Put the loop in a package-private, storage-agnostic class so the arithmetic can be unit-tested without a PDP,
a resolver or a request context. The ticket expects the bugs to be here.
- New `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PageRefill.java` (final, static API, short
  class Javadoc). Suggested signature:
  `static <T> Mono<PagedResult<T>> fill(int offset, int limit, int overfetchFactor, int maxScan,
  BiFunction<Integer, Integer, Mono<PagedResult<T>>> fetch, Function<T, Mono<Boolean>> admit,
  Function<PagedResult<T>, Integer> total)`.
  `fetch` takes the storage offset and the window size. `total` derives the returned total from the first
  delegate page (Step 3 passes `null` or that page's total).
- The algorithm, fully reactive with no `block()` (use `Mono.expand`/recursive `flatMap`):
  - `window = (int) min((long) limit * overfetchFactor, maxScan - scanned)`. Compute it in `long` so a huge
    `limit` cannot overflow, and stop when the remaining scan budget is `0`.
  - Decide items **in order** (`concatMap`). Count admitted items into `skipped` until `skipped == offset`, then
    collect them until `collected == limit`. Stop deciding as soon as `limit` items are collected, so the rest
    of a window costs no PDP call.
  - After each window, `scanned += page.items().size()` and the storage offset advances by the same amount.
    Stop when the page is full, when `page.items().size() < window` (the match set is exhausted, which also
    covers an empty page), or when `scanned >= maxScan`.
  - Return `new PagedResult<>(collected, offset, limit, total)` and always emit a page, an empty one too.
    Errors from `fetch`/`admit` propagate unchanged, so `StorageException(LIST, …)` stays intact.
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
  - a bounded number of `fetch` calls for a sparse collection, as an exact expected count
    (`ceil(scannedNeeded / window)`) rather than a loose upper bound;
  - `max-scan`: the summed window sizes requested never exceed `maxScan`, the last window is clamped, and the
    returned page is the collected prefix;
  - `admit` is never called after `limit` items are collected;
  - the returned `offset`/`limit` are the client's values, and the total is whatever `total` derived;
  - `limit × factor` overflow (`Integer.MAX_VALUE` limit) is clamped by `maxScan`.
- Use named constants for every number, as the project requires (no magic constants).
- Acceptance: `mvn test -pl access-policy -Dtest=PageRefillTest` is green, and no production caller exists yet.

### Step 3: Refill the decorator's list methods
`access-policy/.../PolicyEnforcingEntityRepository.java`:
- `findEntities(offset, limit, Class, EntityQuery, ids, types)`: read `ServerRequestContext.currentRequest()` on
  the calling thread, as `get` does. If there is no request or the class is ungoverned, call the delegate
  unchanged. Otherwise call `PageRefill.fill(...)`:
  - `fetch` calls the delegate's same overload with `(storageOffset, window)` and the unchanged `query`, `ids` and `types`;
  - `admit` takes the id from `policyCarriers.idOf(entity)` and runs
    `decide(entity, resourceType(id, entity.getClass()), id, subject).map(d -> admits(d, method, type, id, subject))`.
    An entity without an id is **dropped**, because it fails closed, and that is logged at `WARN` with its
    class only. Observe mode still admits it, through `admits` with an `entityUnrenderable`-style decision;
  - `total` is `null` in `enforce` and the first page's `totalCount()` in `observe` (see Decisions);
  - the subject is `SubjectResolutionFilter.subjectOf(request).orElse(Subject.ANONYMOUS)`, as in `get`.
- `findEntities(offset, limit, entityType, Class, EntityQuery)`: route it through the refilling full overload
  (`findEntities(offset, limit, entityClass, query, null, entityType)`), so the logic exists only once.
- `findEntitiesPolymorphic(...)`: if there is no request, or none of the classes `typeToClass` yields for the
  comma-separated `types` is governed, call the delegate unchanged. Otherwise refill. An item whose
  **runtime class** is ungoverned is admitted without a decision. It must not reach `decide`, because there
  `ResolvedPolicies.NONE` would apply `default-decision: deny` to a type that `get` never governs.
- Read `properties.getOverfetchFactor()`/`getMaxScan()` once per call.
- Javadoc: drop "and so do lists until AP-12" from the class comment and say that lists are refilled. In
  `AccessPolicyProperties`, widen `maxScan` to "Maximum number of entities one list request reads from storage, to
  refill a page or compute an exact total". Update the `(AP-12)` remark on the renderer line in `decide` only if
  it is wrong now. Keep the file's tab indentation and sparse comments.
- `PolicyEnforcingEntityRepositoryTest`: add parameterized list cases for both overloads and the polymorphic one:
  - a list outside a request passes through, identical to the delegate result;
  - an ungoverned class passes through with the delegate's total;
  - an enforced list drops denied entities and returns a `null` total, with the client's offset and limit;
  - observe mode returns the delegate's page and total and logs `OBSERVED_DENIAL`;
  - a polymorphic list with an ungoverned item under `default-decision: deny` keeps that item;
  - an id-less governed entity is dropped in enforce and kept in observe;
  - the window passed to the delegate is `limit × overfetch-factor`;
  - the query, ids and types are passed through untouched.
- `product-catalog/.../storage/PolicyEnforcingEntityRepositoryContractIT`: the existing
  `listOfTheGovernedTypeEmitsAnEmptyPage` must stay green. Update its comment only if it now reads wrongly.
- Acceptance: `mvn test -pl access-policy` is green, and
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
- Sort preservation is asserted on PostgreSQL only. With a `sort` parameter (as `ListQueryIT` uses it), the
  concatenated permitted pages equal the permitted subsequence of the unfiltered sorted list (identity A's
  pages). Gate it the way `ListQueryIT` does (`environment.getActiveNames().contains(POSTGRESQL_ENVIRONMENT)`
  with an assumption), and add a comment citing `KnownDeviation.SORT_IS_IGNORED` for Orion-LD and Scorpio.
- Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyPaginationIT -DskipTests` is green on
  the default broker and with `-Dbroker=postgresql`.
- Docs: in `doc/access-policies/TICKETS.md` AP-13, add one line saying that AP-12 returns a `null` total for a
  refilled list, and that the past-the-end `206` must be handled there.
