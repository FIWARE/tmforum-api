# Implementation Plan: TMForum - Access Policies - 17 - Contract-policy check on order and quote

## Overview
With `access-policy.enabled=true`, `POST /productOrder` and `POST /quote` must check the contract policy of every
referenced `ProductOffering`. The check runs at scope `contract.negotiation`, action `use`. The offering is loaded
through the `@StorageAdapter` delegate, so an offering hidden at `catalog` still resolves. A denial answers
`403 FORBIDDEN` naming the offering and the policy uid, and nothing is written. The PDP gets the offering's contract
policy together with the order or quote being created, serialized in its TMF format (Scope decision 2). When the
feature is off, no bean exists and the endpoints behave exactly as today (AP-16 in `doc/access-policies/TICKETS.md`, UC-2,
ARCHITECTURE.md "Writes: ordering and quoting").

## Scope decisions (reviewer: please confirm)

1. **"Only two modules change" means only two API modules change.** Production code changes in
   `product-ordering-management` and `quote`. Two other modules get smaller changes:
   * the shared `access-policy` library gets a small public API, scoped by scope and action, that reuses the
     decorator's decision loop instead of copying it;
   * `product-catalog` gets test changes only.

   `common`, the shared-models modules and every other API module stay untouched.
2. **At `contract.negotiation` the PDP's resource is the order or quote, not the offering.** The offering only
   supplies the policy, its `contract.negotiation` policies resolved through `PolicyResolver`. The `resource` of the
   validate request is the entity the caller is trying to create:
   * `resource.type` is `ProductOrder` or `Quote`;
   * `resource.id` is the id the create assigns before `getCheckingMono`;
   * `resource.entity` is that order or quote in its TMF format, i.e. the VO the module's own `TMForumMapper` maps
     the domain object to, as `POST` answers and `GET` later returns it. The order items carry the offering ids
     (`productOrderItem[].productOffering.id`, `quoteItem[].productOffering.id`), so the PAP can see which offering
     each item is about.

   The entity is rendered through the same codec `JsonMapper` and outside the request context, as the read path
   does. Neither module therefore needs a product-catalog schema, a `ProductOfferingVO`, a mapper or a
   `PolicyResourceView`, and all-in-one needs no gate. The read path is unchanged: at `catalog` the resource is still
   the offering, rendered by product-catalog's view. Step 5 adds this distinction to the PDP contract in
   `ARCHITECTURE.md`.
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
   | order/quote unrenderable (codec failure, a code defect) | `403`, no uid; logged at WARN |
   | PDP failure without verdict, `enforce`, no `fail-open` | `PolicyDecisionPointUnavailableException`, so `503` through the existing handler in `common` |
   | `mode: observe` | logs the would-be denial with the decorator's `OBSERVED_DENIAL` fields and permits |

   The 403 message carries the offering id and the policy uid. It never carries claims, the token, the PDP reason or
   the rendered order or quote.

## Steps

### Step 1: Public contract-policy check in `access-policy`, sharing the decorator's decision loop
Files: `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/`.

* Extract the private decision loop of `PolicyEnforcingEntityRepository` into a package-private `@Singleton`,
  `@Requires(ENABLED_PROPERTY)` component, for example `PolicyDecider`. The loop is `decideOn(...)` plus
  `decide(ResolvedPolicies, entity, type, id, subject)`: default/containerHeldOnly, render once, unreadable first,
  `concatMap` through `DecisionCache.decide`, stop at the first denial.
  * The decider takes the `ValidationRequest.Resource` as a lazy supplier instead of rendering the entity itself, so
    the render still happens only when a policy is carried. The decorator supplies `type`, `id` and
    `renderer.render(entity)`, exactly as today.
  * The new component takes `PolicyScope scope` and `String action` as parameters instead of hardcoding
    `PolicyScope.CATALOG` and `ACTION_READ`.
  * The decorator calls it with `(CATALOG, "read")` and its behaviour does not change. Keep `decide(entity, type,
    id, subject)` package-visible, because the existing tests use it.
  * Move `ACTION_READ` there, or keep it, and add `ACTION_USE = "use"` (the ODRL action of a `contract.negotiation`
    rule, see `POLICY_EXAMPLES.md`).
* Add `PolicyResourceRenderer.renderTmf(Object tmfObject)`: the codec serialization `render` already does after the
  view lookup (outside the request context, `EntityUnrenderableException` on failure), split out so a caller can
  pass a VO it already holds. `render(entity)` calls it, and its behaviour does not change.
* Add the public bean `ContractPolicyCheck` (`@Singleton`, `@Requires(property = ENABLED_PROPERTY, value = "true")`).
  * Inject `@StorageAdapter EntityRepository`, `PolicyCarriers`, `PolicyResolver`, the decider and
    `AccessPolicyProperties`.
  * Add the method `Mono<Void> requireContractable(Collection<URI> ids, Class<T> entityClass, String resourceType,
    URI resourceId, Object tmfResource)`. `tmfResource` is the VO of the order or quote being created.
    * Read the `Subject` **when the method is called**:
      `ServerRequestContext.currentRequest()` → `SubjectResolutionFilter.subjectOf` → `Subject.ANONYMOUS`. The request
      context does not propagate into the adapter's pipeline, as the comment in the decorator's `get` says.
    * With no current request, or when `entityClass` is not governed, return `Mono.empty()`.
    * Everything else is lazy (`Mono.defer`).
    * Deduplicate `ids` and check them sequentially (`concatMap`), stopping at the first denial.
    * Load each offering via `delegate.get`. If it is missing, skip it: referential integrity has already answered
      `400` for unknown ids.
    * Resolve with `policyResolver.resolve(entity, id, PolicyScope.CONTRACT_NEGOTIATION)` and decide with action
      `use`, against the resource `(resourceType, resourceId, renderTmf(tmfResource))`.
    * Render that resource at most once per call, and only when some offering carries a contract policy
      (`Mono.fromCallable(...).cache()` or an equivalent memo). Every offering's decision shares it, and its
      `DecisionCache` key therefore differs per order, which is correct: the order is part of what is decided.
  * Outcomes follow the table in Scope decision 5:
    * `PDP_FAILURE`, not permitted, in `enforce` → `PolicyDecisionPointUnavailableException`.
    * In `observe` → log at INFO and permit.
    * Any other denial → a new `ContractPolicyDeniedException` (access-policy, `RuntimeException`, getters
      `entityId()`, `policyUid()` (nullable), `source()`). `access-policy` may not depend on `common`, so mapping it to
      `TmForumException` is the controllers' job.
* Unit tests in `access-policy/src/test/...`, with Mockito and parameterized where possible:
  * `ContractPolicyCheckTest`, parameterized over `AccessDecision.Source` × mode × fail-open → expected outcome. Also:
    * an offering hidden at `catalog` is still decided at `contract.negotiation`;
    * the PDP gets scope `contract.negotiation`, action `use`, and the passed order as `resource` (type, id, entity),
      never the offering's body;
    * the order is rendered once for several offerings, and not at all when none carries a contract policy;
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

### Step 3: Contract check on `POST /productOrder`
File: `product-ordering-management/.../rest/ProductOrderingApiController.java`.

* Inject `Optional<ContractPolicyCheck>` (or `@Nullable`). The bean exists only when the feature is on.
* In `createProductOrder`:
  * Collect the offering ids of every `ProductOrderItem.productOffering`, recursing into nested `productOrderItem`,
    in a private helper.
  * Call `requireContractable(ids, ProductOffering.class, ProductOrder.TYPE_PRODUCT_ORDER, productOrder.getId(),
    tmForumMapper.map(productOrder))` **in the controller method**, on the request thread. The VO is the order as
    the create answers it; no new mapper or model is needed.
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
  * The stub's `requests()` shows scope `contract.negotiation` and action `use` for the contract uid, with
    `resource.type` `ProductOrder` and a `resource.entity` whose `productOrderItem[].productOffering.id` is the
    offering.
  * A nested order item that references the denied offering also answers `403`.
  * An unknown offering id still answers `400` and the PDP is not asked.
  * A PDP outage (`failWith(500)`) answers `503` and writes nothing.
  * With the feature off, the existing `ProductOrderingApiIT` stays green unchanged.
* Acceptance: `mvn integration-test -pl product-ordering-management -Dit.test=AccessPolicyOrderingIT -DskipTests`
  passes on `orion-ld`, and `ProductOrderingApiIT` stays green.

### Step 4: Contract check on `POST /quote`
File: `quote/.../rest/QuoteApiController.java`. Same pattern as Step 3.

* Collect the ids of `QuoteItem.productOffering`, recursing into nested `quoteItem`.
* Chain the check after `getCheckingMono(quote)` and outside its `onErrorMap`.
* Map the denial to `403 FORBIDDEN` with a quote-worded message constant.
* Leave `patchQuote` unchanged.
* Pass `(Quote.TYPE_QUOTE, quote.getId(), tmForumMapper.map(quote))` as the resource.
* Add `AccessPolicyQuoteIT` in `quote/src/test/java/org/fiware/tmforum/quote/`, with the same parameterized matrix as
  Step 3 against `/quote`, including a nested `quoteItem`. Assert the quote collection is unchanged after a `403`.
* Acceptance: `mvn integration-test -pl quote -Dit.test=AccessPolicyQuoteIT -DskipTests` passes, and `QuoteApiIT`
  stays green.

### Step 5: The ordering half of `AccessPolicyProductOfferingIT`, and docs
* In `product-catalog/src/test/.../AccessPolicyProductOfferingIT.java`, add the read side of UC-2. The offering's
  contract policy is denied to the caller and its access policy is permitted. Then:
  * `GET /productOffering/{id}` answers `200`;
  * the list contains the offering;
  * the stub recorded **no** request for the contract uid, so a read never evaluates `contract.negotiation`.

  Also add the reverse case: a `404` body for a denied read is still identical to a miss (the existing assertion
  stays).
* In `doc/access-policies/ARCHITECTURE.md` ("Writes: ordering and quoting") and the AP-16 entry of `TICKETS.md`, add
  short notes on:
  * the PDP contract (`resource.entity`): at `catalog` it is the governed entity, at `contract.negotiation` it is
    the order or quote being created, while the policy comes from the offering;
  * the status mapping (`403`, `503`, observe);
  * PATCH being out of scope;
  * the oracle being deferred to AP-17.
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyProductOfferingIT -DskipTests` is green.
