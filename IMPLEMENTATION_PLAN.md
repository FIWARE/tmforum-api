# Implementation Plan: TMForum - Access Policies - 18 - Close the reference-port existence oracle

## Overview
This plan closes correction D2 with **option 1**. `ReferenceValidationService` reads through
`ReferenceReadRepository`, so `PolicyEnforcingEntityRepository` never sees those reads. We add
`PolicyEnforcingReferenceReadRepository`, a `@Primary` decorator of that port in `access-policy`. It drops every
reference the calling subject may not read, so a hidden entity resolves exactly like an unknown id: no existence
signal and no version label. The decision is the one `PolicyEnforcingEntityRepository.get` already makes, which means
the same cache, the same exemptions and the same observe mode. The outcome is recorded in `DECISIONS.md`.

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

### Step 2: `PolicyEnforcingReferenceReadRepository`, the decorator of the reference port
New file `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingReferenceReadRepository.java`.

- **Bean declaration.** `@Singleton @Primary @Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`.
  It implements `ReferenceReadRepository` and injects `@StorageAdapter ReferenceReadRepository delegate`. Following
  AP-02, it never names an adapter class.
  - It also injects `PolicyEnforcingEntityRepository` and `PolicyCarriers`.
  - Add `getDelegate()`, as on the entity decorator, so the wiring can be asserted.
- **Behaviour on each call.**
  - Read `ServerRequestContext.currentRequest()` on the calling thread at method entry.
  - If there is **no request** (migrator, outbox, notifications, startup), return the delegate's answer unchanged.
    Infrastructure callers read unfiltered.
  - Otherwise, for every `StoredReference` the delegate emits:
    - If `policyCarriers.governedTypeOf(ref.type())` is empty, pass the reference through. Ungoverned types are never
      decided, as in `get`.
    - If the type is governed, keep the reference only if
      `entityDecorator.gated(request, URI.create(ref.id()), carriedClass)` emits. Otherwise drop it, which reads as
      "does not exist", so no version label is observable.
    - If the id is not a valid URI, the reference is governed but cannot be decided. Drop it (fail closed), as `admit`
      does for an unusable id.
- **The three methods.**
  - `referenceExists` and `findReference`: delegate, then filter through the gate described above.
  - `findReferences`: make **one** `delegate.findReferences(ids)` call, then decide each emitted reference once. The
    delegate already returns each distinct id once. Run the per-reference gates with bounded concurrency through
    `PageRefill.admitted` if it fits, otherwise a named concurrency constant. Never fan out to `findReference`, which
    would turn the PostgreSQL adapter's single query into N queries.
- **PDP calls.** Do not add a cache of your own. Decisions go through `DecisionCache` inside `gated`, so references
  that share a policy cost one PDP call per (policy, subject), and repeated validation within `decision-ttl` costs
  none.
- **PDP outage.** The decorator behaves like `get`. A denial under `enforce` without `fail-open` drops the reference,
  so it is reported as missing (`400`). Record this explicitly in Step 4's decision.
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
  - Bulk input with a mix of permitted, denied, ungoverned and unknown ids: exactly the permitted, ungoverned and
    absent-from-delegate set is returned. The delegate is called **once**, and the gate once per governed reference.
  - Bulk input with N governed references sharing one policy uid: `StubPolicyDecisionPoint.requestCount() == 1`.
  - Id segment differing from the stored type: decided by the stored type.
- Wiring: extend `PolicyEnforcingEntityRepositoryContextTest`, or add a sibling context test. When the feature is
  enabled, `ReferenceReadRepository` resolves to the decorator, and its delegate is the `@StorageAdapter` bean. When
  disabled, no decorator bean exists.
- Acceptance: `mvn test -pl access-policy -am` and `mvn test -pl common` are green. The ArchUnit tests in `common` and
  `all-in-one` (`StorageBoundaryTest`, `ControllerStorageBoundaryTest`) stay green.

### Step 3: `AccessPolicyReferenceValidationIT` and the port contract through the decorator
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
     `local/resolved`, and a hidden reference counts `local/unresolved`, as a nonexistent one does. Ungoverned counts
     are unchanged.
  5. **PDP count.** One POST referencing several hidden or permitted entities that share a policy uid costs at most one
     PDP request per (policy, subject). Repeating the POST within `decision-ttl` costs zero.
  6. **Owner exemption.** The owning party referencing its own hidden offering validates (see
     `AccessPolicyOwnerExemptionIT`).
- Ordering, which covers the AP-5 consequence: in `product-ordering-management/.../AccessPolicyOrderingIT.java` (or a
  small sibling IT reusing its setup), add one test. A `POST /productOrder` naming an offering that is hidden at
  `catalog` now answers `400`, the same as an unknown id. The contract `403` (naming the offering and policy uid) is
  never reached. Existing AP-16 tests, where the offering is visible but its contract is denied, still answer `403`.
  - Check whether any existing ordering or quote IT creates an offering that is hidden at `catalog` and expects `403`.
    Such a test must now expect `400`, or have its access policy permit the subject. Make the same check in
    `quote/.../AccessPolicyQuoteIT.java`.
- Port contract: add `product-catalog/src/test/.../storage/PolicyEnforcingReferenceReadRepositoryContractIT.java`. It
  extends `AbstractReferenceReadRepositoryContractTest` against the injected `ReferenceReadRepository` with the feature
  enabled, and asserts that it is the decorator. Outside a request the decorator must satisfy the full contract.
  Mirror `PolicyEnforcingEntityRepositoryContractIT`.
- Acceptance:
  - `mvn integration-test -pl product-catalog -Dit.test='AccessPolicyReferenceValidationIT,PolicyEnforcingReferenceReadRepositoryContractIT' -DskipTests`
    is green on `orion-ld`, and with `-Dbroker=postgresql`.
  - The ordering and quote access-policy ITs are green.
  - The existing reference-validation ITs (feature off) are untouched and green.

### Step 4: Record the decision and correct the design docs
Docs only. Update `doc/access-policies/`:

- `DECISIONS.md`: add **AP-9 — Hide references the subject may not read** after AP-8, in the existing
  Context/Decision/Consequences/Alternatives layout:
  - **Decision.** Option 1, the decorator of `ReferenceReadRepository`. It reuses the `get` gate, keys on the stored
    type, and passes through without a request.
  - **Consequences.**
    - The oracle and the version label are closed.
    - A pinned reference to a hidden target reads "does not exist".
    - The metric now counts a hidden reference as unresolved.
    - Cost: one adapter read plus one cached decision per governed reference. Bulk validation keeps one port call.
    - A PDP outage in `enforce` reads as a missing reference (`400`), like `get`'s `404`.
    - A PATCH that revalidates an order still naming an offering the patcher can no longer see now fails with `400`.
  - **Alternatives.** Option 2, rejected and with the reason.
- `DECISIONS.md` AP-3: correct "One seam covers everything … and reads from `ReferenceValidationService`". The entity
  seam covers `get`/`findEntities`/`findEntitiesPolymorphic`, and reference validation is a second port, covered by
  AP-9. The "controllers" alternative bullet may keep its wording.
- `DECISIONS.md` AP-5: replace "confirms that the offering exists, as reference validation's `400` already does.
  AP-17 is planned to close both." with the closed state. Reference validation runs first and hides the offering, so
  the `403` is only reachable for an offering the caller can see.
- `ARCHITECTURE.md`:
  - Add `PolicyEnforcingReferenceReadRepository.java` to the component list in "Components".
  - Add a short paragraph near "`PolicyEnforcingEntityRepository`" or "Why at the storage port".
  - Update the passages around lines 625, 656, 674–677 ("The existence oracle stays open") and 827, which say AP-17 is
    "planned".
- `TICKETS.md`: mark D2 resolved in the blocking-corrections table, pointing to AP-9. Update the AP-17 section with
  the chosen option, and line ~865 ("left to AP-17").
- `AGENTS.md`: in the `access-policy` entry, mention `PolicyEnforcingReferenceReadRepository` (decorates
  `ReferenceReadRepository`, the only consumer being `ReferenceValidationService`).
- Acceptance: every link resolves (anchors such as `#ap-9--...`), no remaining text claims the oracle is open or
  planned, and the wording matches the file's existing tone and density.
