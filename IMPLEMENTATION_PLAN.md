# Implementation Plan: TMForum - Access Policies - 17 - Contract-policy check on order and quote

## Overview
With `access-policy.enabled=true`, `POST /productOrder` and `POST /quote` must check the contract policy of every
referenced `ProductOffering`. The check runs at scope `contract.negotiation`, action `use`. The offering is loaded
through the `@StorageAdapter` delegate, so an offering hidden at `catalog` still resolves. A denial answers
`403 FORBIDDEN` naming the offering and the policy uid, and nothing is written. When the feature is off, no bean exists
and the endpoints behave exactly as today (AP-16 in `doc/access-policies/TICKETS.md`, UC-2,
ARCHITECTURE.md "Writes: ordering and quoting").

## Scope decisions (reviewer: please confirm)

1. **"Only two modules change" means only two API modules change.** Production code changes in
   `product-ordering-management` and `quote`. Two other modules get smaller changes:
   * the shared `access-policy` library gets a small public API, scoped by scope and action, that reuses the
     decorator's decision loop instead of copying it;
   * `product-catalog` gets test changes only.

   `common`, the shared-models modules and every other API module stay untouched.
2. **Design gap: neither target module can render a `ProductOffering` for the PDP.** The PDP contract forwards
   `resource.entity` as the TMF body `GET /productOffering/{id}` returns. `PolicyResourceRenderer` builds it from a
   `PolicyResourceView`. The only `ProductOffering` view is `product-catalog/.../accesspolicy/ProductOfferingResourceView`,
   which uses product-catalog's `TMForumMapper`.

   The ordering and quote specs have no `ProductOffering` schema, only `ProductOfferingRef`. As it stands, every
   offering that carries a policy would come back `ENTITY_UNRENDERABLE`, so every order would be denied.

   The gap is closed inside the two modules (Step 3):
   * each module generates the product-catalog models only, into the same package all-in-one already uses
     (`org.fiware.productcatalog.model`), so all-in-one still compiles;
   * each module maps `ProductOffering` to `ProductOfferingVO` with its own MapStruct mapper;
   * each module registers a `ProductOfferingResourceView` gated with
     `@Requires(missingClasses = "org.fiware.tmforum.productcatalog.accesspolicy.ProductOfferingResourceView")`.
     all-in-one compiles every module's `src/main/java`, so this gate is what stops `PolicyResourceViews` from
     failing the boot on three related views.

   A third API module is not touched.
3. **PATCH is out of scope.** PATCH also runs `getCheckingMono`, so a PATCH that adds an order or quote item still
   bypasses the check. This should become a follow-up ticket.
4. **The existence oracle stays open.** The `403` names the offering even when the offering is invisible at
   `catalog`. Reference validation (`400` vs. success) already exposes that oracle, and AP-17 closes it. This ticket
   adds no new leak class.
5. **Status mapping for the contract check:**

   | Outcome | Response |
   |---|---|
   | policy denial | `403` |
   | unreadable policy (fail-closed) | `403` naming that uid |
   | default-deny on an offering without policies | `403`, no uid |
   | entity unrenderable | `403`, no uid; the renderer logs a WARN |
   | PDP failure without verdict, `enforce`, no `fail-open` | `PolicyDecisionPointUnavailableException`, so `503` through the existing handler in `common` |
   | `mode: observe` | logs the would-be denial with the decorator's `OBSERVED_DENIAL` fields and permits |

   The 403 message carries the offering id and the policy uid. It never carries claims, the token, the PDP reason or
   the entity body.

## Steps

### Step 1: Public contract-policy check in `access-policy`, sharing the decorator's decision loop
Files: `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/`.

* Extract the private decision loop of `PolicyEnforcingEntityRepository` into a package-private `@Singleton`,
  `@Requires(ENABLED_PROPERTY)` component, for example `PolicyDecider`. The loop is `decideOn(...)` plus
  `decide(ResolvedPolicies, entity, type, id, subject)`: default/containerHeldOnly, render once, unreadable first,
  `concatMap` through `DecisionCache.decide`, stop at the first denial.
  * The new component takes `PolicyScope scope` and `String action` as parameters instead of hardcoding
    `PolicyScope.CATALOG` and `ACTION_READ`.
  * The decorator calls it with `(CATALOG, "read")` and its behaviour does not change. Keep `decide(entity, type,
    id, subject)` package-visible, because the existing tests use it.
  * Move `ACTION_READ` there, or keep it, and add `ACTION_USE = "use"` (the ODRL action of a `contract.negotiation`
    rule, see `POLICY_EXAMPLES.md`).
* Add the public bean `ContractPolicyCheck` (`@Singleton`, `@Requires(property = ENABLED_PROPERTY, value = "true")`).
  * Inject `@StorageAdapter EntityRepository`, `PolicyCarriers`, `PolicyResolver`, the decider and
    `AccessPolicyProperties`.
  * Add the method `Mono<Void> requireContractable(Collection<URI> ids, Class<T> entityClass)`.
    * Read the `Subject` **when the method is called**:
      `ServerRequestContext.currentRequest()` → `SubjectResolutionFilter.subjectOf` → `Subject.ANONYMOUS`. The request
      context does not propagate into the adapter's pipeline, as the comment in the decorator's `get` says.
    * With no current request, or when `entityClass` is not governed, return `Mono.empty()`.
    * Everything else is lazy (`Mono.defer`).
    * Deduplicate `ids` and check them sequentially (`concatMap`), stopping at the first denial.
    * Load each offering via `delegate.get`. If it is missing, skip it: referential integrity has already answered
      `400` for unknown ids.
    * Resolve with `policyResolver.resolve(entity, id, PolicyScope.CONTRACT_NEGOTIATION)` and decide with action
      `use`.
  * Outcomes follow the table in Scope decision 5:
    * `PDP_FAILURE`, not permitted, in `enforce` → `PolicyDecisionPointUnavailableException`.
    * In `observe` → log at INFO and permit.
    * Any other denial → a new `ContractPolicyDeniedException` (access-policy, `RuntimeException`, getters
      `entityId()`, `policyUid()` (nullable), `source()`). `access-policy` may not depend on `common`, so mapping it to
      `TmForumException` is the controllers' job.
* Unit tests in `access-policy/src/test/...`, with Mockito and parameterized where possible:
  * `ContractPolicyCheckTest`, parameterized over `AccessDecision.Source` × mode × fail-open → expected outcome. Also:
    * an offering hidden at `catalog` is still decided at `contract.negotiation`;
    * the PDP gets scope `contract.negotiation` and action `use`;
    * the first denial stops further PDP calls;
    * no request means pass-through;
    * an ungoverned class means pass-through;
    * a missing entity is skipped.
  * The existing `PolicyEnforcingEntityRepositoryTest`, `PolicyEnforcingEntityRepositoryContextTest` and
    `ContainerQueryCountTest` stay green unchanged. That shows the extraction is behaviour-neutral.
* `StubPolicyDecisionPoint` needs no scope dimension: the access policy and the contract policy carry different uids,
  so per-uid rules already decide them independently. Tests assert scope and action through `requests()`.
* Acceptance: `mvn test -pl access-policy` is green; `mvn -pl common -am install -DskipTests -DskipITs` builds.

### Step 2: Shared access-policy IT environment in the `access-policy` test-jar
The ordering and quote ITs need the JWKS server, token minting and the stub PDP that today sit package-private in
`product-catalog/src/test/.../AccessPolicyTestSupport.java`.

* Move the generic part into a public class in the `access-policy` test-jar, for example
  `org.fiware.tmforum.accesspolicy.AccessPolicyTestEnvironment`. The generic part is:
  * `start()` and `close()`;
  * `properties()`: jwks-uri, issuer, audience, pdp url;
  * `pdp()`;
  * `token(identity[, expiresIn])` and `foreignToken`;
  * `jwksFetches()`.
* `product-catalog`'s `AccessPolicyTestSupport` delegates to it and keeps its catalog-specific helpers (`uc1Term`,
  `createOffering`, `createSpecification`, ...). No IT changes its assertions.
* Make the UC-1 term fixture reachable from the ordering and quote tests without a copy. It lives in
  `product-shared-models/src/test/resources/access-policy/uc1-product-offering-term.json`. Either move it into the
  `access-policy` test-jar's resources, or depend on a `product-shared-models` test-jar if one exists. Pick whichever
  touches fewer poms.
* Add the `access-policy` test-jar (test scope) to `product-ordering-management/pom.xml` and `quote/pom.xml`, as
  `product-catalog/pom.xml` does.
* Acceptance: `mvn test -pl access-policy` is green, and
  `mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT' -DskipTests` is green unchanged.

### Step 3: Render a `ProductOffering` for the PDP in `product-ordering-management` and `quote`
Closes the gap from Scope decision 2. The same change goes into both modules.

* In `pom.xml`, add a second `openapi-generator-maven-plugin` execution with these settings:
  * input `${project.parent.basedir}/api/tm-forum/product-catalog/api.json`;
  * models only: `generateApis=false`, `generateSupportingFiles=false`, no api/model tests or docs;
  * `modelPackage=org.fiware.productcatalog.model`, the same package as product-catalog and all-in-one;
  * the shared `configOptions` from the root `pluginManagement`.

  Generating everything means `ProductOfferingVO` and all the types it references are present.
* Add a MapStruct mapper `<module>/.../accesspolicy/ProductOfferingViewMapper`:
  * `@Mapper(componentModel = "jsr330", uses = {IdHelper.class, MappingHelper.class})`, extending `BaseMapper` like
    product-catalog's `TMForumMapper`;
  * a single method `ProductOfferingVO map(ProductOffering)`;
  * keep the existing module `TMForumMapper` free of catalog VOs, so overloads cannot become ambiguous.
* Add `<module>/.../accesspolicy/ProductOfferingResourceView implements PolicyResourceView<ProductOffering>` with
  `@Requires(property = ENABLED_PROPERTY, value = "true")` and
  `@Requires(missingClasses = "org.fiware.tmforum.productcatalog.accesspolicy.ProductOfferingResourceView")`.
  * Use a unique simple class name, or a different package per module. In all-in-one they compile together, so the
    gate must disable both of them there.
  * Javadoc: one line, as on product-catalog's view.
* Unit test per module: render the UC-1 offering through the view and the `JsonMapper`, and assert
  `productOfferingTerm[].accessPolicy` and `.contractPolicy` come out unchanged. Parameterize over the two policy
  keys.
* Acceptance:
  * `mvn -pl product-ordering-management,quote -am install -DskipITs` is green;
  * `mvn -pl all-in-one -am install -DskipTests -DskipITs` compiles;
  * the PR states how the all-in-one gate was verified. Preferably add a context test in all-in-one if it has a test
    source tree. Otherwise run all-in-one once with `access-policy.enabled=true` and show that the boot is clean, with
    no `RELATED_VIEWS` `ConfigurationException`.

### Step 4: Contract check on `POST /productOrder`
File: `product-ordering-management/.../rest/ProductOrderingApiController.java`.

* Inject `Optional<ContractPolicyCheck>` (or `@Nullable`). The bean exists only when the feature is on.
* In `createProductOrder`:
  * Collect the offering ids of every `ProductOrderItem.productOffering`, recursing into nested `productOrderItem`,
    in a private helper.
  * Call `requireContractable(ids, ProductOffering.class)` **in the controller method**, on the request thread.
  * Chain it **after** `getCheckingMono(productOrder)` and **outside** its `onErrorMap`, which turns every error into
    `400 INVALID_RELATIONSHIP`. For example:
    `create(getCheckingMono(po).flatMap(checked -> contractCheck.thenReturn(checked)), ProductOrder.class)`.
    Referential integrity therefore still answers first, and nothing is written on denial.
  * Map `ContractPolicyDeniedException` to `TmForumException(FORBIDDEN)`, with a named message constant such as
    `"Product offering %s may not be ordered: contract policy %s denies it."` (uid `none` when absent).
* Leave `patchProductOrder` unchanged (Scope decision 3).
* `AccessPolicyOrderingIT` in `product-ordering-management/src/test/java/org/fiware/tmforum/productordering/`:
  * Setup: same as `AccessPolicyProductOfferingIT`, i.e. `@MicronautTest(packages = "org.fiware.tmforum.productordering",
    contextBuilder = FirstMatchConfigContextBuilder.class)`, the `ENABLED_PROPERTY` set to true, `TestPropertyProvider`
    with `AccessPolicyTestEnvironment`, and the `DecisionCache` invalidated plus `pdp().reset()` per test.
  * Fixture: create the UC-1 offering through the injected `EntityRepository`; writes pass through the decorator. The
    test clean-up also deletes the `ProductOffering`.
  * Parameterized cases (catalog verdict × contract verdict → order status):
    * permit × deny → `403`; the body names the offering id and the contract uid; the `GET /productOrder` collection
      is unchanged;
    * deny × permit → `201`, which shows the offering hidden at `catalog` still resolves through the delegate;
    * permit × permit → `201`.
  * The stub's `requests()` shows scope `contract.negotiation` and action `use` for the contract uid.
  * A nested order item that references the denied offering also answers `403`.
  * An unknown offering id still answers `400` and the PDP is not asked.
  * A PDP outage (`failWith(500)`) answers `503` and writes nothing.
  * With the feature off, the existing `ProductOrderingApiIT` stays green unchanged.
* Acceptance: `mvn integration-test -pl product-ordering-management -Dit.test=AccessPolicyOrderingIT -DskipTests`
  passes on `orion-ld`, and `ProductOrderingApiIT` stays green.

### Step 5: Contract check on `POST /quote`
File: `quote/.../rest/QuoteApiController.java`. Same pattern as Step 4.

* Collect the ids of `QuoteItem.productOffering`, recursing into nested `quoteItem`.
* Chain the check after `getCheckingMono(quote)` and outside its `onErrorMap`.
* Map the denial to `403 FORBIDDEN` with a quote-worded message constant.
* Leave `patchQuote` unchanged.
* Add `AccessPolicyQuoteIT` in `quote/src/test/java/org/fiware/tmforum/quote/`, with the same parameterized matrix as
  Step 4 against `/quote`, including a nested `quoteItem`. Assert the quote collection is unchanged after a `403`.
* Acceptance: `mvn integration-test -pl quote -Dit.test=AccessPolicyQuoteIT -DskipTests` passes, and `QuoteApiIT`
  stays green.

### Step 6: The ordering half of `AccessPolicyProductOfferingIT`, and docs
* In `product-catalog/src/test/.../AccessPolicyProductOfferingIT.java`, add the read side of UC-2. The offering's
  contract policy is denied to the caller and its access policy is permitted. Then:
  * `GET /productOffering/{id}` answers `200`;
  * the list contains the offering;
  * the stub recorded **no** request for the contract uid, so a read never evaluates `contract.negotiation`.

  Also add the reverse case: a `404` body for a denied read is still identical to a miss (the existing assertion
  stays).
* In `doc/access-policies/ARCHITECTURE.md` ("Writes: ordering and quoting") and the AP-16 entry of `TICKETS.md`, add
  short notes on:
  * the per-module `ProductOfferingResourceView` and its all-in-one gate;
  * the status mapping (`403`, `503`, observe);
  * PATCH being out of scope;
  * the oracle being deferred to AP-17.
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyProductOfferingIT -DskipTests` is green.
