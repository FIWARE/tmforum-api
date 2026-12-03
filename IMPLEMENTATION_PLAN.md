# Implementation Plan: TMForum - Access Policies - 16 - Catalog and category policies

## Overview
`Catalog` and `Category` carry their own ODRL `accessPolicy` as a top-level extension property (`@schemaLocation` →
`Entity.additionalProperties`). The policy goes to `/validate` together with the entity, like every other carried
policy. Inheritance runs downwards only (union, never override):
* a `Catalog` is decided by its own policy only;
* a `Category` by its own, its parent categories' and every listing `Catalog`'s;
* a `ProductOffering` by its own (and its specification's, AP-11), its categories' and everything those inherit.

A link counts from either side: `ProductOffering.category` or `Category.productOffering`, `Category.parentId` or the
parent's `Category.subCategory`, and `Catalog.category`. Links held by the child are followed forwards. Links held by
the container are reverse lookups, cached in `policy-compositions`. There is no upward derivation from a container's
contents, and `access-policy.derive-catalog-visibility` is retired.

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
  one), with each link held by either side, is "the offering's catalog". There can be several, and their policies
  are a union.
* **The API extracts the links.** The TMForum API finds the categories and catalogs of an offering (forward walk plus
  reverse lookup) and sends their policies. The PDP/PAP is not asked to resolve them.
* **No upward rule.** A catalog is visible unless its own policy (or, without one, `default-decision`) prevents it.
  Each offering's visibility depends on its own policies and inherited ones. An empty catalog stays visible.
* **Categories inherit too.** A category in the "Partner Preview" catalog is as hidden as the catalog (UC-3). The
  resolver applies the walk to every governed root, a `Category` included, so no root-type special case exists.
* **Both link directions count.** TMF620 lets a provider build the tree from either side, and a child that only the
  container points at must not escape the container's policy (that would fail open). The price: `Category` becomes a
  container type, so every category write, like every catalog write, invalidates the whole `policy-compositions`
  cache. Both are rare compared with reads.
* **Where the classes live.** `ProductOfferingPolicyCarrier` is in `product-shared-models`, so every module that uses
  product models governs offerings (and AP-16 will decide them in ordering/quote). To give the same answer on every
  path (UC-4), those modules also need the `Catalog` class and its carrier. `Catalog` therefore moves to
  `product-shared-models` and keeps its package `org.fiware.tmforum.productcatalog.domain`, following the precedent of
  `service-shared-models/.../service/ServiceSpecification.java` (package `servicecatalog.domain`). `all-in-one`
  compiles `product-catalog/src/main/java` and also depends on `product-shared-models`, so it needs no change.
* **Carriers never read storage.** A reverse link is declared as a query. The carrier returns a storage-neutral
  `EntityQuery`, and `PolicyResolver` runs it on the `@StorageAdapter` delegate (undecorated, like the forward walk).
* **The PDP request is unchanged.** Inherited catalog/category policies are decided against the root entity's
  `resource` (the offering, or the category when a category is read), exactly like AP-11 composed policies. There is no `resource.catalog` field.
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
  hidden (`404` by id, absent from lists). So is a sub-category whose parent's policy denies the subject. The
  offering's own policy is still decided as well (union).

### Step 4: Tell `EntityChangeListener`s about creates
A newly created catalog changes which catalogs contain an existing category, and a newly created category with
`productOffering` or `subCategory` entries changes the containers of existing offerings and categories. Today listeners only hear about updates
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
  governed entities have cached nodes, and catalogs and categories are governed.
* `CompositionCache` is the only listener today (`grep "implements.*EntityChangeListener"`), and evicting on create is
  harmless.
* Tests: extend `DirectEntityEventPublisherTest` and `OutboxEntityEventPublisherTest` (create notifies once, a failed
  create notifies nothing), and `PolicyEnforcingEntityRepositoryTest` for the create eviction.

### Step 5: Reverse containment: links held by the container
* New SPI types in `access-policy`:
  * `record ContainerQuery(Class<?> type, String entityType, EntityQuery query)`: the containers of an entity,
    expressed as a port query (`EntityQuery` from `storage-api`).
  * `PolicyCarrier.containedBy(String id)`, default `List.of()`: the queries for the entities that contain the entity
    `id` and whose policies it inherits. It takes the **id, not the entity**: a walked node usually comes from
    `CompositionCache` as a `CompositionNode`, with no domain object to pass, and every query here needs the id only.
    It must only build queries, never read storage.
  * `PolicyCarrier.containerEntityTypes()`, default `Set.of()`: the NGSI-LD types `containedBy` can return. It is
    static, so a write of such a type can invalidate cached lookups in every process. `PolicyCarriers` exposes their
    union, and a `containedBy(Class<?> type, String id)` dispatch by the governed type (the root's class, or a
    reference's type).
* The queries (each is exactly what `QueryParser` produces for the matching `GET`; build them through `QueryParser`
  if it is reachable from the carrier, else construct the same `QueryFilter.Comparison` and assert in the test that
  it equals the parser's output):
  * `ProductOfferingPolicyCarrier.containedBy(id)`: `Category` by `productOffering.id=<id>`. `containerEntityTypes()`
    = `{Category.TYPE_CATEGORY}`.
  * `CategoryPolicyCarrier.containedBy(id)`: `Catalog` by `category.id=<id>`, and `Category` by `subCategory.id=<id>`.
    `containerEntityTypes()` = `{Catalog.TYPE_CATALOG, Category.TYPE_CATEGORY}`.
  * `CatalogPolicyCarrier`: none.
* `PolicyResolver`: for every visited governed node, the root included, look up its containers by its id and type:
  * through `compositionCache.node(CONTAINED_BY_PREFIX + id, load)`, where `load` runs each of
    `policyCarriers.containedBy(type, id)` through `delegate.findEntities(0, MAX_CONTAINERS + 1, type, query, null,
    entityType)` and returns a `CompositionNode` with no carried policies and the containers found as `composedOf`
    references. No entity is read, so a node cached under `<id>` while `containedBy:<id>` is not (TTL, independent
    eviction) still gets its containers. `CompositionCache.node` gets an overload taking the key and the type name,
    since there is no `ComposedReference` for this entry;
  * each container found is visited like a composed node (own policies prefixed by its id, cached under its own id,
    one depth level deeper), so its own containers are followed in turn (a catalog has none);
  * more than `MAX_CONTAINERS` (named constant, 100) results, or a failing query, fails the load. The resolver records
    an `UnreadablePolicy` for the node, so the entity fails closed, and nothing is cached, so the next read retries.
    An empty result is cached and adds nothing;
  * the walk's `visited` set dedups a container reached both forwards and in reverse (an offering whose
    `category` and whose category's `productOffering` both hold the link).
  Storing the lookup in `policy-compositions` under the prefixed key needs no new cache in the 21 modules' yaml files,
  and the Redis codec keeps working. Name the prefix as a constant.
* Eviction: `CompositionCache.evict(String id)` is the one method both write paths reach: `entityChanged` (API writes
  through an `EntityEventPublisher`) delegates to it, and so do `PolicyEnforcingEntityRepository`'s
  `create`/`update`/`deleteDomainEntity` (direct writers). If `id`'s NGSI-LD type segment is in
  `PolicyCarriers.containerEntityTypes()` (catalog, category), `evict` runs `invalidateAll`: such a write changes the
  containers of entities it does not name. Any other id evicts `<id>` and `containedBy:<id>`. Failures stay logged
  misses. `CompositionCache` gets `PolicyCarriers` injected for this.
* Tests:
  * `PolicyResolverTest`: an offering inherits its catalog's policy through a category and a parent category; the same
    through links held only by the container (`Category.productOffering`, `Category.subCategory`); a category root
    inherits its parent's and its catalog's policy; two catalogs are a union; an over-limit result or a failing query
    is unreadable and not cached; a uid collision between offering and catalog fails closed; the cached lookup is
    reused; **a category node cached under `<id>` while `containedBy:<id>` is missing** runs the container queries by
    id and reads no entity; a link present in both directions visits the container once.
  * `CompositionCacheTest` (parameterized): a catalog or category id invalidates all through both `evict` and
    `entityChanged`; an offering id evicts `<id>` and `containedBy:<id>` only.
  * Carrier tests for the query shapes (`CategoryPolicyCarrierTest`, `ProductOfferingPolicyCarrierTest`).
  * `PolicyEnforcingEntityRepositoryTest` (parameterized over create/update/delete × catalog/category through the
    decorator): a cached `containedBy:<id>` entry of another entity is gone afterwards.
* Acceptance: an offering without a policy, in a category listed by a catalog whose policy denies the subject, answers
  `404` by id and is absent from `/productOffering` lists, whichever side holds each link. So does the category on
  `/category`. The catalog's policy is sent to the PDP with the offering (or category) as `resource`.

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
* Fixture (UC-3). The IT's `default-decision` permits an entity without a policy (set it in the IT's properties if
  the test default differs). A third identity, `outsider`, is permitted by nothing below except where named.
  * a "Partner Preview" catalog with an `accessPolicy` permitting only the partner identity (rules in
    `StubPolicyDecisionPoint`), listing category `preview`. `preview` lists a sub-category `preview-sub` in its
    `subCategory` only (`preview-sub` has no `parentId`). Two offerings without a policy name `preview` in their own
    `category`. A third offering without a policy is listed only in `preview-sub`'s `productOffering` (its own
    `category` is empty). Neither category has a policy;
  * a public catalog with no policy, listing category `public` (no policy), with 1 offering whose own policy permits
    the partner and denies the non-partner.
  JSON fixtures go under `src/test/resources/access-policy/` and use the `entity-access-policy-schema.json` key from
  Step 2.
* Assertions:
  * Partner: lists and reads both catalogs, all three categories and all 4 offerings.
  * Non-partner: the preview catalog is absent from `/catalog` and `404` by id. `preview` and `preview-sub` are absent
    from `/category` and `404` by id. The 3 preview offerings, including the one linked only from `preview-sub`, are
    absent from `/productOffering` and `404` by id.
  * Non-partner: the public catalog and `public` are listed and readable although no offering in them is visible to
    them (no upward rule). The public offering is absent and `404` by id.
* Eviction, each as its own test with a fresh fixture. Both revoke access, the fail-open direction:
  * PATCH (update path, Step 5's invalidate-all): **as the partner**, read the preview catalog, both preview
    categories and the 3 preview offerings, so their nodes and lookups are cached. PATCH the preview catalog's
    `accessPolicy` to permit only `outsider`. Right after the PATCH returns, the partner gets `404` on the catalog,
    both categories and the 3 offerings, and none of them is in the partner's lists.
  * Create (Step 4's create notification): **as the partner**, read `public` and the public offering, which are
    visible and now cached. Create a second catalog listing `public` with an `accessPolicy` permitting only
    `outsider`. Right after the create returns, the partner gets `404` on `public` and on the public offering, and
    neither is in the partner's lists, while the public catalog stays visible to them. The non-partner is not used for
    this check: the offering's own policy already hides it from them, so their view would pass without any eviction.
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCatalogIT -DskipTests` passes for
  `-Dbroker=orion-ld`, `scorpio` and `postgresql`.

### Step 8: Design docs and context file
* `doc/access-policies/TICKETS.md` AP-14: replace "registered at the PDP / target-id matching" with the carrier-based
  design and the reverse lookup, citing the owner's decision. Reverse the note on L772-774: catalog and category
  policies are composed in by the API, and the request still carries no `resource.catalog`. Replace the upward-rule
  bullet, its acceptance criterion and the "parameterized over `derive-catalog-visibility`" test line with "a catalog's
  visibility is its own policy's; a category and an offering inherit from their containers". State that a link counts
  from either side (`category`/`productOffering`, `parentId`/`subCategory`, `Catalog.category`). Record the risk outcome: no TMF620 schema change was needed, because the policy is
  an extension.
* `ARCHITECTURE.md`: close open question 3, rewrite §"3 — on a catalog or category" and the `Catalog`, `Category` row
  of the carrier table, drop the "Upward" bullet of "Derived visibility" and the `derive-catalog-visibility` rows of
  the property table and the sample yaml. Update the composition section (category/catalog links in both directions,
  categories inheriting as roots, depth 8, `containedBy:` cache keys, invalidate-all on catalog and category writes
  from both write paths, create notifications).
* `DECISIONS.md`: record the decision (policy on the entity, no PDP registration, no upward rule, categories
  inherit, both link directions count) where it currently says target-id matching.
* `USE_CASES.md` UC-3: preconditions (the policy is carried on the catalog as `accessPolicy` with `@schemaLocation`),
  replace the `derive-catalog-visibility` acceptance criterion with "an empty catalog stays visible", drop the open
  point and the flag parameterization; add that the catalog's categories are hidden with it. `POLICY_EXAMPLES.md` "a
  catalog restricted to a named partner": same carrier change, not registered at the PDP, and a precondition that
  membership is any link from either side (an offering listed only in a category's `productOffering` inherits too).
* `AGENTS.md`: the new carriers and SPI methods (`containedBy`, `containerEntityTypes`) in the `access-policy/` entry,
  `EntityChangeListener` now firing on create, and `derive-catalog-visibility` being a removed key.
