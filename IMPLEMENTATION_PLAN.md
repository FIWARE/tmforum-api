# Implementation Plan: TMForum - Access Policies - 16 - Catalog and category policies

## Overview
`Catalog` and `Category` carry their own ODRL `accessPolicy` as a top-level extension property (`@schemaLocation` →
`Entity.additionalProperties`). Nothing is registered at the PDP; the policy goes to `/validate` with the entity like
every other carried policy. An offering inherits (union, never override) the policies of its categories, their parent
categories, and every `Catalog` that lists one of those categories. That last link is a reverse lookup, cached in
`policy-compositions`. Behind `access-policy.derive-catalog-visibility` (default `false`), a catalog with no policy of
its own is hidden when none of its offerings is visible to the subject. The storage reads this costs are counted in tests.

Design decisions this plan fixes (from the analysis comment and the code):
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
* **Upward rule scope.** Only offerings whose `category` is one of the catalog's **direct** categories count. If a
  catalog's offerings all sit in subcategories, it is hidden under `true`. This fails closed and is documented as a
  known deviation.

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
  is the path for direct `EntityRepository` writers.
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
  `CompositionCache.entityChanged(id)`: if `id`'s NGSI-LD type segment is in
  `PolicyCarriers.containerEntityTypes()`, then `invalidateAll` (catalog writes are rare and change membership of any
  category), else `evict(id)` as today. Failures stay logged misses.
* Tests: `PolicyResolverTest` (an offering inherits its catalog's policy through a category and a parent category, two
  catalogs are a union, an over-limit result or a failing query is unreadable, a uid collision between offering and
  catalog fails closed, the cached lookup is reused), `CompositionCacheTest` (a catalog id invalidates all, any other
  id evicts one), and `CategoryPolicyCarrierTest` (query shape).
* Acceptance: an offering without a policy, in a category listed by a catalog whose policy denies the subject, answers
  `404` by id and is absent from `/productOffering` lists. The catalog's policy is sent to the PDP with the offering
  as `resource`.

### Step 6: Upward derivation behind `derive-catalog-visibility`
* SPI: `PolicyCarrier.contents(T entity)`, default `List.of()`, returns `List<ContainerQuery>`-shaped queries for the
  entities `entity` contains. Reuse the record or add a sibling `ContentsQuery`, whichever reads better.
  `CatalogPolicyCarrier.contents`: offerings (`ProductOffering.class`, its entity type) whose `category.id` is any of
  the catalog's **direct** category ids. If there are none, the list is empty.
* `PolicyEnforcingEntityRepository.decide(entity, type, id, subject)`: when
  `properties.isDeriveCatalogVisibility()`, the resolved policies are empty (no own policy, nothing unreadable) and
  `contents` is non-empty, it does not apply the default decision. Instead it probes:
  * It pages the contents through the **delegate** (window `properties.getOverfetchFactor()`-sized, bounded by
    `max-scan`), decides each item with `decide(...)` (each offering's own and inherited policies), and stops at the
    first permit.
  * Permit means visible, with a new `AccessDecision.Source.DERIVED`. No visible offering, or the budget running out,
    means denied (`DERIVED`). The budget running out is logged.
  * A catalog with its own policy is decided by that policy only.
  * Offerings never look upward, so there is no recursion: the downward walk reads containers but never decides them.
* With `false` (default), nothing here runs, so it adds no query.
* Tests in `PolicyEnforcingEntityRepositoryTest`, parameterized over the flag, with a counting fake delegate:
  * a catalog with a visible offering is shown under both values;
  * a catalog with only hidden offerings is shown under `false` and hidden under `true`;
  * a catalog with its own policy ignores the flag;
  * an empty catalog is hidden under `true`.
  Assert the **number of delegate `findEntities` calls the upward rule adds**: 0 under `false`, and ≥1 per candidate
  catalog under `true`, with the exact figure for the fixture. Put the figure in the test name or its comment.

### Step 7: `AccessPolicyCatalogIT`
`product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyCatalogIT.java` runs on all storages
like `AccessPolicyCompositionIT`. It is `@ParameterizedClass` over `derive-catalog-visibility` (`false`, `true`); follow
`AccessPolicyPaginationIT`'s `@ParameterizedClass` + `@BeforeParameterizedClassInvocation` pattern for per-value
properties.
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
  * The public catalog (empty for the non-partner) is visible under `false` and absent/`404` under `true`.
  * A PATCH of the preview catalog's policy, and a newly created second catalog listing `public` with a denying
    policy, take effect at once. This covers the eviction from Steps 4 and 5.
* Query count: a test-scoped `BeanCreatedEventListener<EntityRepository>` gated by a `test.record-adapter-reads`
  property wraps only the `@StorageAdapter` bean and counts `findEntities` calls, the same pattern as
  `productcatalog/storage/StatementRecorder`. Assert the extra calls a `/catalog` list costs under `true` versus
  `false` (0 extra under `false`).
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCatalogIT -DskipTests` passes for
  `-Dbroker=orion-ld`, `scorpio` and `postgresql`.

### Step 8: Design docs and context file
* `doc/access-policies/TICKETS.md` AP-14: replace "registered at the PDP / target-id matching" with the carrier-based
  design and the reverse lookup. Reverse the L772-774 note: catalog and category policies are composed in, and the
  request still carries no `resource.catalog`. Record the risk outcome: no TMF620 schema change was needed, because
  the policy is an extension.
* `ARCHITECTURE.md`: close open question 3, update the `derive-catalog-visibility` row (cost per candidate catalog, with
  the measured figure from Step 6/7), the composition section (category/catalog links, depth 8, `containedBy:` cache
  keys, invalidate-all on catalog writes, create notifications), and the direct-categories-only known deviation.
* `USE_CASES.md` UC-3 preconditions and `POLICY_EXAMPLES.md` "a catalog restricted to a named partner": the policy is
  carried on the catalog as `accessPolicy` with `@schemaLocation`, not registered at the PDP.
* `AGENTS.md`: the new carriers and SPI methods (`containedBy`, `containerEntityTypes`, `contents`) in the
  `access-policy/` entry, and `EntityChangeListener` now firing on create.
