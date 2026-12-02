# Implementation Plan: TMForum - Access Policies - 15 - total-count modes

## Overview
AP-13 (`doc/access-policies/TICKETS.md` § AP-13). Make the `PagedResult.totalCount` the access-policy port decorator
returns follow `access-policy.total-count`. Then `PaginationFilter`'s `X-Total-Count`, `Link` (`last`/`next`) and
`200`/`206` describe the collection the caller can see, or say nothing. Today (AP-12) every refilled list returns a
`null` total. `AccessPolicyProperties.TotalCount {EXACT, OMIT, UPSTREAM}` and `max-scan` already exist and are
validated by `AccessPolicyConfigurationGuard`. This ticket only applies them. `PaginationFilter` and `storage-api` stay
unchanged.

### Decisions fixed by this plan
- **Which total each mode returns** (paged path, `limit != null`). `u` is the total that the delegate's pages report:
  - `OMIT` → `null`.
  - `UPSTREAM` → `u`, unchanged, possibly `null`. It leaks the size of the hidden set on purpose.
  - `EXACT` → the number of admitted entities in the whole match set, under these rules:
    - `u == null` (NGSI-LD without `general.countHeader`): `null`. Nothing to correct, and no extra scan.
    - `u > max-scan`: `null` (degrade to `omit`). The scan to count would run out of budget anyway, so do **not**
      scan past the page.
    - Otherwise keep reading after the page is full. Use windows of `min(maxWindow, budget left)` and decide every
      item, all within the **same** `max-scan` budget as the refill. Stop at the first short window, which means
      the collection is exhausted, and return the admitted count.
      If the budget runs out and the existing one-entity probe still finds an entity (the collection grew
      concurrently), return `null`. The counting phase **never** raises `ScanBudgetExhaustedException`. That `400`
      stays reserved for a page that cannot be filled (AP-12 behaviour, unchanged).
    - Every counting path returns one formula: `skipped + collected.size() + admittedBeyond`. `admittedBeyond`
      counts the items admitted after the page was full, both in the window that filled the page and in the
      counting windows, and is 0 when the page never filled.
    - When the refill already hit a short window, no extra read is needed. That window may both fill the page and
      admit items after it (B at `offset=50&limit=5` reads all 100 in one window of 220: skipped 50, collected 5,
      `admittedBeyond` 5, total 60). It also covers an offset past the permitted count (`admittedBeyond` 0).
- **Unpaged path** (`limit == null` in `PolicyEnforcingEntityRepository.enforced`): `UPSTREAM` passes
  `page.totalCount()`, and `EXACT`/`OMIT` return `null`. There is no client page, and `null` is never wrong.
- **`observe` mode**: unchanged. The page is returned as is, total included, because nothing is filtered.
- **Status of a page at or past the permitted count** (`pagePastThePermittedCountIsEmpty`): **`206`**, with
  `X-Total-Count` set to the permitted count. `PaginationFilter.isPartial` already answers an ungoverned list past its
  end the same way, so the status does not reveal that filtering is active, and `PaginationFilter` stays unchanged.
  Under `omit` or a degraded `exact` it is `200`. Under `upstream` it is `206` with the unfiltered total.
- **Errors**: PDP and fetch errors during the counting scan propagate unchanged, like the rest of the refill.

## Steps

### Step 1: total-count modes in `PageRefill`
Files: `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PageRefill.java`,
`PolicyEnforcingEntityRepository.java` (call site only),
`access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PageRefillTest.java`.

- Add an `AccessPolicyProperties.TotalCount` parameter to `PageRefill.fill(...)`, or to `RefillBounds` if that reads
  better. Implement the rules from "Decisions fixed by this plan" inside `Refill`:
  - Record the upstream total from each fetched page and keep the latest non-null one.
  - In a counting `EXACT` (`u != null` and `u <= max-scan`), `decide` must not stop at `limit` (`takeUntil`). Items
    after the one that fills the page are still decided and counted, just not collected. A degraded `EXACT`
    (`u == null` or `u > max-scan`) has no count to compute and behaves exactly like `OMIT`: it keeps today's
    `takeUntil` early stop and adds no counting phase. `OMIT`/`UPSTREAM` keep the early stop too, so none of them
    makes extra PDP calls. `u` is only known after the first fetch, so decide this per window from the latest `u`.
  - Add a counting phase after the page is full. Use `maxWindow`-sized windows clamped to the budget left, reuse
    `admitted(...)` with `DECISION_CONCURRENCY`, and keep the probe semantics for "budget spent, collection
    continues", which leads to a `null` total.
  - Build the final `PagedResult` with the computed total instead of the hard-coded `null`.
- Update the class and `fill` Javadoc. "The total is always null" is no longer true. State per mode what the total is
  and that only an unfillable page errors. Keep the doc short.
- `PolicyEnforcingEntityRepository.enforced` passes `properties.getTotalCount()` to `fill`. The unpaged branch
  changes in step 2.
- Name every new number as a constant, as the class already does.
- Tests in `PageRefillTest`, parameterized with `@ParameterizedTest`/`@MethodSource` and records, following the
  file's existing `Hiding`/`BudgetCase` style. The fake `Storage` must be able to report a total or `null`:
  - `EXACT`, total within budget: the total equals the permitted count over the whole collection, for pages at the
    start, in the middle, at the end and past the end. Every item is decided at most once.
  - `EXACT`, `u > maxScan`: total `null`, no fetch beyond what the page needs (assert the fetched windows), and the
    same number of PDP decisions as `OMIT` on the same storage (assert the `admit` counter).
  - `EXACT`, page filled and collection exhausted in the same window, with admitted items after the page: the total
    includes them (`skipped + collected.size() + admittedBeyond`), and only that one window is fetched.
  - `EXACT`, budget spent while counting and the probe finds more: total `null`, no error, and the page is intact.
  - `EXACT`, `u == maxScan` (storage of exactly `maxScan` items reporting that total): the counting scan spends the
    whole budget on a full last window, then one probe fetch at offset `maxScan` comes back empty, so the total is
    the permitted count, not `null`, and there is no error. "Budget spent" must not degrade before the probe runs,
    and the degrade check is `u > maxScan`, not `u >= maxScan`. AP-12 pins the same edge for the page.
  - `EXACT`, `u == maxScan + 1`: degrades, total `null`, and the same fetched windows and `admit` count as `OMIT`.
  - `EXACT`, `u == null`: total `null`, no counting scan (assert the fetched windows), and the same number of PDP
    decisions as `OMIT` (assert the `admit` counter).
  - `OMIT`: total `null`. The fetched windows are identical to the AP-12 behaviour, with no extra decisions.
  - `UPSTREAM`: the total is the storage's unfiltered total, or `null` when the storage reports none.
  - The existing `ScanBudgetExhaustedException` cases still raise only when the page itself cannot be filled.
- Acceptance: `mvn test -pl access-policy` passes. The existing AP-12 assertions keep passing, apart from the
  "total must be null" one (`PageRefillTest` line ~182), which becomes mode-dependent.

### Step 2: decorator branches, decorator tests and docs
Files: `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingEntityRepository.java`,
`access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingEntityRepositoryTest.java`,
`doc/access-policies/ARCHITECTURE.md`, `doc/access-policies/TICKETS.md`.

- `enforced(...)` unpaged branch (`limit == null`): the total is `page.totalCount()` under `UPSTREAM` and `null`
  otherwise. Leave `observed(...)` unchanged, and pin that with a test.
- `PolicyEnforcingEntityRepositoryTest`: replace the two `assertNull(page.totalCount())` assertions (lines ~835 and
  ~889) with a test parameterized over `TotalCount`. Cover both `findEntities` and `findEntitiesPolymorphic`, paged
  and unpaged. Also check that `observe` returns the delegate's total in every mode.
- `ARCHITECTURE.md`:
  - Line ~446, above the `total-count` table: drop "Not implemented yet: until AP-13, a refilled list always behaves
    as `omit` below."
  - Configuration table row (~line 546): drop "Not applied yet. Until AP-13 …" and describe the applied behaviour,
    including the `206` decision for a page past the permitted count.
  - Example YAML comment (~line 603): drop "not applied until AP-13".
  - Keep the `total-count` table (~line 448) consistent: `exact` with no upstream total → `null`, `upstream` leaks.
- `TICKETS.md` § AP-13, the bullet "AP-12 returns a `null` total for every refilled list … This ticket decides which
  status is correct" (~line 737): reword it to state the decision, i.e. a page at or past the permitted count answers
  `206` with `X-Total-Count` set to the permitted count, like an ungoverned list past its end, and is pinned by
  `AccessPolicyPaginationIT.pagePastThePermittedCountIsEmpty`.
- Acceptance: `mvn test -pl access-policy` passes, and `mvn test -pl common -am` still compiles and passes.

### Step 3: `AccessPolicyPaginationIT` parameterized over `total-count`
File: `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyPaginationIT.java`. If a
helper is needed, add it to `AccessPolicyTestSupport.java`.

- Parameterize the class with `@ParameterizedClass` and `@MethodSource` over a `PaginationCase` record
  `(TotalCount totalCount, int maxScan)` with four cases:
  - `EXACT` with the default `max-scan`
  - `EXACT` with `max-scan` below the fixture, e.g. 50, as a named constant (the degrade case)
  - `OMIT`
  - `UPSTREAM`

  `@MicronautTest` does not combine with `@ParameterizedClass`. Follow
  `product-catalog/.../storage/PolicyEnforcingEntityRepositoryContractIT`: start the context per invocation in
  `@BeforeParameterizedClassInvocation` with `FirstMatchConfigContextBuilder`, the `AccessPolicyTestSupport`
  properties, `access-policy.enabled=true`, `access-policy.total-count` and `access-policy.max-scan`. Also start
  the `EmbeddedServer` and point an `HttpClient` at its URL. If that turns out impractical with `AbstractApiIT`, use
  an abstract base class plus one thin subclass per case carrying `@Property` values, and say why in the commit
  message.
- Fixture: raise `OFFERING_COUNT` to 100 and keep the 40 % deny pattern (`DENIED_SLOTS` {0,2} of 5), which gives 60
  permitted. The fixture does not depend on the mode, so create it once and reuse it across invocations when
  possible. Each invocation keeps its own run tag only if reuse is not possible.
- Assert **headers and status**, not only the body. Read `X-Total-Count`, `Link` (parse `rel="next"`/`rel="last"`
  and their `offset`) and the status on every page. `PaginationFilter` answers `206` iff a total is set and the page
  returns fewer items than it. `last` sits at `((total - 1) / limit) * limit`. `next` is present iff
  `offset + limit < total`, or, with no total, iff the page is full. Every expectation below follows from those rules
  and is written into the test as a constant per mode, never read back from the response.
- Degraded-case rule. The client offset indexes B's *permitted* subsequence, not storage. A page fills only if
  `offset + limit` admitted entities exist among the first `max-scan` storage entities. Brokers do not guarantee
  creation order (both ignore `orderBy`), so that number cannot be derived from fixture indices. Compute
  `permittedWithinBudget` from storage order instead: request A's `offset=0&limit=DEGRADED_MAX_SCAN` page, which is
  within budget for A (A admits every entity, so the page fills after exactly `max-scan` reads), and count the ids not
  in `deniedToB`. With the creation-order fixture that is 30, but the test never hard-codes it. Rule: a B page answers
  `200` iff `offset + limit <= permittedWithinBudget`, otherwise `400` (`ScanBudgetExhaustedException`, AP-12
  known deviation).
- Per test and mode (B sees 60 of 100, A sees all 100):
  - `pagesIndexThePermittedSubsequence` (limits 1, 5, 7; trim to 5 and 7 if the runtime grows too much):
    - `EXACT`: every page `206` with `X-Total-Count: 60`, including the last one (it returns at most `limit` < 60
      items). `last` at 59 / 55 / 56 for limit 1 / 5 / 7. `next` on every page but the last. The pages join to
      exactly the permitted set.
    - `OMIT`: every page `200`, no `X-Total-Count`, no `last`. `next` iff the page is full, so the last page of
      limit 1 and 5 (full) still carries `next`, and the one of limit 7 (4 items at offset 56) does not. The pages
      join to the permitted set.
    - `UPSTREAM`: every page `206` with `X-Total-Count: 100`. `last` at 99 / 95 / 98, an offset into the hidden set,
      and `next` on every page including the last permitted one (`offset + limit < 100`). Comment these assertions
      as a deliberate leak check, so nobody enables the mode by accident. The pages still join to the permitted set.
    - `EXACT` degraded: loop over offsets while `offset + limit <= permittedWithinBudget` and assert `200`, a full
      page, no `X-Total-Count`, no `last` and `next` present. At the first offset past the rule assert `400` and stop.
      The collected ids have no duplicates, number exactly the offset reached, and are all in the permitted part of
      A's budget page.
  - `pagePastThePermittedCountIsEmpty` (offsets 60, 61, 160, limit 5): an empty body and `X-Result-Count: 0`, with
    `206` and `X-Total-Count: 60` under `EXACT`, `200` and no total under `OMIT`, and `206` with
    `X-Total-Count: 100` under `UPSTREAM`. Under the degraded case each offset breaks the rule
    (`offset + limit > permittedWithinBudget`), so assert `400`. Rewrite the Javadoc, which currently says "AP-13
    brings a total back".
  - `permittedSubjectSeesEveryOffering` (A, `limit=OFFERING_COUNT`): `200` in `EXACT` (total 100), `OMIT` and
    `UPSTREAM` (total 100), since the page returns the whole total. Degraded: the refill reads 50, collects 50 < 100
    and the probe finds more, so it asserts `400`, as TICKETS.md § AP-13 allows.
  - `windowStaysWithinTheBrokerPageCap` (B, `limit=300`, returns 60): `200` under `EXACT` (60 of 60) and `OMIT`,
    `206` under `UPSTREAM` (60 of 100). Degraded: skipped with `assumeTrue`, because the window is clamped to the 50
    budget, below `max-window`, so the test would no longer exercise the broker cap.
  - `refillKeepsTheSortOrder` (PostgreSQL only): A's reference request (`limit=OFFERING_COUNT`) answers `200` in the
    three non-degraded cases. B's pages of `SORTED_PAGE_SIZE` answer `206` under `EXACT` (total 60) and `UPSTREAM`
    (total 100) and `200` under `OMIT`. Degraded: assert the reference request answers `400`, then skip the order
    comparison (`assumeTrue` after the assertion).
  - `aTypeFilterIsAnAttributeFilterAndListsNoOfferingAsACategory`: `200` and an empty body in every case. The
    category endpoint is ungoverned and its filter matches nothing, so no refill or budget applies, and a total of 0
    (or none) never makes `206`.
- Run on all three storages:
  - `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyPaginationIT -DskipTests`, which defaults to
    orion-ld
  - the same command with `-Dbroker=scorpio`
  - the same command with `-Dbroker=postgresql`

  Also re-run `PolicyEnforcingEntityRepositoryContractIT` on one storage. With a permit-all PDP, `exact` must equal
  the adapter's total, which the contract already allows.
- Acceptance: the AP-13 criteria hold on all three storages. `exact` over 100 with 40 hidden gives `X-Total-Count: 60`,
  a `last` link inside the 60, and `206`. Past `max-scan` there is no total and no `last`, the status is `200`, and
  a B page answers `200` iff `offset + limit <= permittedWithinBudget`, `400` otherwise.
