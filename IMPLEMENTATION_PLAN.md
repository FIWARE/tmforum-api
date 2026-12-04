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
the container come from a container index: every catalog and category is scanned once, unfiltered, and the scan is
cached in `policy-compositions`. There is no upward derivation from a container's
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
  container index) and sends their policies. The PDP/PAP is not asked to resolve them.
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
* **Carriers never read storage.** A container carrier only reports the links its entity holds. `PolicyResolver`
  reads the containers on the `@StorageAdapter` delegate (undecorated, like the forward walk).
* **No filter on a list element.** The obvious reverse lookup (`Category` by `productOffering.id=<id>`) does not
  work on Orion-LD 1.9.0. The storage contract records this as `KnownDeviation.MULTI_ELEMENT_LIST_NEVER_MATCHES`
  (case `REFERENCE_ID_IN_A_LONGER_LIST`): a list longer than one element is never matched, so a category listing two
  offerings would answer `[]` and the offerings would escape its catalog's policy. Reverse links are therefore found
  by scanning the container types without a filter and reading each container's lists in memory. That gives the same
  answer on every storage, and it is cheap because containers are few (see the counts in Step 5).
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
and deletes, so a cached container index (Step 5) would miss the new catalog's policy until the TTL runs out. That is a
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
* New SPI in `access-policy`:
  * `PolicyCarrier.containedTypes()`, default `Set.of()`: the governed types whose entities this type lists and
    passes its policies to. It is static, so it can tell which types are containers (non-empty) and which types can be
    contained, without reading anything.
  * `PolicyCarrier.containedLinks(T entity)`, default `List.of()`: the `ComposedReference`s this container entity
    holds, read from the entity only.
  * `PolicyCarriers` exposes `containerTypes()` (classes and NGSI-LD types of the carriers with non-empty
    `containedTypes()`), `isContained(Class<?>)` (union of every `containedTypes()`) and a
    `containedLinks(Object entity)` dispatch.
* The carriers:
  * `CategoryPolicyCarrier`: `containedTypes()` = `{ProductOffering, Category}`. `containedLinks` returns
    `productOffering` entries as `ComposedReference(id, ProductOffering.class)` and `subCategory` entries as
    `ComposedReference(id, Category.class)` (null-safe).
  * `CatalogPolicyCarrier`: `containedTypes()` = `{Category}`. `containedLinks` returns the `category` entries.
  * `ProductOfferingPolicyCarrier`: none.
* `ContainerIndex` (new record, plain components so Jackson binds it for Redis): `String stamp` (a random UUID drawn
  when the load completes) and `Map<String, List<CompositionNode.Reference>> containersByChild`, mapping a contained
  id to the containers that list it. `CompositionCache.index(Mono<ContainerIndex> load)` keeps it in
  `policy-compositions` under one key, `CONTAINER_INDEX_KEY` (named constant), with the same
  never-store-empty-or-failed semantics as `node`. The cache's `JacksonObjectSerializer` reads by the requested
  class, so both value types can share the cache, and no new cache is needed in the 21 modules' yaml files.
* Warm index reads stay cheap on Redis. On the `redis` profile `policy-compositions` is a plain `RedisCache` with
  `JacksonObjectSerializer`, and `ClientTrackingRedisCache` gives it no near-cache, so reading `CONTAINER_INDEX_KEY`
  means a GET and a deserialize of a map with one entry per contained offering and category. Two measures keep that
  off the warm path:
  * `CompositionCache` keeps a process-local copy (`AtomicReference<ContainerIndex>`) and stores a second, tiny entry
    next to the index, `CONTAINER_INDEX_STAMP_KEY`, holding the index's `stamp`. A store writes the index first,
    then the stamp, both under the stale-store guard below. `index` reads only the stamp. If it equals the local
    copy's stamp, the local copy is returned without touching the index entry. Otherwise (no local copy, another
    stamp, or no stamp at all) it takes the single-flight path, which reads the index entry or loads it, and the
    local copy is replaced by what that path read from the cache or stored. A result the stale-store guard did not store
    goes to its callers only. A plain local copy without the stamp would be wrong: a catalog
    write in another process clears the shared Redis entries through its own `invalidateAll`, and this process would
    keep serving its old index until a restart. With the stamp gone, the next read here rebuilds. A
    container-type `evict` in this process also clears the local copy. A stamp left behind by a size eviction of the
    index entry still names the content of the local copy, so it is still valid. Under Caffeine the stamp read is an
    in-memory lookup.
  * The stamp entry converges on the index entry. The two `put`s are not atomic, so replicas rebuilding at the same
    time (the normal case right after a container write) can interleave as index A, index B, stamp B, stamp A, and
    leave index B with stamp A. Every process holding B would then miss the stamp on every decision. So when the
    single-flight path reads an index entry from the cache (not one it just loaded and stored) whose `stamp` differs
    from the stamp entry, or finds no stamp entry, it rewrites the stamp entry to that index's `stamp`, under the
    same stale-store guard as a store. Concurrent repairs write the same value, and a repair that loses a race with a
    newer store is repaired by the next reader, so each mismatch costs one extra index read per process. A repair
    that overlaps another process's `invalidateAll` can leave a stamp with no index, which is the cross-process
    window "Stale stores" already accepts for stores.
  * The walk fetches the index at most once. `Walk` memoizes the `Mono<ContainerIndex>` (`cache()`d on first use), so
    the root, each category and each parent category of one decision share one fetch, a failed fetch included.
* Single-flight loads in `CompositionCache`. List decisions run `PageRefill.DECISION_CONCURRENCY` (8) at a time on
  `boundedElastic`, so with `cached(id).switchIfEmpty(load)` a cold page would start up to 8 full index scans, and
  fetch the same container node several times. `CompositionCache` therefore keeps one in-flight read per key (the
  index key or a node id) in a `ConcurrentHashMap<String, InFlight>`. `InFlight` holds the global generation it
  started under, its own `stale` mark (see "Stale stores") and the shared `Mono`. The map is consulted **first**,
  before the cache: a read joins the existing entry, or installs a new one with `putIfAbsent` (the loser of that race
  joins the winner's). The shared `Mono` is the whole sequence `cached(key).switchIfEmpty(load.flatMap(guardedStore))`,
  so whoever installs an entry re-reads the cache inside it. The entry is removed with `remove(key, entry)` only after
  that sequence has terminated, i.e. after the store has finished or been skipped, never when the delegate emits. So a
  read that comes after a removal finds the stored value in the cache, and a read before it joins the entry: no
  interleaving starts a second load while the first one's result is on its way into the cache. A failure or an empty
  result is shared by the callers already waiting (they fail closed) and the next read retries. A caller that cancels
  (a refill that has its page) does not cancel the shared load for the others. This applies to `node` too, so each
  container `get` happens once per key.
* Building the index (`PolicyResolver`): for each of `policyCarriers.containerTypes()`, page through
  `delegate.findEntities(offset, maxWindow, type, null, null, entityType)`. No query is passed (see the
  "No filter on a list element" decision), and so no sort either: both brokers ignore `orderBy`
  (`KnownDeviation.SORT_IS_IGNORED`), so a sort could not make the pages stable anyway. The scan only yields the
  container ids: Orion-LD 1.9.0 leaves a list of two or more elements out of a query's entities (found by Step 7's IT,
  pinned by the storage contract as `KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY`), so each scanned container
  is read by id (`CONTAINER_READ_CONCURRENCY`, 16, at a time) and its `containedLinks` go into the map. A read that
  fails fails the load like a failing page; a container deleted between the scan and its read adds no link. The read
  also yields the container's `CompositionNode`, and the load hands these nodes to `CompositionCache` with the index
  (`ScannedIndex`): it stores them before the index, each under the index load's stale-store guard (a container write
  moves the generation, so the guard covers them), and the walk waits for the index before it reads a container node,
  so it finds the seeded node instead of reading the container a second time. Unsorted offset paging is not pinned by the storage contract, and a container
  skipped between pages would let its children escape its policy. So a scan of a type is checked for completeness
  against the `totalCount` of its first page: every page must report that same non-null `totalCount`, and paging
  stops as soon as the number of distinct container ids read reaches it (a `totalCount` of 0 stops after the first
  page). Stopping there saves the empty trailing page when a type's count is a multiple of `max-window`, and with it
  Orion-LD's re-count query for an empty page past the end (`NgsiLdEntityRepository.totalCount`). A short page
  before the count is reached, more distinct ids than the count, a changed count (a container created or deleted
  during the scan also causes one) or a null `totalCount` fails the load like an over-limit scan below. The error log
  names the type and both numbers, and for a null `totalCount` it names `general.countHeader` (unset, or a broker
  that does not send that header) as the likely cause.
* The count header is required. `NgsiLdEntityRepository.extractTotalCount` returns null when `general.countHeader`
  is unset, and the index would then never load, so every contained offering and category would answer `404`. A new
  `@Context` bean in `common/.../configuration/`, `AccessPolicyCountHeaderGuard`, carries
  `@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")` and
  `@Requires(notEnv = CommonConstants.POSTGRESQL_ENVIRONMENT)` and fails the startup when `general.countHeader` is
  null or blank, naming both properties. It lives in `common` because `GeneralProperties` is out of `access-policy`'s
  reach. The PostgreSQL adapter always reports `totalCount`. A broker that ignores the header is still caught by the
  null check above, at read time. Test: `AccessPolicyCountHeaderGuardTest`, parameterized over null, blank and a set
  header, with access policies on and off.
  More than the new `access-policy.max-container-scan` containers in total (default 10000; also add it
  to `AccessPolicyProperties`, the guard's `TYPED_KEYS` and `AccessPolicyPropertiesTest`), or a failing page, fails
  the load. Nothing is cached then, and every node that needed the index records an `UnreadablePolicy`, so the entity
  fails closed. The error log names the property. The limit is checked before any page past the first: the scan
  fetches the first page of each container type in turn and keeps a running sum of their `totalCount`s, and fails as
  soon as that sum exceeds `max-container-scan`. Only then does it page through the rest. An over-limit deployment
  therefore costs at most one call per container type per attempt, not a scan of up to `max-container-scan`
  containers.
* Failed loads are retried at a bounded rate. Some failures persist: an over-limit deployment, or a broker whose
  count header disagrees with its pages. Without a bound, every governed decision would start a new scan and still
  answer `404`, and single-flight only merges loads that overlap. So `CompositionCache` remembers a failed index load
  (an error, a completeness failure, over-limit) process-locally, with the time it failed, for
  `INDEX_FAILURE_RETRY_INTERVAL` (named constant, 5 s, measured on an injected `Clock`). Within that interval `index`
  starts no load: it still serves an index another process has stored (the stamp/local-copy path above), and
  otherwise it fails at once, so the entities stay fail-closed. The next read after the interval loads again. A
  container-type `evict` clears the remembered failure, so a catalog or category write that fixes the cause takes
  effect on the next read, and a successful store clears it as well. A failure is remembered under the same
  stale-store guard as a store: a load whose generation moved (a container write overlapped it, which is also what
  fails a scan's completeness check mid-scan) leaves no failure behind, and the next read scans again. Only the index is covered: a failed node load is
  one `get` and keeps today's retry-on-next-read. A transient outage also keeps contained entities at `404` for up to
  the interval after the broker recovers, which is the fail-closed direction.
* Walking: for every visited governed node whose type `isContained`, the root included, look up its id in the
  index. Each container found is visited like a composed node: its own policies are prefixed by its id, it is cached
  under its own id, it sits one depth level deeper, and its own containers are looked up in turn (a catalog has
  none). A node of a type that no carrier contains never loads the index. The node comes from the cache or from the
  entity, and only its id is needed, so a node served by `CompositionCache` gets its containers without a read. The
  walk's `visited` set dedups a container reached both forwards and through the index.
* A listed root is not trusted for its composition. The same Orion-LD deviation strips the root of a list decision:
  an offering whose own `category` holds two ids reaches `PageRefill` without them, so the forward walk would visit
  nothing and the offering would escape its categories' and catalogs' policies in lists while `404` by id (fail open).
  `PolicyResolver.resolveListed`, which `PolicyEnforcingEntityRepository` uses for every listed entity, therefore
  walks the listed entity's references followed by those of the root's stored node, read through
  `CompositionCache.node` like a composed node (cached under the root's id, evicted by its writes; a container root
  waits for the index, which seeded its node). A read that fails records an `UnreadablePolicy` at
  `<id>#storedComposition`; a root deleted since the list keeps its listed references. The root's own carried policies
  and the PDP `resource` still come from the listed entity: no carrier reads a policy from a relationship list. A
  `get` decision keeps `resolve`, since the entity it decides was read by id.
* Eviction: `CompositionCache.evict(String id)` is the one method both write paths reach. `entityChanged` (API
  writes through an `EntityEventPublisher`) delegates to it, and so do `PolicyEnforcingEntityRepository`'s
  `create`/`update`/`deleteDomainEntity` (direct writers). If `id`'s NGSI-LD type segment is one of
  `PolicyCarriers.containerTypes()` (catalog, category), `evict` runs `invalidateAll`, which drops the index and every
  node: such a write changes the containers of entities it does not name. Any other governed id evicts `<id>` only,
  and an ungoverned id nothing (see "Stale stores"). Failures
  stay logged misses. `CompositionCache` gets `PolicyCarriers` injected for this.
* Stale stores. Without a guard, a load that overlaps a write is stored after the eviction and lives until the TTL.
  For the index that is worse than for a node: the index is shared by every governed read, and the load that can lose
  the race is a whole multi-page scan. A catalog created mid-scan would be missed by every offering until the TTL,
  which is the fail-open direction Step 4 closes. The guard is scoped to what a write can make stale, so unrelated
  write traffic never discards a load:
  * `evict` of a container-type id (catalog, category) bumps a global `AtomicLong generation`, removes every
    in-flight entry and marks each one `stale`, then runs `invalidateAll`. Only these writes change the index and the
    containers of entities they do not name.
  * `evict` of any other governed id removes that id's own in-flight entry, if any, marks it `stale`, and invalidates
    `<id>`. It does not touch the generation, so an offering, order or event write during an index scan does not stop
    the index from being stored.
  * `evict` of an id whose NGSI-LD type segment no carrier owns does nothing. No node of that type can be cached:
    `PolicyResolver` skips ungoverned roots and composed references (`isGoverned`, L61/L82). In all-in-one that drops
    the evicts for orders, events and hub listeners.
  * A load stores only if its entry is not `stale` and the generation is still the one it started under. Otherwise
    its result goes to the callers already waiting on it (their reads overlapped the write) but is not stored, and the
    next read loads again. The check and the `put` are not atomic, so after the `put` both are checked again, and if
    either moved the key is invalidated.
  The guard covers writes this process commits. A write in another process reaches a shared Redis through its own
  invalidation, and an in-flight load here can still store over it until the TTL, as today (the class doc already
  says so).
* Cost, which takes over the ticket's "counted in a test" criterion from the retired flag. A cold index costs
  `max(1, ceil(catalogs / max-window)) + max(1, ceil(categories / max-window))` `findEntities` calls per process and
  TTL (a type with no containers still costs the one call that reports its count of 0), whatever the
  page size, the number of offerings read or the decision concurrency, because concurrent misses share one load, and
  whatever the write traffic on non-container types, because only a catalog or category write discards a scan. On top
  of that, every rebuild reads each container once by id: `catalogs + categories` `get`s (at most `max-container-scan`)
  at 16 in flight, and writes as many node entries into `policy-compositions` (Redis SETs on `redis`). The walk then
  reads no container itself, because the rebuild seeded its node; a container node a later decision misses (TTL or
  size eviction, or an index another process stored) costs one `get`. Seeding puts every container's node into the
  cache, so the cache's `maximumSize` (10000 in the in-memory profiles) should exceed the container count with room for
  the other governed nodes. The `max-container-scan` default of 10000 stays: at that bound a rebuild is 10000 `get`s,
  625 rounds of 16, which fits `CompositionCache.LOAD_TIMEOUT` (60 s) as long as a `get` takes under about 90 ms, and a
  rebuild happens only once per process after a catalog or category write. A deployment with that many containers and
  frequent container writes should lower the limit, so it fails closed visibly instead of rebuilding constantly. A warm
  cache costs no storage call and one
  read of the small stamp entry per decision (a Redis GET on `redis`, an in-memory lookup otherwise); the index
  entry is read and deserialized once per process after each rebuild, not per decision or per node. A catalog or
  category write, in this process or (through a shared Redis) another, costs one rebuild on the next read, and a
  stamp left mismatched by concurrent rebuilds costs one more index read per process before it is repaired. A
  container write during a scan fails that scan's completeness check, and the next read scans again. Without single-flight, a cold page would cost up to
  `DECISION_CONCURRENCY` times the scan. While the index cannot be loaded (over the limit, a persistent completeness
  failure, a storage outage), a process makes at most one load attempt per `INDEX_FAILURE_RETRY_INTERVAL`, whatever
  the number of decisions. An over-limit attempt costs at most one `findEntities` call per container type, and any
  other failing attempt at most the cold-index formula above plus one `get` per container listed before it failed.
  A list decision also reads its root's stored node: one `get` per listed governed entity whose node is not cached,
  0 when warm. A catalog or category write drops every node, so the first list after it re-reads each listed entity
  once per process, on top of the rebuild.
* Tests:
  * `PolicyResolverTest`: an offering inherits its catalog's policy through a category and a parent category; the same
    through links held only by the container (`Category.productOffering`, `Category.subCategory`), with each container
    list holding **two or more** ids; a category root inherits its parent's and its catalog's policy; two catalogs are
    a union; an over-limit scan or a failing page is unreadable and not cached; a uid collision between offering and
    catalog fails closed; a cached index is reused; a category node served from the cache gets its containers from the
    index and reads no entity; a link present in both directions visits the container once; a type that is never
    contained (e.g. `ProductSpecification`) does not load the index; every index `findEntities` call carries a null
    query, which pins the no-filter decision; a walk over an offering, two categories and a parent category fetches the
    index once. Read by id (`PolicyResolverContainerTest`): a scanned container whose `get` errors makes the index
    unreadable, nothing is cached and the next read after `INDEX_FAILURE_RETRY_INTERVAL` scans again; one whose `get` is
    empty (deleted after the scan) adds no link and the index is still built; each container is read once, by the
    scan, which seeds the walk's node. Listed roots (`PolicyResolverContainerTest`): an offering listed without its two
    categories inherits them and their catalog through `resolveListed` (and not through `resolve`); its stored node is
    read once, then served from the cache until its own evict; a failing read is unreadable at `storedComposition`
    while the listed links are still followed; a root deleted since the list keeps its listed links. Completeness (parameterized over the type and the page): a page whose `totalCount` differs from the
    first page's, a null `totalCount`, a short page before `totalCount` distinct ids were read (a container skipped
    between pages, or a duplicate id that pushed one out) and more distinct ids than `totalCount` each make the index
    unreadable, nothing is cached, and the next read after `INDEX_FAILURE_RETRY_INTERVAL` scans again. Paging (parameterized over 0, `max-window` - 1,
    `max-window` and 2 × `max-window` containers): the scan makes exactly `max(1, ceil(n / max-window))` calls, so no
    empty trailing page is requested. Over the limit (parameterized: the catalogs' `totalCount` alone exceeds
    `max-container-scan`, or only the sum with the categories' does): the load fails after 1 or 2 `findEntities` calls
    respectively, no second page of any type is requested, and nothing is cached.
  * Query count, in `ContainerQueryCountTest`, with the delegate's `findEntities` and `get` calls counted:
    a list page of 100 offerings spread over 3 categories in 1 catalog (all below `max-window`). The delegate answers
    asynchronously (each call completes after a short delay on another scheduler), so up to `DECISION_CONCURRENCY`
    decisions miss the cache at the same time, which is the case single-flight exists for. Cold: 2 index
    `findEntities`, 4 container `get`s (by the index build, which seeds the nodes the walk needs) and 100 root `get`s
    (one stored node per listed offering) on top of today's count for the same page without containers. Warm: 0
    extra. After a category update through the decorator: 2 + 4 + 100 again, once. The cache is wrapped so its reads are
    counted by key as well: warm, the page reads `CONTAINER_INDEX_STAMP_KEY` once per decision and
    `CONTAINER_INDEX_KEY` not at all; cold and after the update, `CONTAINER_INDEX_KEY` once. Assert exact numbers, and
    repeat the cold run (`@RepeatedTest`) so a race shows up. Step 8 records them in ARCHITECTURE.md.
  * `CompositionCacheTest` (parameterized): a catalog or category id invalidates all, the index included, through
    both `evict` and `entityChanged`; an offering id evicts `<id>` only and keeps the index. Single-flight and
    generation, with loads the test completes by hand (`Sinks.One`): concurrent `index` (and `node`) misses subscribe
    the load once and all get its result; a failing or empty load is not stored and reaches every waiting caller, and
    the next `node` call loads again; a cancelled caller does not cancel the load for the others; a load that completes after an
    `evict` of a catalog id (for `node`, of its own id) is returned to its callers but not stored, and the next call
    starts a new load; an `evict` between the store check and the `put` leaves nothing stored. Interleavings (with a
    cache whose `put` the test also completes by hand): B arriving after A's load emitted but before A's `put`
    finished joins A's entry; B arriving after A's entry was removed reads A's value from the cache; in both the load
    is subscribed once. An `evict` of an
    unrelated offering id, or of an id of an ungoverned type (e.g. a `ProductOrder`), during an index load leaves the
    generation unchanged, and the index is stored; an ungoverned id invalidates nothing. Local copy: a matching stamp
    returns the local copy without reading the index entry; a missing stamp (another process's `invalidateAll`) or a
    different stamp reads or loads again and replaces the local copy; a catalog evict clears the local copy; a store
    skipped by the guard writes neither the index, the stamp nor the local copy. Stamp convergence: with a
    mismatched index and stamp written into the cache (and with no stamp at all), the first `index` call reads
    `CONTAINER_INDEX_KEY` and rewrites the stamp to the index's, and the second call does not read
    `CONTAINER_INDEX_KEY`; a repair whose generation moved writes no stamp. Failure retry (with a test `Clock`): after
    a failed index load, an `index` call within `INDEX_FAILURE_RETRY_INTERVAL` fails without subscribing a load, and
    one after it loads again; a container-type `evict` clears the remembered failure, so the next call loads at once;
    an offering evict does not; an index stored into the cache by another process within the interval is served; a
    failed load whose generation moved during it remembers nothing.
  * Carrier tests for `containedTypes`/`containedLinks` (`CatalogAndCategoryPolicyCarrierTest`, parameterized over
    empty, one and several entries).
  * `PolicyEnforcingEntityRepositoryTest` (parameterized over create/update/delete × catalog/category through the
    decorator): a cached index is gone afterwards.
* Acceptance: an offering without a policy, in a category listed by a catalog whose policy denies the subject, answers
  `404` by id and is absent from `/productOffering` lists. That holds whichever side holds each link, and also when
  the container's list has several entries, or the offering's own `category` list has several, on every storage. So does the category on `/category`. The catalog's
  policy is sent to the PDP with the offering (or category) as `resource`.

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
    `StubPolicyDecisionPoint`), listing categories `preview` and `preview-extra`. `preview` lists `preview-sub` and
    `preview-extra` in its `subCategory` only (neither has a `parentId`). Two offerings without a policy name
    `preview` in their own `category`; the second names `public` there too, a two-id list on the child's side, which
    Orion-LD leaves out of a list's entities (and the public category must not unhide it). A third offering without a policy is listed only in `preview-sub`'s
    `productOffering`, next to the first offering (its own `category` is empty). No preview category has a policy.
    Every container list here holds two ids, the shape Orion-LD's `q` never matches, so the IT proves on every
    storage that the index does not depend on it;
  * a public catalog with no policy, listing category `public` (no policy), with 1 offering whose own policy permits
    the partner and denies the non-partner.
  JSON fixtures go under `src/test/resources/access-policy/` and use the `entity-access-policy-schema.json` key from
  Step 2.
* Assertions:
  * Partner: lists and reads both catalogs, all four categories and all 4 offerings.
  * Non-partner: the preview catalog is absent from `/catalog` and `404` by id. `preview`, `preview-sub` and
    `preview-extra` are absent from `/category` and `404` by id. The 3 preview offerings, including the one linked only from `preview-sub`, are
    absent from `/productOffering` and `404` by id.
  * Non-partner: the public catalog and `public` are listed and readable although no offering in them is visible to
    them (no upward rule). The public offering is absent and `404` by id.
* Eviction, each as its own test with a fresh fixture. Both revoke access, the fail-open direction:
  * PATCH (update path, Step 5's invalidate-all): **as the partner**, read the preview catalog, the three preview
    categories and the 3 preview offerings, so their nodes and the index are cached. PATCH the preview catalog's
    `accessPolicy` to permit only `outsider`. Right after the PATCH returns, the partner gets `404` on the catalog,
    the three categories and the 3 offerings, and none of them is in the partner's lists.
  * Create (Step 4's create notification): **as the partner**, read `public` and the public offering, which are
    visible and now cached. Create a second catalog listing `public` with an `accessPolicy` permitting only
    `outsider`. Right after the create returns, the partner gets `404` on `public`, on the public offering and on the
    second preview offering (also in `public`), and none of them is in the partner's lists, while the public catalog stays visible to them. The non-partner is not used for
    this check: the offering's own policy already hides it from them, so their view would pass without any eviction.
* Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCatalogIT -DskipTests` passes for
  `-Dbroker=orion-ld`, `scorpio` and `postgresql`.

### Step 8: Design docs and context file
* `doc/access-policies/TICKETS.md` AP-14: replace "registered at the PDP / target-id matching" with the carrier-based
  design and the container index, citing the owner's decision. Reverse the note on L772-774: catalog and category
  policies are composed in by the API, and the request still carries no `resource.catalog`. Replace the upward-rule
  bullet, its acceptance criterion and the "parameterized over `derive-catalog-visibility`" test line with "a catalog's
  visibility is its own policy's; a category and an offering inherit from their containers". State that a link counts
  from either side (`category`/`productOffering`, `parentId`/`subCategory`, `Catalog.category`). Record the risk outcome: no TMF620 schema change was needed, because the policy is
  an extension.
* `ARCHITECTURE.md`: close open question 3, rewrite §"3 — on a catalog or category" and the `Catalog`, `Category` row
  of the carrier table, drop the "Upward" bullet of "Derived visibility" and the `derive-catalog-visibility` rows of
  the property table and the sample yaml. Update the composition section (category/catalog links in both directions,
  categories inheriting as roots, depth 8, the container index (unfiltered scan because of `MULTI_ELEMENT_LIST_NEVER_MATCHES`,
  `max-container-scan`, the per-type completeness check against `totalCount` and the stop at that count, one cache
  key plus its stamp key, the stamp repair and the process-local copy, one index fetch per walk, `resolveListed`
  reading a listed root's stored node because of `MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY`, single-flight loads (map first, entry removed after the store), the
  over-limit check on the first pages' counts, the failure retry interval, the stale-store guard (global generation
  for catalog and category writes only, a per-entry mark for others, ungoverned ids ignored)),
  invalidate-all on catalog and category writes from both write paths, create notifications). Add a "cost" paragraph with the Step 5 formula and the counted numbers, and add
  `max-container-scan` to the property table and the sample yaml. The property section states that
  `access-policy.enabled` on an NGSI-LD broker requires `general.countHeader` (and a broker that sends it), and that
  `AccessPolicyCountHeaderGuard` fails the startup without it.
* `DECISIONS.md`: record the decision (policy on the entity, no PDP registration, no upward rule, categories
  inherit, both link directions count) where it currently says target-id matching.
* `USE_CASES.md` UC-3: preconditions (the policy is carried on the catalog as `accessPolicy` with `@schemaLocation`),
  replace the `derive-catalog-visibility` acceptance criterion with "an empty catalog stays visible", drop the open
  point and the flag parameterization; add that the catalog's categories are hidden with it. `POLICY_EXAMPLES.md` "a
  catalog restricted to a named partner": same carrier change, not registered at the PDP, and a precondition that
  membership is any link from either side (an offering listed only in a category's `productOffering` inherits too).
* `AGENTS.md` (deferred to the plan branch: step agents must not edit `AGENTS.md`, so the step-8 PR leaves it
  unchanged and a plan-mode agent applies this bullet): the new carriers and SPI methods (`containedTypes`, `containedLinks`,
  `ContainerIndex` with its stamp and process-local copy, `max-container-scan` and the `totalCount` completeness
  check, `AccessPolicyCountHeaderGuard`, single-flight `CompositionCache` with its generation guard and `INDEX_FAILURE_RETRY_INTERVAL`) in the
  `access-policy/` entry,
  `EntityChangeListener` now firing on create, and `derive-catalog-visibility` being a removed key.
