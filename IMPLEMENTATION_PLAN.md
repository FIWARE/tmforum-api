# Implementation Plan: TMForum - Access Policies - 11 - Deny writes to unreadable entities

## Overview
Close correction D6 (`doc/access-policies/TICKETS.md` §AP-23). Every `DELETE` and `PATCH` first reads the entity through
the injected, policy-decorated `EntityRepository`, and an empty read answers `404` before anything is written. That
read is the same scope-`catalog`, action-`read` decision the `GET` path makes, so "cannot read ⇒ cannot write" holds
by construction. Ownership is handled by policy (UC-7), and `observe` mode lets the write through and logs it.

## Decisions (recorded in Step 5)
- **Where the gate goes: the controller, not the decorator.** The decorator's `deleteDomainEntity`/`updateDomainEntity`
  is never reached by an API write. `DirectEntityEventPublisher` writes through `@StorageAdapter EntityRepository`, and
  `OutboxEntityEventPublisher` writes through `PostgresEntityRepository.deleteWithEvent`/`updateWithEvent`. A
  decorator gate would therefore protect neither backend. `AbstractApiController#patch` already reads first (`404` on
  empty), so `delete` gets the same pre-read. The decorator's write methods stay pass-through, and its ArchUnit
  exemption in `all-in-one/.../ControllerStorageBoundaryTest` stays as it is.
- **The class for the pre-read.** `delete(String id)` cannot read, because it has no entity class. It is replaced by
  `delete(String id, Class<?> entityClass)`. Each controller passes the class its own `retrieve`/`patch` uses. The
  one-argument form is removed (Step 3), so the compiler finds every caller.
- **PDP action: reuse `read`.** The gate *is* the gated read. It sends no new request shape to the PDP, and an owner
  policy written for reads (UC-7) also covers the owner's writes. Sending `update`/`delete` (ARCHITECTURE.md
  "Actions") is left as a later refinement: it would need a write-aware decorator API, and policies would need write
  rules authored for them.
- **The cost when the feature is off.** Every `DELETE` now makes one extra `get` (cacheable on NGSI-LD), the same as
  `patch`. A `DELETE` of a missing id answers `404` with the standard not-found body. An entity whose read fails to
  map can no longer be deleted through the API, as it already cannot be patched; AP-8 records this.

## Steps

### Step 1: Refuse an update with an empty old state
`DirectEntityEventPublisher.updateWithEvent` (`common/.../notification/DirectEntityEventPublisher.java`) currently
calls `updateDomainEntity` even when the old-state read comes back empty, and then fires no event. Make it mirror
`PostgresEntityRepository.updateWithEvent`: when the old state is empty, fail with the same not-found
`StorageException` (operation `UPDATE`, reason `NOT_FOUND`; reuse an existing factory/helper if `storage-api` has one,
otherwise construct it the same way Postgres does) and do not call `updateDomainEntity`. The `Optional` plumbing goes
away.

That error must reach the client as `404`, not `500`. `AbstractApiController#patch` passes it through
`isRejectedWrite`, which accepts `NOT_FOUND`, but `rejectedWrite` sends `NOT_FOUND` to its `default` branch ("Unspecified
downstream error", `500`). This already happens on PostgreSQL when the entity is deleted between the gated read and the
update (the publisher's old-state read is unfiltered, so only that race reaches it). Add a `NOT_FOUND` case to
`rejectedWrite` that answers `TmForumException(NO_SUCH_ENTITY, NOT_FOUND)`. Extract the `"No such entity exists."`
message of `patch` into the constant `NO_SUCH_ENTITY` here (Step 2 reuses it). The case also covers `create`, which is
correct: no backend raises `NOT_FOUND` for a create today, and if one did, `404` is no worse than `500`.

Tests:
- `common/src/test/.../notification/DirectEntityEventPublisherTest`: an empty old state fails with that error.
  `updateDomainEntity` is never called and no update event is fired.
- `common/src/test/.../rest/AbstractApiControllerTest`: `patch` with a repository whose `get` is empty (what the
  decorator returns on a denial) answers `TmForumException` `NOT_FOUND`. `eventPublisher.updateWithEvent` is never
  called and the checking mono is never subscribed. This is the ticket's "`updateWithEvent` cannot write with an empty
  old state for a denied entity", covered at both layers.
- `AbstractApiControllerTest`: `patch` whose `eventPublisher.updateWithEvent` fails with `StorageException(UPDATE,
  NOT_FOUND)` (the race) answers `TmForumException` `NOT_FOUND`. Add it as a case to the existing rejected-write test if
  that one is parameterized over reasons, otherwise as its own test.

Acceptance: `mvn test -pl common -am` is green, and the existing `updateReadsOldStateWritesRereadsAndFiresTheUpdateEvent`
still passes.

### Step 2: Gate `delete` with a read in `AbstractApiController`
- `common/.../rest/AbstractApiController.java`:
  - add `protected <E> Mono<E> readForWrite(String id, Class<E> entityClass)`. It keeps the non-NGSI-LD-id `404`
    (as a `Mono.error`, not a `throw`), then runs `repository.get(URI.create(id), entityClass)`, and on empty fails
    with `TmForumException(NO_SUCH_ENTITY, NOT_FOUND)`, the constant Step 1 extracted from `patch`. One-line Javadoc
    saying why it exists (D6: a subject that cannot read an entity cannot write it). `patch` keeps its own read: it
    has no id check today, and adding one is out of scope.
  - add `protected Mono<HttpResponse<Object>> delete(String id, Class<?> entityClass)`:
    `readForWrite(id, entityClass).flatMap(entity -> eventPublisher.deleteWithEvent(URI.create(id)))`, then `204`.
    The write must sit inside the `flatMap` lambda (or a `Mono.defer`), never in `.then(eventPublisher.deleteWithEvent(...))`:
    `.then(...)` evaluates its argument while the pipeline is assembled, so `deleteWithEvent` would be *called* before
    the read emits, and only a fully lazy publisher would keep that from writing. The one-argument `delete(String id)`
    stays unchanged until Step 3 removes it.
- `common/.../rest/AbstractSubscriptionApiController.java`: its `delete(String id)` override reads first and then
  deletes both. Without broker notifications it is `super.delete(id, TMForumSubscription.class)`. With them it is
  `readForWrite(id, TMForumSubscription.class).flatMap(s -> subscriptionRepository.deleteDomainSubscriptionByTmForumSubscription(uri).then(Mono.defer(() -> eventPublisher.deleteWithEvent(uri))))`,
  then `204`. Do not keep today's `deleteDomainSubscription...().then(super.delete(...))`, because that runs the read
  *after* the NGSI-LD subscription is gone, so a hub DELETE answering `404` (missing id, or a denial if
  `TMForumSubscription` is ever governed) would still have removed it. Keep the hub method named `delete(String id)`
  so the 13 `EventSubscriptionApiController`s need no change. Drop `@Override` once Step 3 removes the parent method.
  Here it still overrides.
- `product-catalog/.../rest/{Catalog,Category,ProductOffering,ProductOfferingPrice,ProductSpecification}ApiController`:
  call `delete(id, <Domain>.class)` with the class each controller's `retrieve` uses.
- `common/src/test/.../rest/CharacterizationTestController` (and `CharacterizationSubscriptionController` if needed):
  switch to the two-argument form.
- `access-policy/.../PolicyEnforcingEntityRepository.java`: add the request's HTTP method to `OBSERVED_DENIAL`, so an
  `observe` log tells a would-be-blocked `DELETE`/`PATCH` from a `GET`. Keep the no-PII rule. Update the class Javadoc:
  writes are gated by the controller's read before the write (AP-23), not by this class's write methods. Adjust
  `PolicyEnforcingEntityRepositoryTest`'s log assertion.
- Tests, in `AbstractApiControllerTest`, parameterized where the cases share a shape:
  - entity present: `get` happens before `deleteWithEvent` (Mockito `InOrder`), and the answer is `204`.
  - `get` empty: `NOT_FOUND`, and `verify(eventPublisher, never()).deleteWithEvent(any())` holds. This checks that
    the method is never *called*, not only that its mono is never subscribed, so it catches an eager `.then(...)`.
  - non-NGSI-LD id: `NOT_FOUND`, with no read and no delete.

  `AbstractSubscriptionApiControllerTest`, broker-notifications branch:
  - subscription present: `InOrder` shows `get(..., TMForumSubscription.class)`, then
    `deleteDomainSubscriptionByTmForumSubscription`, then `deleteWithEvent`, and the answer is `204`.
  - `get` empty: `NOT_FOUND`, and neither `deleteDomainSubscriptionByTmForumSubscription` nor `deleteWithEvent` is
    called.

  Without broker notifications, the hub delete reads `TMForumSubscription` before `deleteWithEvent`.
- `product-catalog/src/test/.../AccessPolicyProductOfferingIT#deleteOfDeniedEntityIsNotYetBlocked_AP23` asserts the
  D6 gap (B's DELETE of a denied offering answers `204`, the offering is gone), so it fails once
  `ProductOfferingApiController` uses the gated delete. Flip it in this step: rename it to `deleteOfDeniedEntityIsBlocked`,
  assert `404` for B, then read the offering back as A and assert it still exists (`200`). Replace its "Known gap D6"
  Javadoc with one line saying a subject that cannot read an entity cannot delete it (AP-23). It stays next to the other
  UC-1 cases; `AccessPolicyWriteDenialIT` (Step 4) covers the owner-policy matrix and `observe` mode, which this test
  does not.

Acceptance: `mvn test -pl common,access-policy,product-catalog -am` is green. `mvn integration-test -pl
product-catalog` is green on the default broker, in particular the generated delete `404` cases, `HubLookupIT`,
`EventSubscriptionApiIT`, `DeleteEventBrokerIT` and the flipped `AccessPolicyProductOfferingIT`.

### Step 3: Move every remaining controller to the gated delete and close the bypass
- Switch each remaining `delete(id)` call to `delete(id, <Domain>.class)`, using the class that controller's
  `retrieve`/`patch` uses:
  - `account`: BillFormat, BillPresentationMedia, BillingAccount, BillingCycleSpecification, FinancialAccount,
    PartyAccount, SettlementAccount
  - `agreement`: Agreement, AgreementSpec
  - `customer-bill-management`: ExtendedAppliedCustomerBillingRate, ExtendedCustomerBill
  - `customer-management`: Customer
  - `document-management`: DocumentSpecification. Both calls go inside its `deletionStep` flow, so keep that flow
    intact.
  - `party-catalog`: Individual
  - `party-role`: PartyRole
  - `product-inventory`: Product
  - `product-ordering-management`: ProductOrdering
  - `quote`: Quote
  - `resource-catalog`: ResourceCandidate, ResourceCatalog, ResourceCategory, ResourceSpecifcation
  - `resource-function-activation`: ResourceFunction
  - `resource-inventory`: Resource
  - `resource-order-management`: ResourceOrder
  - `service-catalog`: ServiceCandidate, ServiceCatalog, ServiceCategory, ServiceSpecification
  - `service-inventory`: Service
  - `service-order-management`: ServiceOrder
  - `software-management`: Resource, ResourceSpecification
  - `usage-management`: Usage, UsageSpecification

  Find the full set with `git grep -n "delete(id)" -- '*/src/main/*.java'`.
- **Polymorphic controllers resolve the class per id. Do not pass the base class.** `software-management`
  `ResourceApiController` and `ResourceSpecificationApiController`, `resource-inventory` `ResourceApiController` and
  `resource-catalog` `ResourceSpecifcationApiController` serve sub-types (e.g. `urn:ngsi-ld:logical-resource:...`).
  Both adapters' `get` returns empty when `IdHelper.hasTypeSegmentOf(id, entityClass)` is false, so
  `delete(id, Resource.class)` would answer `404` for every sub-type and delete nothing. Compute the class exactly as
  their `retrieve`/`patch` do, `ResourceTypeRegistry.getResourceClass(extractTypeFromId(id))` (or `getSpecClass` for
  specifications), and pass it to `delete(id, entityClass)`; `Class<? extends Resource>` fits `Class<?>`. Do this only
  after the NGSI-LD id check, as `patch` does: for `invalid-id`, `extractTypeFromId` returns `null` and the registry's
  `Map.ofEntries(...).getOrDefault(null, ...)` throws an NPE, which would turn the generated `deleteXxx404` case into
  `500`. Either keep an explicit `IdHelper.isNgsiLdId` check (throwing the same `NOT_FOUND`) before resolving the
  class, or resolve it inside a `Mono.defer` behind `readForWrite`'s check.
- `party-catalog/.../rest/OrganizationApiController#deleteOrganization` calls `eventPublisher.deleteWithEvent`
  directly. Route it through `delete(id, Organization.class)` and keep its `DeletionException` for the invalid-id case
  only if an existing test asserts it. Otherwise use the common path.
- Remove `AbstractApiController#delete(String id)`, and remove `@Override` from the hub's `delete(String id)`.
- `all-in-one/src/test/.../architecture/ControllerStorageBoundaryTest`: add a rule that only `AbstractApiController`
  and `AbstractSubscriptionApiController` (including their lambdas; the hub delete calls `deleteWithEvent` after its
  own `readForWrite`) call `EntityEventPublisher.deleteWithEvent`/`updateWithEvent`, so no controller can skip the
  gated read again. Use named constants, and add the rule to the existing parameterized `rules()` stream.
- `AGENTS.md`: add one Key Conventions line: every API write goes through `AbstractApiController#patch`/`delete(id,
  class)`, which read through the decorated port first (AP-23).

Acceptance: `mvn clean install -DskipTests -DskipITs` compiles everything, `all-in-one` included, and `mvn test` is
green, `ControllerStorageBoundaryTest` included. Spot-check one module IT that deletes (e.g. `mvn integration-test -pl
party-catalog`) so the class choices map correctly. The sub-type deletes must stay green:
`mvn integration-test -pl software-management -Dit.test='ResourceApiIT,ResourceSpecificationApiIT' -DskipTests`
(`deleteSubTypeResource204`, `deleteSubTypeResourceSpecification204`, and the `deleteXxx404` cases with `invalid-id`)
and `mvn integration-test -pl resource-inventory -Dit.test=ResourceApiIT -DskipTests`.

### Step 4: `AccessPolicyWriteDenialIT`
Add `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyWriteDenialIT.java`. Model it on
`AccessPolicyOwnerExemptionIT`: `@Property(access-policy.enabled=true)`, `TestPropertyProvider` with
`AccessPolicyTestSupport.start()`, `StubPolicyDecisionPoint` via `pdp()`, and the decision cache invalidated in
`@BeforeEach`. Reuse its owner policy fixtures (`/access-policy/owner-exemption-*.json`, a `ProductSpecification`
owned by provider A). Do not add a `@BrokerOnly` tag, so it runs on every storage backend.
- `@ParameterizedTest` over a `Write` enum (`DELETE`, `PATCH` with a fixed new `name`) × a `Caller` enum (owner A →
  `204`/`200`, non-owner B → `404`), via `@MethodSource`:
  - non-owner: `404` with `NOT_FOUND_MESSAGE`. Then invalidate the decision cache and read the entity back **as the
    owner**. It still exists, and for `PATCH` its `name` is unchanged.
  - owner: success. Read back as the owner: gone (`404`) for `DELETE`, and the new `name` for `PATCH`.
- `observe` mode, parameterized over `DELETE`/`PATCH` as the non-owner: set `properties.setMode(OBSERVE)` and restore
  `ENFORCE` in `@AfterEach`, as `AccessPolicySubjectResolutionIT` does. The write succeeds, the owner's read-back shows
  the write took effect, and a logback `ListAppender` on `PolicyEnforcingEntityRepository`'s logger captured one
  `OBSERVED_DENIAL` line naming the entity id and the request method.
- Constants for every path, status, name and identity. Short class Javadoc citing AP-23/D6.

Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyWriteDenialIT -DskipTests` passes on the
default broker and with `-Dbroker=postgresql`. The other `AccessPolicy*IT` still pass.

### Step 5: Record the decision
- `doc/access-policies/DECISIONS.md`: add **AP-8 — A write is gated by the read before it** (Context / Decision /
  Consequences / Alternatives, the same shape as AP-7) and a row in the index table. Content:
  - why the controller and not the decorator: the publishers bypass the decorator on both backends.
  - the `delete(id, class)` signature.
  - action `read` reused, and why.
  - the consequences when the feature is off: one extra read per `DELETE`, and an entity that cannot be mapped on
    read (the gated `get` fails or returns empty) can no longer be deleted through the API. That is a small departure
    from "inert when off"; such an entity has to be removed in storage directly.
  - the new ArchUnit rule.
  - `observe` logs carry the HTTP method.
- `doc/access-policies/TICKETS.md` §AP-23: add a short "Resolution" line pointing to AP-8, and mark D6 resolved in the
  corrections table. In §AP-08, drop or adjust the sentence that still asserts the open gap.
- `doc/access-policies/ARCHITECTURE.md` "Actions": note that `update`/`delete` are currently enforced as the `read`
  decision at scope `catalog` (AP-8).

Acceptance: the docs only. The links resolve (anchors match the headings).
