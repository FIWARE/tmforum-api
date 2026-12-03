# Implementation Plan: TMForum - Access Policies - 16 - Catalog and category policies

## Overview
`Catalog` and `Category` carry their own ODRL `accessPolicy` as a top-level extension property (`@schemaLocation` →
`Entity.additionalProperties`). The policy goes to `/validate` together with the entity, like every other carried
policy. An offering inherits the policies of its categories, of their parent categories, and of every `Catalog` that
lists one of those categories (union, never override). That last link is a reverse lookup, cached in
`policy-compositions`. A catalog's or category's own visibility depends on its own policy only. There is no upward
derivation from its offerings, and `access-policy.derive-catalog-visibility` is retired.

**This replaces the mechanism that TICKETS.md AP-14, ARCHITECTURE.md §3, DECISIONS.md and POLICY_EXAMPLES.md
describe.** Those documents register catalog and category policies at the PDP and match them by `odrl:target` id. The
owner decided against that in the review of PR #3: nothing is registered at the PDP, and every policy stays in the
TMForum entity. The code agrees. `PolicyDecisionPoint` only calls `/validate` with the policy in the request, so it has
no way to look a policy up by target, and target matching would need a new PDP contract. TMF620 gives `Catalog` and
`Category` no characteristic array, so the policy rides on the entity as an `@schemaLocation` extension, which needs
no TMF620 change. That closes the ticket's risk: no schema proposal is needed. Step 8 rewrites those documents.

Design decisions this plan fixes (from the owner's answers on PR #3 and the code):
* **No PDP registration.** Catalog and category policies are read from the entity, never from the PDP.
* **An offering's catalogs.** Every catalog connected to the offering through one of its categories (or a parent of
  one) is "the offering's catalog". There can be several, and their policies are a union.
* **The API extracts the links.** The TMForum API finds the categories and catalogs of an offering (forward walk plus
  reverse lookup) and sends their policies. The PDP/PAP is not asked to resolve them.
* **No upward rule.** A catalog is visible unless its own policy (or, without one, `default-decision`) prevents it.
  Each offering's visibility depends on its own policies and inherited ones. An empty catalog stays visible.
* **Where the classes live.** `ProductOfferingPolicyCarrier` is in `product-shared-models`, so every module that uses
  product models governs offerings (and AP-16 will decide them in ordering/quote). To give the same answer on every
  path (UC-4), those modules also need the `Catalog` class and its carrier. `Catalog` therefore moves to
  `product-shared-models` and keeps its package `org.fiware.tmforum.productcatalog.domain`, following the precedent of
  `service-shared-models/.../service/ServiceSpecification.java` (package `servicecatalog.domain`). `all-in-one`
  compiles `product-catalog/src/main/java` and also depends on `product-shared-models`, so it needs no change.
* **Carriers never read storage.** A reverse link is declared as a query. The carrier returns a storage-neutral
  `EntityQuery`, and `PolicyResolver` runs it on the `@StorageAdapter` delegate (undecorated, like the forward walk).
* **The PDP request is unchanged.** Inherited catalog/category policies are decided against the root entity's
  `resource` (the offering), exactly like AP-11 composed policies. There is no `resource.catalog` field.
* **Depth.** Category parent chains count toward `PolicyResolver.MAX_COMPOSITION_DEPTH`. It is raised from 4 to 8, so
  a realistic category tree does not fail closed. A deeper chain still fails closed.

## Steps

### Step 1: Move `Catalog` to product-shared-models
Pure refactor, no behaviour change.
* `git mv product-catalog/src/main/java/org/fiware/tmforum/productcatalog/domain/Catalog.java
  product-shared-models/src/main/java/org/fiware/tmforum/product/Catalog.java`. Keep
  `package org.fiware.tmforum.productcatalog.domain;` so no import changes anywhere (14 files reference it).
* Check that `product-shared-models` has everything `Catalog` needs: `CategoryRef` is local, while `RelatedParty`,
  `TimePeriod`, `EntityWithId` and `VersionedEntity` come from `common` (provided). Also check that no class in
  `all-in-one` or `data-migrator` now exists twice on the classpath.
* Acceptance: `mvn clean install -DskipTests -DskipITs` succeeds. `mvn test -pl product-shared-models,product-catalog,all-in-one -am`
  is green. Update the `*-shared-models/` line in `AGENTS.md` to say that `Catalog` lives there under its old package.

### Step 2: `CatalogPolicyCarrier` and `CategoryPolicyCarrier` (own policy)
Each governs its type by its own top-level `accessPolicy` extension.
* New `product-shared-models/src/main/java/org/fiware/tmforum/product/CatalogPolicyCarrier.java`
  (`PolicyCarrier<Catalog>`) and `CategoryPolicyCarrier.java` (`PolicyCarrier<Category>`). Both are `@Singleton` and
  carry `@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`, modelled on
  `ProductOfferingPolicyCarrier`:
  * `id` returns `getId()`. `hasOwnType` uses `IdHelper.hasTypeSegmentOf`.
  * `carriedPolicies` reads `entity.getAdditionalProperties()` for the name `accessPolicy`. Reuse
    `ProductOfferingPolicyCarrier.ACCESS_POLICY` (or move the constant to a shared place) and build each entry with
    `PolicyValues.carried(location, value, objectMapper)`, location `"accessPolicy"`. A `contractPolicy` on a
    catalog or category is **not** read.
  * Do not override `composedOf` yet (Step 3).
* New IT schema key `entity-access-policy-schema.json` in `k3s/schema-provider/static-fileserver.yaml`: one object
  property `accessPolicy`, the same shape as `product-offering-term-policy-schema.json`. Catalog and Category fixtures
  set `@schemaLocation` to `http://localhost:3000/schemas/entity-access-policy-schema.json`.
* Tests: one parameterized `CatalogAndCategoryPolicyCarrierTest` in `product-shared-models/src/test/.../product/`,
  with cases for no extensions, an unrelated extension, an `accessPolicy`, a `contractPolicy` (ignored), and a
  foreign id type. Extend `ProductOfferingPolicyRoundTripIT` (or add a case to it) so that a Catalog and a Category
  carrying `accessPolicy` read back with it intact on all storages. Update the expected carrier sets in
  `customer-bill-management` and `party-role` `PolicyCarriersStartupTest`, and in any other test that lists the
  registered carriers.
* Acceptance: with access policies enabled, a catalog or category whose own policy denies the subject answers `404` /
  is absent from lists. With the feature off, nothing changes.

### Step 3: Forward composition: offering → category → parent category
* `ProductOfferingPolicyCarrier.composedOf` also returns one `ComposedReference(id, Category.class)` per
  `entity.getCategory()` entry (null-safe, the existing `productSpecification` reference first).
* `CategoryPolicyCarrier.composedOf` returns `parentId` as `ComposedReference(id, Category.class)` when it is set.
* `PolicyResolver.MAX_COMPOSITION_DEPTH`: 4 → 8. The constant's comment says that category chains count toward it.
  Adjust the depth case in `PolicyResolverTest`.
* Cycles (`parentId` loops) and diamonds are already handled by the walk's `visited` set. Add a resolver test for a
  parent cycle anyway.
* Tests: extend `ProductOfferingPolicyCarrierTest` (parameterized over 0/1/n categories, with and without a
  specification) and the Step-2 carrier test (`parentId` set/unset).
* Acceptance: an offering in a category whose policy denies the subject, or whose parent category's policy does, is
  hidden (`404` by id, absent from lists). The offering's own policy is still decided as well (union).

### Step 4: Tell `EntityChangeListener`s about creates
A newly created catalog changes which catalogs contain an existing category. Today listeners only hear about updates
and deletes, so a cached reverse lookup (Step 5) would miss the new catalog's policy until the TTL runs out. That is a
fail-open window.
* `storage-api/.../EntityChangeListener.java`: change the contract (doc) to "after a create, update or delete of
  `id` committed".
* `common/.../notification/DirectEntityEventPublisher.createWithEvent` and
  `storage-postgresql/.../OutboxEntityEventPublisher.createWithEvent` call `changeNotifier.changed(id)` after the
  create succeeded, before the event is fired. Take the id the same way the publishers/repositories already do for
  the entity (e.g. `EntityWithId.getId()`). An entity without an id notifies nothing.
* `access-policy/.../PolicyEnforcingEntityRepository.createDomainEntity` evicts like `updateDomainEntity` does. That
  is the path for direct `EntityRepository` writers. `EntityWithId` is in `common`, out of `access-policy`'s reach, so
  it takes the id from `PolicyCarriers.idOf(entity)`. An ungoverned type, or an unusable id, evicts nothing: only
  governed entities have cached nodes, and a catalog is governed.
* `CompositionCache` is the only listener today (`grep "implements.*EntityChangeListener"`), and evicting on create is
  harmless.
* Tests: extend `DirectEntityEventPublisherTest` and `OutboxEntityEventPublisherTest` (create notifies once, a failed
  create notifies nothing), and `PolicyEnforcingEntityRepositoryTest` for the create eviction.

### Step 5: Reverse containment: category → catalog(s) in `PolicyResolver`
* New SPI types in `access-policy`:
  * `record ContainerQuery(Class<?> type, String entityType, EntityQuery query)`: the containers of an entity,
    expressed as a port query (`EntityQuery` from `storage-api`).
  * `PolicyCarrier.containedBy(T entity)`, default `List.of()`: the queries for the entities that contain `entity`
    and whose policies it inherits. It must only build queries, never read storage.
  * `PolicyCarrier.containerEntityTypes()`, default `Set.of()`: the NGSI-LD types `containedBy` can return. It is
    static, so a write of such a type can invalidate cached lookups in every process. `PolicyCarriers` exposes their
    union, together with a `containedBy` dispatch alongside `view`.
* `CategoryPolicyCarrier.containedBy`: one `ContainerQuery(Catalog.class, Catalog.TYPE_CATALOG, query)`, where `query`
  is exactly what `QueryParser` produces for `GET /catalog?category.id=<categoryId>`. Build it through `QueryParser`
  if it is reachable from the carrier, else construct the same `QueryFilter.Comparison` and assert in the test that
  it equals the parser's output. `containerEntityTypes()` = `{Catalog.TYPE_CATALOG}`.
* `PolicyResolver`: for every visited node, the root included, run the node's `containedBy` queries through
  `delegate.findEntities(0, MAX_CONTAINERS + 1, type, query, null, entityType)`.
  * Each container found is visited like a composed node: its own policies are added, prefixed by its id, through
    `CompositionCache` under its own id, and the visit goes one depth level deeper.
  * More than `MAX_CONTAINERS` (named constant, 100) results, or a failing query, adds an `UnreadablePolicy`, so the
    entity fails closed. An empty result adds nothing.
  * Containers are only looked up for governed nodes, and each container's own `containedBy` is followed too (empty
    for `Catalog`), so the mechanism stays generic.
* Caching the lookup: store its result in `policy-compositions` under the key `containedBy:<id>` as a `CompositionNode`
  with no carried policies and the containers as `composedOf` references. That way no new cache needs to be
  configured in the 21 modules' yaml files, and the Redis codec keeps working. Name the key prefix as a constant.
* The type check lives in `CompositionCache.evict(String id)` itself, the one method both write paths reach:
  `entityChanged` (API writes through an `EntityEventPublisher`) delegates to it, and so do
  `PolicyEnforcingEntityRepository`'s `create`/`update`/`deleteDomainEntity` (direct writers). If `id`'s NGSI-LD type
  segment is in `PolicyCarriers.containerEntityTypes()`, `evict` runs `invalidateAll` (catalog writes are rare and
  change the containers of any category). Any other id is evicted alone, as today. Failures stay logged misses.
  `CompositionCache` gets `PolicyCarriers` injected for this.
* Tests: `PolicyResolverTest` (an offering inherits its catalog's policy through a category and a parent category, two
  catalogs are a union, an over-limit result or a failing query is unreadable, a uid collision between offering and
  catalog fails closed, the cached lookup is reused), `CompositionCacheTest` (parameterized: a catalog id invalidates
  all through both `evict` and `entityChanged`, any other id evicts one), `CategoryPolicyCarrierTest` (query shape),
  and `PolicyEnforcingEntityRepositoryTest` (parameterized over create/update/delete of a catalog through the
  decorator: a cached `containedBy:<categoryId>` entry is gone afterwards).
* Acceptance: an offering without a policy, in a category listed by a catalog whose policy denies the subject, answers
  `404` by id and is absent from `/productOffering` lists. The catalog's policy is sent to the PDP with the offering
  as `resource`.

### Step 6: Retire `derive-catalog-visibility`
The owner ruled out the upward rule (PR #3 review): a catalog is visible unless its own policy prevents it, and each
offering is decided by its own and inherited policies. The flag has no reader today, so this changes no behaviour.
* `AccessPolicyProperties`: delete `deriveCatalogVisibility`.
* `AccessPolicyConfigurationGuard`: drop its `TYPED_KEYS` entry and add
  `removedKey("derive-catalog-visibility", CATALOG_VISIBILITY_HINT)` to `REMOVED_KEYS`. The hint says that a catalog's
  visibility follows its own `accessPolicy` only, so a deployment that still sets the key fails at startup with that
  reason instead of silently getting nothing.
* Tests (`AccessPolicyPropertiesTest`): drop the `derive-catalog-visibility` binding case and add the key to the
  parameterized removed-key cases next to `bypass-subjects` (both `true` and `false` fail the startup).
* Remove the key from every `application*.yaml` and doc sample that sets it (`git grep derive-catalog-visibility`).

### Step 7: `AccessPolicyCatalogIT`
`product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyCatalogIT.java` runs on all storages
like `AccessPolicyCompositionIT`. It is not parameterized over a flag (there is none left).
* Fixture (UC-3):
  * a "Partner Preview" catalog with an `accessPolicy` permitting only the partner identity (rules in
    `StubPolicyDecisionPoint`), listing category `preview`, with 2 offerings without a policy in that category;
  * a public catalog with no policy, listing category `public`, with 1 offering whose own policy denies the
    non-partner.
  JSON fixtures go under `src/test/resources/access-policy/` and use the `entity-access-policy-schema.json` key from
  Step 2.
* Assertions:
  * Partner: lists and reads both catalogs and all 3 offerings.
  * Non-partner: the preview catalog is absent from `/catalog` and `404` by id. Its offerings are absent from
    `/productOffering` and `404` by id.
  * Non-partner: the public catalog is listed and readable although none of its offerings is visible to them (no
    upward rule). Its offering is absent and `404` by id.
  * A PATCH of the preview catalog's policy, and a newly created second catalog listing `public` with a denying
    policy, take effect at once. This covers the eviction from Steps 4 and 5.
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCatalogIT -DskipTests` passes for
  `-Dbroker=orion-ld`, `scorpio` and `postgresql`.

### Step 8: Design docs and context file
* `doc/access-policies/TICKETS.md` AP-14: replace "registered at the PDP / target-id matching" with the carrier-based
  design and the reverse lookup, citing the owner's decision. Reverse the note on L772-774: catalog and category
  policies are composed in by the API, and the request still carries no `resource.catalog`. Replace the upward-rule
  bullet, its acceptance criterion and the "parameterized over `derive-catalog-visibility`" test line with "a catalog's
  visibility is its own policy's". Record the risk outcome: no TMF620 schema change was needed, because the policy is
  an extension.
* `ARCHITECTURE.md`: close open question 3, rewrite §"3 — on a catalog or category" and the `Catalog`, `Category` row
  of the carrier table, drop the "Upward" bullet of "Derived visibility" and the `derive-catalog-visibility` rows of
  the property table and the sample yaml. Update the composition section (category/catalog links, depth 8,
  `containedBy:` cache keys, invalidate-all on catalog writes from both write paths, create notifications).
* `DECISIONS.md`: record the decision (policy on the entity, no PDP registration, no upward rule) where it currently
  says target-id matching.
* `USE_CASES.md` UC-3: preconditions (the policy is carried on the catalog as `accessPolicy` with `@schemaLocation`),
  replace the `derive-catalog-visibility` acceptance criterion with "an empty catalog stays visible", drop the open
  point and the flag parameterization. `POLICY_EXAMPLES.md` "a catalog restricted to a named partner": same carrier
  change, not registered at the PDP.
* `AGENTS.md`: the new carriers and SPI methods (`containedBy`, `containerEntityTypes`) in the `access-policy/` entry,
  `EntityChangeListener` now firing on create, and `derive-catalog-visibility` being a removed key.
