# Implementation Plan: TMForum - Access Policies - 18 - Close the reference-port existence oracle

## Overview
This plan closes correction D2 with **option 1**. `ReferenceValidationService` reads through
`ReferenceReadRepository`, so `PolicyEnforcingEntityRepository` never sees those reads. We add
`PolicyEnforcingReferenceReadRepository`, a `@Primary` decorator of that port in `access-policy`. It drops every
reference the calling subject may not read, so a hidden entity resolves exactly like an unknown id: no existence
signal and no version label. The decision is the one `PolicyEnforcingEntityRepository.get` already makes, which means
the same cache, the same exemptions and the same observe mode. The outcome is recorded in `DECISIONS.md`.

Two prerequisites follow from reusing that gate. Every module that validates a reference to a governed type must be
able to render that type for the PDP, so the policy resource views move next to their carriers in the shared-models
modules (Step 2). And `ContractPolicyCheck` reads the offering through the same gate, so an offering accepted as an
external reference cannot be confirmed by the contract `403` either (Step 3). A third one is that the request must
reach the decorator wherever the reference lookup is subscribed, including inside `AbstractApiController.patch` after
its async `get` and in the handlers that enter `create`/`patch` after an async step (Step 3). A fourth is that a module
which cannot decide a governed type, because its carrier is not on the classpath, drops such references instead of
passing them through (Step 3).

**Decided trade-off (wistefan, PR #28): hiding existence wins.** A caller can name a locally stored offering that is
hidden from it at `catalog` under an href on a `references.external-hosts` host. The order or quote is then created
(`201`), exactly as for an unknown external id. The offering's contract policy is not enforced, and the "no smuggling
under another type or version, not even as external" guard in `ReferenceValidationService.resolve` does not apply to
hidden ids. This is a **contract-policy bypass**, limited to deployments that configure external hosts. It is accepted
on purpose, because the alternative (`403`) confirms that the offering exists. AP-9 names it as a bypass (Step 5).

Facts verified on `access-policy` (HEAD `d1a53257`):
- **The port and its adapters.** `ReferenceReadRepository` (`storage-api`) has `referenceExists`, `findReference` and
  the default `findReferences`. Its only production consumer is `ReferenceValidationService.storedReferences`, which
  makes one `findReferences` call per reference list. `AbstractApiController.getCheckingMono` zips one call per list.
  Both adapters already carry `@StorageAdapter`: `BrokerBackedReferencesRepository` (`notEnv = postgresql`) and
  `PostgresReferencesRepository` (`env = postgresql`). No qualifier work is needed.
- **Governed types.** The carriers are `ProductOfferingPolicyCarrier`, `ProductSpecificationPolicyCarrier`,
  `CatalogPolicyCarrier`, `CategoryPolicyCarrier` and `ServiceSpecificationPolicyCarrier`.
  `ProductOfferingRef` cannot pin a version (it does not override `getReferenceVersion`). `ProductSpecificationRef`
  and `CategoryRef` can, so the version-pin probes use those two.
- **Ordering of checks.** `ProductOrderingApiController` and `QuoteApiController` run `getCheckingMono` (reference
  validation) **before** `ContractPolicyCheck`. A hidden offering will therefore fail with `400` before the contract
  `403` can confirm that it exists.
- **Resource views.** `gated` renders the entity through `PolicyResourceRenderer`, which throws
  `EntityUnrenderableException` for a governed class without a `PolicyResourceView`. `PolicyDecider` turns that into a
  denial without a PDP call. Only `product-catalog` (offering, catalog, category, product specification) and
  `service-catalog` (service specification) register views. The carriers live in the shared-models modules, so the
  types are governed in product-ordering-management, quote, the inventories, customer-bill-management and the rest,
  where no view exists. Each view maps through its module's `TMForumMapper` to the serving API's generated VO, which
  the other modules do not have. `PolicyResourceViews` fails the boot on two views of related types.
- **External references.** When the decorator drops a hidden id, `ReferenceValidationService.resolve` sees
  `stored == null`. A reference the classifier marks `EXTERNAL` (an href on a `references.external-hosts` host) is
  then accepted and counted `external/skipped`, exactly like an unknown external id. `ContractPolicyCheck` reads the
  offering through the unfiltered adapter (`delegate.get`), skips an unknown id, and decides a stored one. So a hidden
  offering under an external href would answer the contract `403` where an unknown one answers `201`.
- **PDP call coalescing.** `DecisionCache.decide` already merges concurrent lookups of one `DecisionKey` (`inFlight`).
  The key is policy uid, digest, scope, action and subject, plus the resource only for resource-constrained policies.

## Steps

### Step 1: Expose the read gate and a stored-type lookup for reuse
The reference decorator must decide exactly what `get` decides, but with a request it captured itself. Today `get`
reads `ServerRequestContext` on the calling thread.

- `access-policy/.../PolicyEnforcingEntityRepository.java`: move the body of `get` after the request lookup into a
  package-private method such as `<T> Mono<T> gated(HttpRequest<?> request, URI id, Class<T> entityClass)`. `get`
  keeps its current behaviour and delegates to it. The method returns the entity if the subject may read it (or if
  `observe` mode admits it), and empty otherwise. Do not change the observe logging, the owner exemption or the
  PDP-failure handling.
- `access-policy/.../PolicyCarriers.java`: add `Optional<Class<?>> governedTypeOf(String entityType)`. It returns the
  carried class whose carrier lists `entityType` in `entityTypes()`, and is empty for an ungoverned or null type.
  - Key this lookup on the **stored type** from `StoredReference.type()`, not on the id's type segment.
    `ReferenceValidationService` accepts a reference by its stored type, so an id whose segment is not its stored
    type must not bypass the check.
  - Precompute the map in the constructor, next to `governedEntityTypes`.
- Tests:
  - `PolicyCarriersTest`: add parameterized cases for a governed type, an ungoverned type and null.
  - `PolicyEnforcingEntityRepositoryTest`: the existing tests must stay green. Add one case showing that `gated`
    with an explicit request decides like `get`.
- Acceptance: `mvn test -pl access-policy -am` is green and no behaviour changes.

### Step 2: Move the policy resource views next to their carriers
Today a governed type has a view only in the module that serves it. Every other module that holds the carrier denies
a read of that type as `ENTITY_UNRENDERABLE`, without a PDP call. Step 3 reads governed references in every module, so
without this step every policy-carrying offering, specification, catalog or category referenced from an order, a
quote, an inventory item or a bill would be dropped and answer `400` in `enforce`.

- Chosen approach: one view per governed type, in the shared-models module that holds its carrier. A module that has
  the carrier on its classpath then also has the view, and `PolicyResourceViews` still sees exactly one view per type.
  - `product-shared-models`: add a model-only codegen execution of the product-catalog spec
    (`api/tm-forum/product-catalog`, `generateApis=false`, `generateModels=true`, a package of its own such as
    `org.fiware.tmforum.product.policyview.model`) and a MapStruct `PolicyViewMapper` with the four domain → VO
    mappings (and the nested ones they need), copied from product-catalog's `TMForumMapper`. It uses `IdHelper` (`common`) and
    copies the parts of product-catalog's own `MappingHelper` those mappings need.
  - Move `ProductOfferingResourceView`, `ProductSpecificationResourceView`, `CatalogResourceView` and
    `CategoryResourceView` from `product-catalog/.../accesspolicy/` into `product-shared-models` and switch them to
    `PolicyViewMapper`.
  - `service-shared-models`: the same for the service-catalog spec and `ServiceSpecificationResourceView`.
  - Delete the old views in `product-catalog` and `service-catalog`. Two views of one type would fail the boot.
  - Keep the `@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")` on every view. The
    shared-models modules already see `access-policy` through `common` (provided).
  - `PolicyResourceViews`: the `INFO` log and its comment ("most modules carry types they never read by id") no
    longer hold. Every carried type now has a view wherever its carrier is, so log the unviewed list at `WARN`.
- Equivalence. The decision must not depend on which module asks, so the shared view must render what
  `retrieve<Type>` returns in the serving module:
  - `product-catalog` and `service-catalog`: a parameterized test per governed type. For a fully populated entity
    (nested refs, `@schemaLocation` extensions, policy terms), `PolicyResourceRenderer.render(entity)` equals the
    module's own `TMForumMapper.map(entity)` serialized through the HTTP `JsonMapper`. This fails when a mapping
    changes in one place and not in the other.
  - `product-shared-models` and `service-shared-models`: a test that every `PolicyCarrier` in the module has a
    `PolicyResourceView` for its carried type in the same module, so a new carrier without a view fails the build.
  - `product-ordering-management` (and `quote`): a context test with `access-policy.enabled=true` that
    `PolicyResourceViews.find(ProductOffering.class)` is present. The end-to-end proof is Step 4's ordering and quote
    rows, where a permitted offering reaches the PDP and validates.
- Alternatives considered:
  - Registering views in each consuming module duplicates the mapping once per module, with the same VO problem.
  - A view-less render for reference checks (type and id only) would decide a resource-constrained policy differently
    from the serving module. That either reopens the oracle or drops permitted references.
- Acceptance: `mvn test -pl product-shared-models,service-shared-models,product-catalog,service-catalog -am` is green.
  The existing access-policy ITs in `product-catalog` stay green unchanged **with Step 2 alone**. Step 3's decorator
  breaks some of their fixtures, and Step 4 lists them and their fixes.

### Step 3: `PolicyEnforcingReferenceReadRepository`, the decorator of the reference port
New file `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingReferenceReadRepository.java`.

- **Bean declaration.** `@Singleton @Primary @Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`.
  It implements `ReferenceReadRepository` and injects `@StorageAdapter ReferenceReadRepository delegate`. Following
  AP-02, it never names an adapter class.
  - It also injects `PolicyEnforcingEntityRepository` and `PolicyCarriers`.
  - Add `getDelegate()`, as on the entity decorator, so the wiring can be asserted.
- **Behaviour on each call.**
  - Read `ServerRequestContext.currentRequest()` at method entry. Capture it there, not inside the returned
    pipeline, so the decision does not depend on the thread that later subscribes or emits. Method entry is only the
    request thread when the caller makes it so; see "The request on every check path" below.
  - If there is **no request** (migrator, outbox, notifications, startup), return the delegate's answer unchanged.
    Infrastructure callers read unfiltered.
  - Otherwise, for every `StoredReference` the delegate emits:
    - If `ref.type()` is not a governed type at all, pass the reference through. Ungoverned types are never decided,
      as in `get`.
    - If `ref.type()` is governed but its carrier is **not on this module's classpath**
      (`policyCarriers.governedTypeOf(ref.type())` is empty), drop it under `enforce` and admit it with the usual log
      under `observe`. The reference cannot be decided here, so it fails closed, like an unrenderable entity. This
      matters because free-typed refs take the caller's `@referredType`: `EntitySpecificationRelationship`
      (`service-shared-models`) can name a `ProductSpecification` from `document-management`, `service-catalog`,
      `service-inventory` or `service-order-management`, none of which carries `product-shared-models`. Without this
      rule those modules would pass the hidden id through and keep the oracle open.
      - "Governed at all" needs a list that does not depend on the classpath. Add `GovernedEntityTypes.ALL` to
        `access-policy` as a **literal** string set: `product-offering`, `product-specification`, `catalog`,
        `category`, `service-specification`. It cannot be computed there: the `below-common` enforcer rule allows
        only `storage-api`, so `IdHelper` (`common`) and the carried classes (shared-models) are out of reach. Do not
        add a dependency to compute it; the enforcer rejects it.
      - The decorator treats a type as governed when it is in `GovernedEntityTypes.ALL` **or** among the registered
        carriers' `entityTypes()`. In production the two agree (see the guard below); in unit tests the synthetic
        carriers (`"governed"`, `"node"`, …) stay governed without touching `ALL`.
      - Drift guards, none of them in the `PolicyCarriers` constructor. The access-policy unit tests build
        `PolicyCarriers` from synthetic types (`PolicyCarriersTest.GOVERNED_TYPE`, `PolicyResolverTest.NODE_TYPE` and
        `BROKEN_TYPE`, `PolicyCarrierTest`'s `"offering"`, `PolicyEnforcingEntityRepositoryTest`'s
        `Offering.class.getSimpleName()`), so a constructor check would break all of them. Instead:
        - A new `@Context` bean `GovernedEntityTypesGuard` (same `@Requires` as the other beans, next to
          `AccessPolicyConfigurationGuard`) fails the boot when a registered carrier names a type missing from `ALL`.
          Unit tests never construct it. Two context tests boot access-policy with a synthetic carrier bean, and both
          must stay green:
          - `PolicyEnforcingEntityRepositoryContextTest` (`"wiring-node"`) switches its carrier type and ids to a
            type from `ALL` (e.g. `catalog`). It is a wiring test, so the name does not matter.
          - `common`'s `CompositionEvictionHttpTest` boots an `EmbeddedServer` with `access-policy.enabled=true` and
            `test.characterization-carrier.enabled=true`, which registers `CharacterizationPolicyCarrier`
            (`"characterization-entity"`, outside `ALL`). Do not rename `CharacterizationEntity.TYPE`: the string is
            also a JSON literal in `CallbackRouteTest`, `ErrorResponseCharacterizationTest` and the notification
            tests. Instead add a test-only no-op guard in `common/src/test/.../rest/`, next to the carrier:
            `@Singleton @Replaces(GovernedEntityTypesGuard.class)` with the same
            `@Requires(property = CharacterizationPolicyCarrier.ENABLED_PROPERTY, value = "true")`. It exists only in
            that test context, so every other context still runs the real guard. Verify that `@Replaces` suppresses
            the `@Context` guard; if Micronaut wants a subtype, keep the check in an overridable method of a non-final
            `GovernedEntityTypesGuard` and let the test bean override it with a no-op. No production property is
            added to switch the guard off.
          - Before relying on this list, grep `src/test` of every module for `implements PolicyCarrier` and for
            subclasses of a carrier, and check which of them are beans in a context with `access-policy.enabled=true`.
            Today that finds the two above; `ContainmentFixture`'s and the other access-policy unit-test carriers are
            plain objects, not beans. Handle any new one the same way.
        - An `all-in-one` context test asserts that the union of all carriers' `entityTypes()` **equals** `ALL`. This
          is the only guard against a type in `ALL` that no carrier names, and against a renamed `@MappingEnabled`
          type. Each shared-models module's Step 2 coverage test also asserts that its carriers' types are in `ALL`.
      - Consequence: under `enforce`, those modules can no longer reference a governed type, even a permitted one.
        The fix for a module that needs it is a dependency on the carrier's shared-models module (which brings the
        view, Step 2), not a pass-through. No module is given that dependency in this ticket.
    - If the type is governed, keep the reference only if
      `entityDecorator.gated(request, URI.create(ref.id()), carriedClass)` emits. Otherwise drop it, which reads as
      "does not exist", so no version label is observable.
    - If the id is not a valid URI, the reference is governed but cannot be decided. Drop it (fail closed), as `admit`
      does for an unusable id.
- **The three methods.**
  - `referenceExists` and `findReference`: delegate, then filter through the gate described above.
  - `findReferences`: make **one** `delegate.findReferences(ids)` call, then decide each emitted reference once. The
    delegate already returns each distinct id once. Run the per-reference gates with bounded concurrency through
    `PageRefill.admitted` if it fits, otherwise a named concurrency constant. Do not fan out to `findReference`:
    ungoverned references stay in the delegate's single query, and the delegate keeps its dedupe and version semantics.
  - **Cost, stated plainly.** Validation does **not** stay at one query. `gated` starts with `delegate.get(id, class)`,
    and `PolicyResolver.resolve` may read the composition, so N governed references cost one port call plus N entity
    reads (plus composition reads on a cache miss), the same as N `get`s. This is accepted: reference lists come from
    one request body and are small, and the reads share `get`'s caches. A bulk `findEntities(ids=…)` per governed
    class would need a second, list-shaped gate and is not planned. Do not claim the PostgreSQL single-query property
    in Javadoc, tests or docs.
- **The request on every check path.** The "no request" pass-through is only safe if every request-driven lookup
  enters the port with the request in scope. Today it does not on PATCH, nor where a handler enters `create` or
  `patch` from inside an operator:
  - `ReferenceValidationService.findFailures` calls `findReferences` inside `Mono.defer`, so the port method is entered
    when the check is subscribed.
  - `AbstractApiController.patch(id, obj, Function checking, cls)` subscribes the check in `.flatMap(checking)`, after
    an async `repository.get`. The `ProductOrderingApiController` and `QuoteApiController` patches even build
    `getCheckingMono` inside that lambda. `PolicyEnforcingEntityRepository.get` and
    `ContractPolicyCheck.contractCheckFor` already note that the request context is not propagated into a storage
    pipeline, and on PostgreSQL (R2DBC) it certainly is not.
  - Some handlers call `create` or `patch` themselves from inside an operator, after an async step, so the context is
    already gone when those methods are entered (a grep of `src/main` for `create(`/`patch(` inside
    `flatMap`/`defer`/lambda bodies finds exactly these):
    - `DocumentSpecificationApiController.createDocumentSpecification`:
      `preparedSpec.flatMap(spec -> create(getCheckingMono(spec), …))`, after `attachmentService.offloadAttachments`.
    - `DocumentSpecificationApiController.patchDocumentSpecification`, both branches: without an attachment service,
      `retrieve(…).flatMap(existing -> … patch(…))` and its `switchIfEmpty(Mono.defer(() -> patch(…)))`; with one,
      `.flatMap(spec -> patch(…))` after the stored-spec read, `deleteOrphanedAttachments` and `offloadAttachments`.
    - `ExtendedAppliedCustomerBillingRateApiController.patchAppliedCustomerBillingRate`:
      `retrieve(…).doOnSuccess(…).flatMap(acbr -> patch(…))`.
    - (`AbstractSubscriptionApiController`'s `.then(create(Mono.just(…), …))` builds no reference check, so it needs
      nothing.)
  - Without a fix, a request naming a hidden id there would pass through unfiltered and answer differently from one
    naming an unknown id, version label included. `DocumentSpecification.entitySpecRelationship` takes its type from
    the caller's `@referredType`, so it can name a governed `ServiceSpecification` (a carrier `document-management`
    has); a `ProductSpecification` is covered by the "carrier not on the classpath" rule above.
  - **Chosen fix: re-establish the request's context in the controller, captured where the handler is entered.**
    - Add to `AbstractApiController`:
      `protected <R> Mono<R> inRequestContext(PropagatedContext context, Supplier<Mono<R>> body)`, returning
      `Mono.from(ReactivePropagation.propagate(context, Mono.defer(body)))`
      (`io.micronaut.core.async.propagation.ReactivePropagation`). It takes the context as an argument, never reads it
      itself, so it is correct wherever it is called. `Mono.defer` puts both the supplier (where a check is built) and
      the subscription (where `findReferences` is entered) inside the scope.
    - `AbstractApiController.patch` captures `PropagatedContext.getOrEmpty()` at its own entry and runs the check
      through it: `.flatMap(stored -> inRequestContext(context, () -> checking.apply(stored)))`. The `Mono<?>`
      overload goes through the same method. This covers every handler that calls `patch` directly.
    - The handlers listed above capture `PropagatedContext context = PropagatedContext.getOrEmpty()` as their first
      statement and wrap the whole call: `.flatMap(spec -> inRequestContext(context, () -> patch(id, spec,
      getCheckingMono(spec), DocumentSpecification.class)))`, and likewise for `create` and for the
      `switchIfEmpty(Mono.defer(…))` branch. Inside the scope, `patch`'s own capture sees the restored context, so no
      `patch`/`create` overload taking a context is needed.
    - `create(checkingMono, cls)` needs nothing **only when the handler returns its result directly**: it subscribes
      the checking mono first, on the server's subscription. A handler that calls `create` inside an operator must
      wrap it as above.
    - Rule for the future, in the `inRequestContext` Javadoc: a handler that enters `create` or `patch` after an
      async step wraps the call in `inRequestContext` with the context captured at handler entry.
  - `ContractPolicyCheck` is not affected by this fix: both `ProductOrderingApiController` and `QuoteApiController`
    call `contractCheckFor` through `getContractCheck` at handler entry, on the request thread, and only the returned
    function runs inside the patch lambda. The fix is for `findReferences`.
  - **Rejected: reading the request from the Reactor context** in the decorator (`Mono.deferContextual` with
    `ReactorPropagation.findPropagatedContext`). It depends on the server writing the `PropagatedContext` into the
    subscriber context, it would be a second mechanism next to `get`'s thread-local read, and it would still miss a
    lookup made inside an operator that the server's context does not reach. Use one mechanism.
  - **Verify it before relying on it.** If `ReactivePropagation` is not on `common`'s classpath under that name, find
    the Micronaut 5 equivalent (`micronaut-core`'s `io.micronaut.core.async.propagation` package) or open a scope with
    `try (PropagatedContext.Scope s = context.propagate())` around both the `apply` and the subscription. Either way,
    the unit test and the PATCH IT rows below must show that the request is present.
  - **Re-run the audit when implementing.** `grep` `src/main` again for `create(`/`patch(` inside an operator or
    lambda body (multi-line bodies included), and for any other consumer of `getCheckingMono` or
    `ReferenceValidationService` that builds or subscribes a check after an async step. Wrap each one as above and
    list every site in the PR, the three above included.
  - Unit tests:
    - `common`'s `AbstractApiControllerTest`: `repository.get` emits on another scheduler
      (`publishOn(Schedulers.boundedElastic())`), and both the `checking` lambda and the subscription of the mono it
      returns see `ServerRequestContext.currentRequest()`. Parameterize over the `Mono<?>` and `Function` overloads.
      Add a case where `patch` and `create` are entered off-thread inside `inRequestContext(capturedContext, …)` and
      the check still sees the request.
    - `document-management`: a `DocumentSpecificationApiControllerTest` whose `AttachmentService.offloadAttachments`
      and `retrieve` emit on `Schedulers.boundedElastic()`. Parameterize over create, patch with and without an
      attachment service, and the patch of an id that is not stored (the `switchIfEmpty` branch). Assert that the
      reference port's `findReferences` is entered with `ServerRequestContext.currentRequest()` present.
    - `customer-bill-management`: the same for `ExtendedAppliedCustomerBillingRateApiController`'s patch, with
      `retrieve` emitting off-thread.
    - `PolicyEnforcingReferenceReadRepositoryTest`: a reference whose stored type is in `GovernedEntityTypes.ALL` but
      has no carrier is dropped under `enforce` without a gate call, and admitted under `observe`.
    - `GovernedEntityTypesGuardTest`: a registered carrier naming a type missing from `GovernedEntityTypes.ALL` fails
      the guard; carriers within `ALL` pass.
    - `PolicyEnforcingReferenceReadRepositoryTest`: a synthetic carrier's type outside `ALL` is still decided through
      the gate.
- **PDP calls.** Do not add a cache of your own. Decisions go through `DecisionCache` inside `gated`, so references
  that share a policy cost one PDP call per (policy, subject), and repeated validation within `decision-ttl` costs
  none.
- **PDP outage, a stated choice.** The decorator behaves like `get`. A denial under `enforce` without `fail-open`
  drops the reference, so it is reported as missing (`400`). Failures are never cached, so during an outage each
  governed reference in a bulk validation costs its own failing PDP call (bounded by the concurrency above and by the
  size of the body). This is accepted on purpose: `failOnPdpOutage` (the list path's `503`) is **not** applied here,
  because an unknown id never reaches the PDP and answers `400`, while an existing governed id would answer `503`,
  which reopens the oracle for the length of an outage. Record this in Step 5's decision.
- **The contract check reads through the same gate.** Inject `PolicyEnforcingEntityRepository` into
  `ContractPolicyCheck` (both beans share the same `@Requires`). In `contractCheckFor`, replace
  `delegate.get(id, entityClass)` with `entityDecorator.gated(request, id, entityClass)` when a request is present,
  and keep `delegate.get` when there is none. An offering the caller may not read is then skipped like an unknown id.
  - This matters only for references classified `EXTERNAL`. A hidden offering under a local href is already dropped
    by reference validation (`400`). Under an external href it is accepted as `external/skipped`, and without this
    change its contract `403` would confirm that it exists, while an unknown id answers `201`.
  - The cost is the decided bypass from the Overview: such an order or quote is written naming the local, restricted
    offering id, and its contract policy is never asked. Do not soften this in Javadoc or docs.
  - `ReferenceValidationService.resolve`: qualify the "not even as external" comment. The guard holds for every
    stored reference the caller can see. A hidden one is dropped by the decorator first, so it is skipped as
    external, by the decision in AP-9.
  - It costs no PDP call: the catalog decision is the one reference validation just cached (same `DecisionKey`).
  - Unit test in `ContractPolicyCheckTest`: an offering hidden at `catalog` is skipped (no contract decision, no
    error), a permitted one is decided as before, and without a request the check still reads unfiltered.
- Keep the class Javadoc to the density of `PolicyEnforcingEntityRepository`: a few lines saying what is dropped, why
  (D2 and AP-5) and the pass-through cases.
- Unit tests in `access-policy/src/test/.../PolicyEnforcingReferenceReadRepositoryTest.java`. Use Mockito for the
  delegate and the entity decorator, or the real decorator with `StubPolicyDecisionPoint`, following
  `PolicyEnforcingEntityRepositoryTest`. Parameterize over the three methods where the case allows:
  - Permitted governed reference: emitted unchanged, version included.
  - Denied governed reference: empty or dropped.
  - Ungoverned reference: passes without a gate call.
  - No request: pass-through, with no gate and no PDP call.
  - `observe` mode: a denied reference is still emitted.
  - PDP failure under `enforce` without `fail-open`: the reference is dropped and no error is raised (no `503`).
  - Bulk input with a mix of permitted, denied, ungoverned and unknown ids: exactly the permitted, ungoverned and
    absent-from-delegate set is returned. The delegate is called **once**, and the gate once per governed reference.
  - Bulk input with N governed references sharing one policy uid: `StubPolicyDecisionPoint.requestCount() == 1`.
  - Id segment differing from the stored type: decided by the stored type.
  - Another thread: each method is entered while the request is set, and the returned mono is subscribed on another
    thread with no request (`subscribeOn(Schedulers.boundedElastic())`, and the delegate emitting from there too). The
    governed reference is still decided (gate called, denied one dropped).
- Wiring: extend `PolicyEnforcingEntityRepositoryContextTest`, or add a sibling context test. When the feature is
  enabled, `ReferenceReadRepository` resolves to the decorator, and its delegate is the `@StorageAdapter` bean. When
  disabled, no decorator bean exists.
- Acceptance: `mvn test -pl access-policy -am` and `mvn test -pl common,document-management,customer-bill-management,all-in-one -am`
  are green, `AbstractApiControllerTest`, the two controller tests, `GovernedEntityTypesGuardTest` and the
  `all-in-one` `GovernedEntityTypes` context test included. The existing synthetic-carrier tests (`PolicyCarriersTest`,
  `PolicyCarrierTest`, `PolicyResolverTest`, `PolicyEnforcingEntityRepositoryTest`, and
  `PolicyEnforcingEntityRepositoryContextTest` with its switched type) stay green, and so does `common`'s
  `CompositionEvictionHttpTest` (both rows) with the test-only guard replacement. The ArchUnit tests in `common` and
  `all-in-one` (`StorageBoundaryTest`, `ControllerStorageBoundaryTest`) and the `below-common` enforcer rule stay green.

### Step 4: `AccessPolicyReferenceValidationIT` and the port contract through the decorator
Write the ITs that prove the oracle is closed end to end on all storages. Model them on `AccessPolicyProductOfferingIT`
and `AccessPolicyCatalogAndCategoryIT`, which provide the fixtures, `AccessPolicyTestEnvironment`, the cache reset and
`TestEntityCleaner`.

- New `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyReferenceValidationIT.java`. Use
  `access-policy.enabled=true`. Create the entities with the infrastructure (unfiltered) port. Assert the following
  with parameterized tests where possible:
  1. **Existence probe.** A `POST /productOffering` whose `bundledProductOffering` names a hidden offering answers the
     same status (`400`), the same error code and the same message shape as one naming an unknown id. Compare the
     responses for equality apart from the id, so the body leaks nothing more. A permitted offering in the same slot
     validates (`201`).
  2. **Version pin.** A `productSpecification`/`category` ref pinned to the hidden target's **current** version, and
     one pinned to a wrong version, both fail exactly like the same pins to a nonexistent id: "do not exist", never
     "version mismatch" and never the current version in the message. The same pins to a permitted target behave as
     before: current resolves, wrong is a mismatch.
  3. **Ungoverned references** (for example `channel` or `place`, or any type without a carrier) validate unchanged.
  4. **Metric.** Read `tmforum.references` from the `MeterRegistry` before and after. A permitted reference counts
     `local/resolved`, and a hidden local reference counts `local/unresolved`, as a nonexistent one does. Ungoverned
     counts are unchanged. External references are covered by row 7.
  5. **PDP count.** One POST referencing several hidden or permitted entities that share a policy uid costs at most one
     PDP request per (policy, subject). Repeating the POST within `decision-ttl` costs zero. The fixture policy must
     be the UC-1 **subject-side** policy (no owner clause, no `odrl:target`). `DecisionKey` includes the resource for
     resource-constrained policies, so those cost one request per referenced entity. Say so in the test's comment, so
     the assertion is not reused with another fixture.
  6. **Owner exemption.** The owning party referencing its own hidden offering validates (see
     `AccessPolicyOwnerExemptionIT`).
  7. **External href.** With `references.external-hosts` set to a test host, a `bundledProductOffering` whose href is
     on that host and whose id is a hidden local offering gets the same answer as an unknown external id (`201`), and
     both count `external/skipped`. A permitted local offering under the same href still counts `external/resolved`.
  8. **PATCH.** Rows 1 and 2 again through `PATCH /productOffering/{id}` on an offering the caller may patch: adding a
     `bundledProductOffering` that names a hidden offering versus an unknown id, and a `productSpecification` ref
     pinned to a hidden target's current version versus the same pin to a nonexistent id. Assert the same `400` body
     apart from the id, nothing written, and `requestCount(ACCESS_POLICY_UID, IDENTITY) >= 1` on the hidden rows, so a
     silent pass-through (the request lost after the async `get`) cannot satisfy them. A permitted target in the same
     slot answers `200`. This row is the end-to-end proof of "The request on every check path" in Step 3, so it must run
     on `orion-ld` and on `-Dbroker=postgresql`, where R2DBC certainly drops the thread-local.
- Handlers that enter `create`/`patch` after an async step: new
  `document-management/src/test/java/.../AccessPolicyDocumentSpecificationIT.java` with `access-policy.enabled=true`
  (add the `access-policy` test-jar for `StubPolicyDecisionPoint`). Create the targets through the unfiltered port.
  Parameterize over `POST /documentSpecification` and `PATCH /documentSpecification/{id}` (with and without an
  attachment, so both `offloadAttachments` paths run):
  - An `entitySpecRelationship` naming a hidden `ServiceSpecification` (`@referredType` `ServiceSpecification`) versus
    an unknown id: the same `400` body apart from the id, nothing written, and
    `requestCount(ACCESS_POLICY_UID, IDENTITY) >= 1` on the hidden row, so a lost request cannot satisfy it. A
    permitted service specification in the same slot validates.
  - An `entitySpecRelationship` naming a stored `ProductSpecification` (no carrier in this module): `400`, the same
    body as an unknown id, and no PDP request. This pins down the fail-closed rule for a missing carrier.
  - Run it on `orion-ld` and with `-Dbroker=postgresql`. `ExtendedAppliedCustomerBillingRateApiController` is
    covered by its unit test only: its references carry no free type, and the IT would repeat the mechanism.
- Ordering and quote, which covers the AP-5 consequence. The AP-16 ITs **will** break and must be rewritten, in
  `product-ordering-management/.../AccessPolicyOrderingIT.java` and `quote/.../AccessPolicyQuoteIT.java` alike:
  - **The `verdicts()` matrix** (`decidesTheContractPolicyAgainstTheOrder` / `…AgainstTheQuote`). Today every row
    asserts `requestCount(ACCESS_POLICY_UID, IDENTITY) == 0` ("never evaluates catalog"); with the decorator every row
    evaluates catalog. New rows: `(true, false) -> 403`, `(true, true) -> 201`, `(false, false) -> 400` and
    `(false, true) -> 400` (the last one was `201`). Replace the invariant with "catalog is evaluated once per
    (policy, subject)": `requestCount(ACCESS_POLICY_UID, IDENTITY) == 1` on every row. The contract-only assertions
    (`contractRequest()`, its scope/action/resource, the `403` body through `assertDeniedWithoutWrite`) apply only to
    `catalogPermits = true` rows. On `catalogPermits = false` rows, assert `400`, the same body as for an unknown id,
    `requestCount(CONTRACT_POLICY_UID, IDENTITY) == 0` and nothing written.
  - **Tests that set only the contract rule** (`deniesAnOfferingOfANestedItem`, `deniesAnOfferingNamedInlineOnTheProduct`,
    `decidesOnlyTheOfferingsAPatchAdds`): the stub denies by default, so their offering is now hidden at `catalog` and
    they would answer `400`. Add `rule(ACCESS_POLICY_UID, true)` to their setup (or to `resetDecisions`, with the
    matrix overriding it), so they keep testing the contract check.
  - **PATCH rows in `patchVerdicts()`** (`decidesOnlyTheOfferingsAPatchAdds`). Add rows where the patch adds an
    offering hidden at `catalog`: `400`, the same body as a patch adding an unknown offering id, nothing written,
    `requestCount(ACCESS_POLICY_UID, IDENTITY) >= 1` and `requestCount(CONTRACT_POLICY_UID, IDENTITY) == 0`. The
    catalog count is what proves the request reached the decorator inside the patch lambda.
  - **`answersUnavailableWhenThePdpFails`**: `pdp().failWith(...)` fails every call, so the catalog decision fails first
    and, by the outage choice in Step 3, the order answers `400`, not `503`. Add a per-uid failure to
    `StubPolicyDecisionPoint` (`failWith(String policyUid, int status)`, next to `failWith(int)`), permit catalog and
    fail only `CONTRACT_POLICY_UID`, so the test still proves the contract check's `503`. Add one row where catalog
    fails: `400`, nothing written.
  - **External href.** One row with `references.external-hosts` configured: a hidden offering whose contract policy
    denies the caller, named under an external href, answers like an unknown external id (`201`), and the contract
    policy is not asked (`requestCount(CONTRACT_POLICY_UID, IDENTITY) == 0`). This proves the gated contract read.
    Name the test after what it pins down, the accepted contract bypass (e.g.
    `createsAnOrderForAHiddenOfferingUnderAnExternalHrefWithoutTheContractCheck`), and assert that the order is
    written, so a later change to this trade-off has to touch the test on purpose.
  - These modules have no view of their own. The `(true, true) -> 201` row and `requestCount(ACCESS_POLICY_UID) == 1`
    hold only because Step 2 put the views in `product-shared-models`, so they are the cross-module proof.
  - `rejectsAnUnknownOfferingBeforeThePdp` stays as is: an unknown id is never emitted by the delegate, so the PDP is
    still not asked.
  - Run each IT once before rewriting it, and list every failure in the PR, so no affected test is missed.
- Existing product-catalog access-policy ITs. Several of them build fixtures by POSTing an entity that references a
  policy-carrying specification, category or catalog, as a caller that policy does not admit. With the decorator, that
  reference is dropped, so the setup answers `400` (`AccessPolicyTestSupport.createOffering` throws "The offering must
  be created"). Known cases:
  - `AccessPolicyCompositionIT.restrictedSpecificationStaysResolvableToTheWalk`. The specification carries the owner
    policy, and the stub admits only `IDENTITY_B`. `createOffering(specificationId, …)` POSTs anonymously.
  - `AccessPolicyCompositionIT.chain(...)`. The product specification inherits the service specification's policy, and
    the anonymous POST is denied by default. This hits every test using `chain` without `defaultAnswer(true)`, e.g.
    `changedServicePolicyIsSeenWithoutWaitingForTheTtl` and `deletedServiceSpecificationLeavesNoLockout`.
  - `AccessPolicyCompositionIT.apiWriteOnAComposedSpecificationIsSeenWithoutWaitingForTheTtl` (DELETE row). The
    policy-carrying specification is created first and then referenced in an anonymous POST.
  - `AccessPolicyCatalogAndCategoryIT.categoryPolicyIsInherited` and `theOfferingsOwnPolicyIsDecidedNextToItsCategorys`.
    Offerings and sub-categories are POSTed as `TOKEN_A` under a policy-carrying category. Whether a row fails depends
    on which identities the stub permits.
  - `AccessPolicyCatalogIT`'s fixture graph (`createOffering`, `post(CATEGORY_PATH, …)` and the catalog POSTs
    referencing categories that a catalog policy already governs) and `createdCatalogPolicyAppliesOnTheNextRead`.
  - Fix for each one: create the fixture through the unfiltered `entityRepository`, as
    `AccessPolicyTestSupport.createSpecification` already does, or POST it as a caller the policy admits. Do **not** add
    stub permits or `defaultAnswer(true)` that change what the test asserts about the later read, and do not reset
    the PDP counters in a way that hides the creation's PDP calls from an assertion that counts them. Where a count
    assertion (`requestCount`) covers the setup, recheck it, because the creation now decides governed references.
  - Run **every** access-policy IT once with the decorator in place, before fixing anything, and list the failures in
    the PR. Today that is the 12 `AccessPolicy*IT` and `PolicyEnforcingEntityRepositoryContractIT` in
    `product-catalog`, plus `AccessPolicyOrderingIT` and `AccessPolicyQuoteIT`. `service-catalog` and `all-in-one` have
    none. Re-check that list when implementing, so a test added since is not missed.
- Port contract: add `product-catalog/src/test/.../storage/PolicyEnforcingReferenceReadRepositoryContractIT.java`,
  mirroring `PolicyEnforcingEntityRepositoryContractIT`. Outside a request the decorator is a pure pass-through, so
  running the contract there would only re-test the adapter. Run it **inside a request** instead:
  - Add `InRequestReferenceReadRepository` next to `InRequestEntityRepository`. It issues every port call inside a
    request carrying `SUBJECT`.
  - The IT's `repository()` wraps the injected `ReferenceReadRepository` in it, with a stub PDP that permits the
    subject. It asserts that the injected bean is the decorator and its delegate the `@StorageAdapter` bean.
  - `CatalogFixture` is governed but carries no policy, and `PolicyDecider` answers the default without a PDP call
    when nothing is resolved. Add `PolicyCarryingCatalogFixture` next to `PolicyCarryingOfferingReferenceFixture`. It
    wraps `CatalogFixture` (keeping `UpdateFixture` and `VersionFixture`, so the version cases still run) and puts the
    UC-1 access policy on each catalog as its top-level `accessPolicy` extension, which is what `CatalogPolicyCarrier`
    reads. The stub permits that uid for `SUBJECT`.
  - The bulk `findReferences` path then goes through a real permit decision for every stored reference (distinct
    ids, unknown ids skipped, type and version preserved), and that is what has to satisfy the contract.
  - Assert after the run that `requestCount(ACCESS_POLICY_UID, SUBJECT) >= 1`, so a regression to pass-through or to
    a policy-less fixture cannot pass the contract silently.
- Acceptance:
  - `mvn integration-test -pl product-catalog -Dit.test='AccessPolicyReferenceValidationIT,PolicyEnforcingReferenceReadRepositoryContractIT' -DskipTests`
    is green on `orion-ld`, and with `-Dbroker=postgresql`.
  - `mvn integration-test -pl document-management -Dit.test=AccessPolicyDocumentSpecificationIT -DskipTests` is green
    on `orion-ld`, and with `-Dbroker=postgresql`.
  - Every access-policy IT (product-catalog, ordering, quote, document-management) is green on `orion-ld` and with
    `-Dbroker=postgresql`, with the decorator in place. The PR lists the ones that failed before their fixtures were
    changed.
  - The existing reference-validation ITs (feature off) are untouched and green.

### Step 5: Record the decision and correct the design docs
Docs only. Update `doc/access-policies/`:

- `DECISIONS.md`: add **AP-9 — Hide references the subject may not read** after AP-8, in the existing
  Context/Decision/Consequences/Alternatives layout:
  - **Decision.** Option 1, the decorator of `ReferenceReadRepository`. It reuses the `get` gate, keys on the stored
    type, and passes through without a request.
  - **Consequences.**
    - The oracle and the version label are closed.
    - A pinned reference to a hidden target reads "does not exist".
    - The metric now counts a hidden reference as unresolved.
    - Cost: one port call plus, per governed reference, one entity read (and composition reads on a cache miss) and
      one cached decision. Validation is no longer a single query on PostgreSQL.
    - A PDP outage in `enforce` reads as a missing reference (`400`), like `get`'s `404`, and each governed reference
      costs its own failing PDP call. A `503` is not answered, because it would separate an existing governed id from
      an unknown one during the outage.
    - A PATCH that revalidates an order still naming an offering the patcher can no longer see now fails with `400`.
      This holds because `AbstractApiController.patch` runs its check under the request's `PropagatedContext`, and the
      handlers that enter `create`/`patch` after an async step wrap the call in `inRequestContext` with the context
      captured at handler entry. Without a request the decorator passes through, so a request-driven lookup that loses
      the context would reopen the oracle.
    - A module without a governed type's carrier cannot decide that type, so it drops such references under
      `enforce` (`400`, as for an unknown id), even permitted ones. Free-typed refs (`@referredType`) make this
      reachable, e.g. a `ProductSpecification` named from `document-management`. A module that needs those references
      gets a dependency on the carrier's shared-models module.
    - AP-16's "creating an order or quote never evaluates catalog" is superseded: catalog is evaluated once per
      (policy, subject) during reference validation, and a catalog-hidden offering under a local href answers `400`
      before the contract check.
    - External references. A hidden id under an external href is accepted and counted `external/skipped`, like an
      unknown external id, where it used to count `external/resolved` (or `unresolved` for a type or version
      smuggle). The contract check reads through the same gate and skips such an offering, so no `403` confirms it.
    - **Contract-policy bypass, accepted (decided by wistefan on PR #28).** A caller can create an order or quote
      for a catalog-hidden offering by naming it under an href on a `references.external-hosts` host. Its contract
      policy is not enforced, and the "no smuggling under another type or version, not even as external" guard does
      not apply to hidden ids. Hiding existence was chosen over enforcing the contract (`403`, which confirms the
      offering exists). It only affects deployments that configure external hosts. Say it in these words, not as
      "created as if the offering were external".
    - The policy resource views live in the shared-models modules, next to their carriers, so every module that
      validates a governed reference can render it. Their equivalence to the serving API's representation is tested.
  - **Alternatives.** Option 2, rejected and with the reason. For hidden offerings under an external href: enforcing
    the contract policy (`403`) was rejected because it confirms existence, and rejecting any governed-type reference
    under an external href whose id is stored locally was rejected because that answer differs from an unknown
    external id's and is itself an oracle.
- `DECISIONS.md` AP-3: correct "One seam covers everything … and reads from `ReferenceValidationService`". The entity
  seam covers `get`/`findEntities`/`findEntitiesPolymorphic`, and reference validation is a second port, covered by
  AP-9. The "controllers" alternative bullet may keep its wording.
- `DECISIONS.md` AP-5: replace "confirms that the offering exists, as reference validation's `400` already does.
  AP-17 is planned to close both." with the closed state. Reference validation runs first and hides the offering, so
  the `403` is only reachable for an offering the caller can see.
- `DECISIONS.md` and `ARCHITECTURE.md`, AP-16 passages: wherever they state that order or quote creation does not
  evaluate catalog, point to AP-9 instead.
- `ARCHITECTURE.md`:
  - Add `PolicyEnforcingReferenceReadRepository.java` to the component list in "Components".
  - Add a short paragraph near "`PolicyEnforcingEntityRepository`" or "Why at the storage port".
  - Wherever it says the views live in the serving module (product-catalog, service-catalog), say they live in the
    shared-models module next to the carrier.
  - Update the passages around lines 625, 656, 674–677 ("The existence oracle stays open") and 827, which say AP-17 is
    "planned".
- `TICKETS.md`: mark D2 resolved in the blocking-corrections table, pointing to AP-9. Update the AP-17 section with
  the chosen option, and line ~865 ("left to AP-17").
- `AGENTS.md`: in the `access-policy` entry, mention `PolicyEnforcingReferenceReadRepository` (decorates
  `ReferenceReadRepository`, the only consumer being `ReferenceValidationService`).
  - In the same entry, replace "views live in the module serving the type (product-catalog, service-catalog)" with
    "views live in the shared-models module next to the carrier".
  - In the same edit, fix the `ReferenceReadRepository` entry under "Important Files". Replace its last sentence
    ("Version pins exist only on `ProductSpecificationRef`, `CategoryRef`, `ProductOfferingPriceRef` and
    `ConstraintRef`.") with: "Pinnable refs override `ReferencedEntity.getReferenceVersion()` (among the governed
    types: `ProductSpecificationRef`, `CategoryRef`, `ServiceSpecificationRef`); `ProductOfferingRef` does not." Also
    drop "`PolicyEnforcingEntityRepository` does not see these reads." from that entry, which this ticket makes
    obsolete.
- Acceptance: every link resolves (anchors such as `#ap-9--...`), no remaining text claims the oracle is open or
  planned, and the wording matches the file's existing tone and density.
