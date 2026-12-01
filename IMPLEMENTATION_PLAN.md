# Implementation Plan: TMForum - Access Policies - 13 - Composition walk and policy union

## Overview
AP-11 (`doc/access-policies/TICKETS.md#ap-11`, UC-6): an entity's catalog decision covers the union of its own
policies and those of the entities it is composed of (offering → `ProductSpecification` → `ServiceSpecification`s),
keyed by `odrl:uid`. A new `PolicyResolver` in `access-policy` walks the composition **through the `@StorageAdapter`
delegate**, reports a cross-entity uid collision as an error naming both sources, stops at a depth limit, and caches
each walked node by id. `PolicyEnforcingEntityRepository` switches from `policyCarriers.resolve(entity, CATALOG)` to
the resolver. Lists still pass through until AP-12, so everything here is observable on `get` (read by id).

## Design decisions (apply to every step)
- **HARD RULE (wistefan, PR #14): policy evaluation belongs to the ODRL-PAP.** tmforum-api forwards only the
  caller's token (subject) and the entity being read to the PAP, for every policy, own and inherited alike. It never
  evaluates a policy itself, never resolves a `relatedParty` (or anything else) on a policy's behalf, and never adds
  the carrier of an inherited policy to the request. If a policy needs a related party of a composed entity (e.g. the
  `ProductSpecification`'s provider for an offering's read), the PAP resolves it. No step may move evaluation, or
  any part of it, into tmforum-api.
- **No domain types in `access-policy`.** The carrier SPI says what an entity is composed of:
  `PolicyCarrier#composedOf(T)` returns `List<ComposedReference>`, default `List.of()`.
  `ComposedReference(String id, Class<?> type)` is a new public record in `access-policy`.
- **Union by reuse.** The resolver collects the raw `CarriedPolicy` lists of the root entity and every walked node and
  runs **one** `ScopedPolicyResolution.resolve(all, scope)` over them. That method already collapses equal uids, which
  gives a true union (one PDP call per distinct policy), and turns different bodies under one uid into an
  `UnreadablePolicy` with reason `CONFLICTING_UID` and the locations joined. So a collision across levels fails
  closed the same way one inside an entity does today. Locations of *composed* entities are prefixed with the entity
  id (`<id>#<location>`, a named format constant), so the collision names both sources. The root entity's locations
  stay unprefixed, which keeps the existing decision reasons and log lines stable.
- **Equal means canonically equal.** Today the collision check is `Map.equals` on the raw bodies
  (`sharing.stream().map(Reading::raw).distinct()`). With the redis cache a composed node's body has been through
  `JacksonObjectSerializer` while the root's comes fresh from the storage mapping, so a number can come back as a
  different Java type (`Integer`/`Long`/`BigDecimal`) and the same policy would be a false `CONFLICTING_UID`, on the
  redis profile only. The check therefore compares the canonical JSON text `CanonicalJson` already builds for
  `DecisionKey` (key order ignored, list order kept, numbers rendered as JSON). Expose that text as a package-private
  `CanonicalJson.canonicalPolicy(Map)` (which `policyDigest` hashes for `DecisionKey`'s policy part), and also turn
  arrays into lists in `canonicalValue`. Matching `DecisionKey` this way also means a canonically equal cached copy hits the same decision.
  For policy bodies only, `canonicalMap` also **drops map entries whose value is `null`**, at every depth (claims
  and resource maps keep going through `digest`, which keeps them, since a PDP may tell `null` from absent). The redis serializer runs with the
  deployed `jackson.serialization-inclusion: non_null`, which may omit them, while the root's body keeps them
  (PostgreSQL `jsonb` does). JSON-LD treats a `null` value as absent, so the two bodies mean the same policy. Dropping
  them unconditionally, rather than only when a round-trip does, keeps the collision check and `DecisionKey` in
  agreement whatever Jackson does. `null` list elements and empty lists or maps are kept: `non_null` leaves them alone,
  and a list position or an empty value can carry meaning. Like the array change, this changes the digest of a
  policy that holds a `null`, which invalidates its decision-cache keys once.
- **Collision is an error.** For every resulting unreadable whose reason is `CONFLICTING_UID`, the resolver logs once
  at `ERROR` (uid and locations, never the policy body). Make that reason constant package-visible in
  `ScopedPolicyResolution` instead of duplicating the string.
- **Walk through the delegate.** The resolver injects `@StorageAdapter EntityRepository`, never the bare interface.
  Composed reads therefore are not filtered, so a restricted specification cannot hide itself from the resolver.
- **Depth limit.** A named constant `MAX_COMPOSITION_DEPTH = 4` in `PolicyResolver`, not configurable (TICKETS.md:
  "configurable only if a reason appears"). Today's chain uses 2. A reference beyond the limit is **not read**. It
  becomes an `UnreadablePolicy(location = "<referring id>#composedOf <ref id>", uid null, reason "composition deeper
  than 4 levels")`, so it fails closed through `fail-open`.
- **Cycles / diamonds.** A per-walk visited set of ids: an id already walked is skipped, without error. The union is
  idempotent, so two specs sharing one service read it once, and `A → B → A` terminates.
- **A missing composed entity carries no restriction; an unreadable one fails closed.** The design docs say nothing
  about this, so the reasoning is: `EntityReadRepository#get` completes **empty** only when the id is unknown (or its
  type segment does not match), so an empty read is a confirmed absence, and an absent entity carries no policy.
  The resolver logs it once at `WARN` (referring id and reference id) and contributes nothing for it. Failing closed
  here instead would lock everyone out, the owner included, of every spec and offering built on a deleted
  `ServiceSpecification`, even with no policy anywhere in the chain (service-catalog's `DELETE` has no referential
  guard). Because AP-23 gates `PATCH`/`DELETE` with the same read, nobody could repair the dangling reference through
  the API either. A delegate **error** is different: the entity may exist and carry a restriction, so it becomes an
  `UnreadablePolicy` naming the referring entity and the reference ("composed entity unreadable: <exception>") and
  fails closed through `fail-open`. Deleting a restricted specification therefore lifts the restriction it passed on.
  That is the same outcome as removing its policy, and AP-23 gates both writes on the specification itself. A miss is
  not cached (see "Walk cache"), so re-creating the id restores the restriction on the next read. A composed type no
  carrier governs is not read at all (`policyCarriers.isGoverned`).
- **The resolver never errors and never completes empty.** Failures become unreadables, just like
  `PolicyCarrier#resolve`.
- **Walk cache.** It caches one entry per walked node, keyed by the node's id. The value is
  `CompositionNode(List<CarriedPolicy> carried, List<UnreadablePolicy> unreadable, List<Reference> composedOf)`
  with the nested record `CompositionNode.Reference(String id, String typeName)`. It holds that node's own carried
  policies and its direct references, never the whole subtree. The type is stored by **name** because `Class<?>`
  does not round-trip through the redis JSON serializer, so the SPI's `ComposedReference(String id, Class<?> type)`
  is converted on store and mapped back through a `PolicyCarriers` lookup of governed types on read. An unknown name
  is treated as ungoverned. Evicting one changed
  id is then exact: a changed `ServiceSpecification` does not leave a stale `ProductSpecification` entry behind. The
  root entity (already loaded by `get`) is never cached. Only a successful read is cached. A miss or a delegate error
  is not, so a transient failure is not pinned for a TTL, and a re-created id is seen at once.
- **Eviction is immediate only where the write passes through.** The decorator evicts on `update`/`delete`, but only
  in the process that performs the write. In the split per-module deployment a `ServiceSpecification` is written
  through `service-catalog`, never through product-catalog's decorator, so product-catalog's node for it stays stale
  for up to `decision-ttl`. Eviction is immediate only in `all-in-one`, or when the modules share one Redis (same cache
  name, same key). The TTL is the bound everywhere else.

## Steps

### Step 1: Composition SPI and `PolicyResolver` with `PolicyResolverTest`
Pure `access-policy` work. Nothing is wired into the decorator yet, so behaviour is unchanged.

- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/ComposedReference.java`: the public record
  `(String id, Class<?> type)`, with a one-line Javadoc.
- `PolicyCarrier.java`: add `default List<ComposedReference> composedOf(T entity) { return List.of(); }` and document
  that it lists direct references only and must not read storage.
- `PolicyCarriers.java`: add a package-private accessor that returns the raw view for one entity: carried policies,
  unreadables (null list, carrier exception, or ambiguous carriers, with the same reasons `PolicyCarrier#resolve` and
  `resolve(Object, …)` produce today) and `composedOf`. A failing `composedOf` becomes an unreadable too. Extract the
  shared failure handling instead of duplicating it. `PolicyCarrier#resolve` stays as it is for existing callers.
- `PolicyResolver.java` (`@Singleton`, `@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`,
  `@Slf4j`): constructor `(@StorageAdapter EntityRepository delegate, PolicyCarriers policyCarriers)`. Public method
  `Mono<ResolvedPolicies> resolve(Object entity, URI id, PolicyScope scope)`. It returns `ResolvedPolicies.NONE` for
  a null or ungoverned entity. Otherwise it walks `composedOf` sequentially (`concatMap`, so a plain `HashSet` visited
  set is safe), reading each governed reference with `delegate.get(URI.create(ref.id()), ref.type())`. It then applies
  the union, prefixing, collision logging, depth limit and unreadable rules from "Design decisions". The final value is
  `ScopedPolicyResolution.resolve(allCarried, scope)` with the walk's unreadables appended (keep carried order: root
  first, then depth-first in reference order).
- `ScopedPolicyResolution`: compare the bodies sharing a uid by `CanonicalJson.canonicalPolicy` (see "Design
  decisions"). `ScopedPolicyResolutionTest` gets parameterized cases where one body under one uid differs only in Java
  number type (`Integer` vs `Long` vs `BigDecimal`) or list vs array and collapses to one policy, while a different
  value still gives `CONFLICTING_UID`. Further cases: a body with a `null`-valued key (top level and nested) equals the
  same body without that key; an empty list or map is **not** equal to an absent key, and a `null` list element is not
  equal to a missing one (both still `CONFLICTING_UID`). `DecisionKeyTest` (the only `CanonicalJson` coverage) stays
  green and gains the matching cases: a `null`-valued entry and its absence give the same key.
- `ResolvedPolicies`: add a package-private helper for appending unreadables, if that is cleaner than building the
  record twice.
- Tests in `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PolicyResolverTest.java`. Use test-only
  carriers over a small test record (e.g. `Node(String id, List<Object> policies, List<ComposedReference> children)`)
  and a Mockito `EntityRepository` delegate. Reuse a policy builder from `ScopedPolicyResolutionTest`, or extract it.
  Parameterized (`@MethodSource`, or `@ParameterizedClass` where it reads better) over:
  - composition shapes: no references; own policy only; inherited only (nothing on the root, still non-empty, which is
    the "nothing authored on it" case); own + inherited union; diamond (shared child read once, `verify(delegate,
    times(1))`); cycle `A → B → A` terminates; same uid with an equal body on two levels collapses to one policy.
  - collisions: different bodies under one uid on root vs child and on two siblings. Each gives one `UnreadablePolicy`
    whose location contains **both** sources (root location and `<childId>#…`), reason `CONFLICTING_UID`, and one
    `ERROR` log (capture it with logback `ListAppender`, as `PolicyEnforcingEntityRepositoryTest` does).
  - depth: a chain of exactly `MAX_COMPOSITION_DEPTH` resolves fully. A chain of `MAX_COMPOSITION_DEPTH + 1` yields the
    depth unreadable, and `delegate.get` is **never** called for the over-limit id.
  - failures: delegate error (one unreadable naming both ids), a carrier throwing in `carriedPolicies` or
    `composedOf`, and an ungoverned reference type (not read, no unreadable).
  - missing reference: delegate empty for a composed id gives **no** unreadable, keeps the root's and siblings'
    policies, and logs one `WARN` naming the referring and the missing id. Pinned on purpose (see "Design decisions").
  - The delegate-vs-decorator guard is a wiring property, so a unit test that hands the resolver its delegate cannot
    catch it. It lives on a running context in step 2. Here, only add an ArchUnit rule in
    `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/architecture/` saying that every `EntityRepository`
    constructor parameter of `PolicyResolver` carries `@StorageAdapter`. Give `PolicyResolver` a package-private
    `getDelegate()`, mirroring `PolicyEnforcingEntityRepository#getDelegate()`, for step 2's identity assertion.
- Acceptance: `mvn test -pl access-policy -am` is green. No production behaviour changes yet.

### Step 2: Wire the resolver into the decorator and declare the composition in the carriers
- `PolicyEnforcingEntityRepository.java`: inject `PolicyResolver`. `decide(...)` gets
  `policyResolver.resolve(entity, id, PolicyScope.CATALOG)` and `flatMap`s the existing logic, unchanged otherwise
  (empty → default decision; unreadables first; `takeUntil` first denial). `PolicyCarriers` stays injected for
  `isGoverned`. Update the class Javadoc: own **and** composed policies, and the walk reads the delegate.
- `product-shared-models/.../ProductOfferingPolicyCarrier.java`: `composedOf` returns the `productSpecification`
  reference (`ProductSpecification.class`, id from `RefEntity#getId()`), or nothing when it is null.
- `product-shared-models/.../ProductSpecificationPolicyCarrier.java`: `composedOf` returns each non-null
  `serviceSpecification` entry (`ServiceSpecification.class`). `bundledProductSpecification`/`bundledProductOffering`
  are **not** walked; AP-11 scopes the chain to offering → spec → service specs. Say so in the class Javadoc in one line.
- `ServiceSpecificationPolicyCarrier` keeps the default (a leaf).
- Tests:
  - `PolicyEnforcingEntityRepositoryTest`: build with a real `PolicyResolver` over the mock delegate. Add parameterized
    cases: an entity with no own policy but a restricted composed entity is denied; an entity whose composed entity
    is permitted is admitted; a uid collision gives an unreadable decision (denied with `fail-open: false`, admitted
    with `true`). The existing cases must stay green unchanged, since the root locations are unprefixed.
  - `PolicyEnforcingEntityRepositoryContextTest`: add `compositionWalkReadsThroughTheDelegateNotTheDecorator`, run on
    the real context with the feature on. Extend `StubAdapter` so that `get` returns governed test nodes (root → child)
    by id. Register a gated test `PolicyCarrier` for the node type (same `STUB_ADAPTER_PROPERTY` gate) where the child
    carries a policy P. Make the decorator deny the child by putting a denying decision for P into the context's
    `decisions` cache (or a stub PDP that denies everything). Then resolve the context's `PolicyResolver` bean for
    the root inside a `ServerRequestContext` holding a subject, and assert that P comes back. Through the decorator,
    the child read would be empty and P would be missing. This test is **the** regression guard for the wiring, so
    pin two things that make a misrouted read observable: subscribe (`block()`) inside the
    `ServerRequestContext.with(...)` scope, and have `StubAdapter#get` emit synchronously (`Mono.just`, no
    `subscribeOn`/delay). The decorator reads `ServerRequestContext.currentRequest()` when its `get` runs, so only a
    same-thread emission lets a misrouted `decorator.get(child)` see the request and filter. Also assert
    `assertSame(context.getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class)),
    resolver.getDelegate())` and `assertNotSame(context.getBean(EntityRepository.class), resolver.getDelegate())`.
  - `ProductOfferingPolicyCarrierTest`, `ProductSpecificationPolicyCarrierTest`: parameterized `composedOf` cases
    (null ref, single ref, several service specs, null entries skipped).
- Acceptance: `mvn test -pl access-policy,product-shared-models,service-shared-models -am` is green, and the existing
  access-policy ITs in `product-catalog` are still green
  (`mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT' -DskipTests`).

### Step 3: The composition walk cache keyed by entity id, with eviction on write
- `access-policy/.../CompositionNode.java`: the cached value record with its nested `Reference(String id, String
  typeName)`, exactly as in "Design decisions". It must round-trip through the redis `value-serializer`
  (`io.micronaut.jackson.serialize.JacksonObjectSerializer`). Add the `PolicyCarriers` lookup from type name to
  governed class here.
- `access-policy/.../CompositionCache.java` (`@Context`, `@Requires` enabled), modelled on `DecisionCache`:
  `public static final String CACHE_NAME = "policy-compositions"`. It fails at startup with `ConfigurationException`
  when the cache is not configured (same check and message style as `DecisionCache`). It offers a
  `Mono<CompositionNode> node(ComposedReference ref, Mono<CompositionNode> load)` that serves a hit, loads and stores
  on a miss, and stores only nodes that came from a successful read. A cache error counts as a miss. Also
  `Mono<Void> evict(String id)` over `Mono.defer(() -> Mono.fromFuture(cache.invalidate(id)))`, so the returned
  `Mono` completes only once the invalidation has (on Redis that is the round-trip, so the next read cannot see the old
  node). Eviction is best-effort like every `DecisionCache` access: a thrown or failed invalidation is logged at `WARN`
  (cache name and id) and completes empty, never errors. The TTL still bounds the stale node.
- `PolicyResolver`: read each composed node through `CompositionCache`.
- `PolicyEnforcingEntityRepository`: `updateDomainEntity` and `deleteDomainEntity` return
  `delegate.xxxDomainEntity(...).then(compositionCache.evict(id))` (`id.toString()` for the `URI`). `then` subscribes
  the eviction only after the write completed successfully, and waits for it, so a policy change on a specification
  takes effect in this process at once. Because `evict` never errors, a write that the delegate committed is never
  reported as failed (no 500 on a successful `PATCH`, no 404 on a retried `DELETE`). This covers `all-in-one` and a shared Redis only. In the split deployment a
  `ServiceSpecification` change goes through `service-catalog`, so product-catalog's in-memory node stays stale for
  up to `decision-ttl` (see "Design decisions"). Say so in the eviction code comment.
- Configuration: add a `policy-compositions` block next to every existing `decisions` block, in every
  `application-in-memory.yaml` and `application-redis.yaml` under `*/src/main/resources` and `*/src/test/resources`
  (`grep -rl "decisions:" --include='application*.yaml' . | grep -v target`, 72 files today, including
  `all-in-one` and `data-migrator` if listed). TTL `expire-after-write: ${access-policy.decision-ttl:60s}`, so a policy
  change and its decision age out together and no new property is added. In-memory gets the same `maximumSize` as
  `decisions`, and redis gets the same `value-serializer` as `decisions`.
- `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/TestCaches.java`: `CompositionCache` is `@Context`
  and fails startup without its cache, and the programmatic contexts of `access-policy`'s own tests are not reached
  by the YAML sweep. Replace `DECISIONS` with one map holding both caches (e.g. `ENABLED_CACHES`, same
  `maximum-size` for `policy-compositions`) and switch every user to it: `PolicyEnforcingEntityRepositoryContextTest`,
  `SubjectResolutionFilterContextTest`, `PolicyDecisionPointHttpTest`, `HttpJwkSetProviderHttpTest`,
  `PolicyCarriersTest`, `AccessPolicyPropertiesTest`, `DecisionCacheTest` (and every context `GateProbes` builds).
  Update its class Javadoc to name both caches. Contexts in other modules read YAML only, so the sweep covers them.
- Docs: in `doc/access-policies/ARCHITECTURE.md`, replace the Caching table row. Its current text ("an entity write
  passes through the same process, so a direct eviction is available") is only true for `all-in-one`. New row: key
  "composed entity id (one node per entry)". Invalidation: "TTL `decision-ttl`; evicted at once by a write through
  the same process (`all-in-one`) or a shared Redis. In the split deployment a `ServiceSpecification` written through
  `service-catalog` stays stale in product-catalog for up to the TTL."
- Tests:
  - `CompositionCacheTest` (parameterized like `DecisionCacheTest`, using `TestCaches`): hit, miss-then-store,
    unsuccessful read not stored, evict, cache error treated as a miss, missing cache fails construction.
  - `CompositionNodeSerializationTest`, mirroring `CachedDecisionSerializationTest`. Its fixture policy carries an
    integer, a long, a decimal, a boolean, a nested list and a nested map (e.g. in a `rightOperand` and a refinement),
    plus a `null`-valued key (top level and nested), an empty list and an empty map. The serializer is built with
    `DEPLOYED_JACKSON_CONFIGURATION` (`non_null`), as in `CachedDecisionSerializationTest`. Do not assert whether the
    `null` key survives (that is Jackson's choice); assert that the empty list and map do, since dropping those would
    change the canonical text. Assert that every round-tripped `CarriedPolicy.value()` is canonically equal to the original (see step 1), and
    that `ScopedPolicyResolution.resolve` over the original (as the root's) plus the round-tripped copy (as a composed
    node's) gives one policy and no `CONFLICTING_UID` unreadable. That is the redis-only false collision this guards.
  - `PolicyResolverTest`: a second resolve does not call the delegate again, and after `evict(id)` it does.
  - `CompositionCacheTest` also: `evict` completes only after the invalidation future does (an uncompleted future
    keeps the `Mono` pending), and an invalidation that throws or whose future fails completes empty with one `WARN`.
  - `PolicyEnforcingEntityRepositoryTest`, parameterized over update and delete: the id is evicted after a successful
    write; a failed write does not evict and keeps its error; a failing eviction does not fail the write (the call
    completes, the delegate was called once).
- Acceptance: unit tests green. A product-catalog IT on both caches still boots
  (`-Dcache=in-memory` and `-Dcache=redis`).

### Step 4: `AccessPolicyCompositionIT` in product-catalog
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyCompositionIT.java`, built like
  `AccessPolicyOwnerExemptionIT`: `@MicronautTest(packages = {"org.fiware.tmforum.productcatalog"},
  contextBuilder = FirstMatchConfigContextBuilder.class)`, `@Property(enabled = true)`, `TestPropertyProvider` with
  `StubPolicyDecisionPoint` and `AccessPolicyTestSupport` tokens. It runs on every storage backend. Seed the
  `ServiceSpecification` (and any other entity the product-catalog API does not serve) through the injected
  `EntityRepository` (the decorator passes writes through), using an `authorizationPolicy` characteristic. Reuse or
  extend `src/test/resources/access-policy/uc6-policy.json`. Clear the `decisions` and `policy-compositions` caches
  and reset the stub in `@BeforeEach`.
- Cases (assert on `GET /productOffering/{id}` / `GET /productSpecification/{id}`, since lists are AP-12):
  1. **UC-6 / criterion 1:** a restricted service spec, a product spec referencing it, and an offering on it, with
     nothing authored on the spec or offering. A non-qualifying identity gets `404` and a qualifying one gets `200`.
     Then a **new** spec + offering composed of the same service, created after the first reads, is hidden on its
     first read.
  2. **Criterion 2, uid collision:** the offering's own `accessPolicy` and the service spec's policy share one
     `odrl:uid` with different bodies. The read is `404` (fail closed), the stub receives no request for that uid, and
     one `ERROR` line names both sources (offering term location and `<serviceSpecId>#…`), captured with logback
     `ListAppender` as `AccessPolicyWriteDenialIT` does.
  3. **Criterion 4, owner: the PAP's responsibility (hard rule above).** tmforum-api forwards the token and the
     offering for the inherited policy, as for any other. Admitting the spec's owner to the spec's offerings means
     resolving the spec's `relatedParty` from the offering, and that is the PAP's job, not tmforum-api's. There is no
     owner case in this IT: the stub PDP does not resolve related parties, so any assertion on B's offering read would
     test the stub, not tmforum-api. Case 4 pins what tmforum-api owns: the inherited policy reaches the PDP with
     the offering as the forwarded entity.
  4. **A restricted spec still passes its policy on** (e.g.
     `restrictedSpecificationStaysResolvableToTheWalk`). A relatedParty-constrained policy P sits on the product spec,
     whose `relatedParty` is party B, and the stub uses `permitRelatedParty(P, role, partyB, identityB)`. A
     `ProductOffering` has no `relatedParty`, so the stub's `permitEntity(P, offeringId, identityA)` (added to the
     access-policy test-jar) stands in for "the offering is A's". `identityA` reading the spec itself gets `404`, but
     reading the offering gets `200` (the inherited P is evaluated against the offering), and `identityB` reads the spec.
     Since the default decision admits a read with no policy, the `200` alone would also pass if the walk lost P, so
     the case also asserts the stub's `forwardedEntityIds(P, identityA)` holds the offering's id and not the spec's.
     What `identityB` reads on the offering depends on the PAP resolving the spec's related party (case 3) and is
     not asserted.
     This is a behaviour check
     (the inherited P is evaluated against the offering), **not** the wiring guard: the resolver runs on whatever
     thread the delegate emits on, where a misrouted decorator read usually sees no request and passes through, so
     this IT cannot reliably catch a walk through the decorator. The regression guard is step 2's
     `compositionWalkReadsThroughTheDelegateNotTheDecorator`.
  5. **Union:** the offering's own permitted policy plus the inherited denied one is `404`. With both permitted it is
     `200`, and the stub saw both uids.
  6. **Eviction:** updating the service spec's policy (through `EntityRepository#updateDomainEntity`) changes the
     offering's outcome on the next read, without waiting for the TTL. This writes through product-catalog's own
     decorator, so it exercises the same-process (`all-in-one`) path only. The test Javadoc says so in one line.
     The TMForum API path is covered too: an HTTP `PATCH` adding a policy to, or `DELETE` of a policy-carrying,
     product spec changes the offering's next read (parameterized over both), through the `EntityChangeListener`
     eviction step 3's review added.
  7. **Dangling reference** (`deletedServiceSpecificationLeavesNoLockout`): the product spec references a
     `ServiceSpecification` that is then deleted through `EntityRepository#deleteDomainEntity`, and nothing else in
     the chain carries a policy. With `fail-open: false`, both the owner and another identity get `200` on the
     offering, and the stub receives no request.
- The depth limit is not reachable with production carriers (the chain is 2 deep, below the limit). It is covered by
  `PolicyResolverTest`, and the IT class Javadoc says so in one line.
- Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCompositionIT -DskipTests` is green
  on orion-ld (default) and, if time allows, with `-Dbroker=postgresql`. All existing `AccessPolicy*IT` stay green.

### Step 5: Documentation and context
- `doc/access-policies/ARCHITECTURE.md`: in the Components/Policy sources section, describe in a few lines how the
  walk is actually built (`composedOf` SPI, one-pass union via `ScopedPolicyResolution`, `MAX_COMPOSITION_DEPTH`,
  prefix format of composed locations). Add a short paragraph to "Defaults and failure modes" on composed reads: a
  missing composed entity carries no restriction (WARN), and an unreadable one fails closed. Give the lockout
  reasoning from "Design decisions" in two sentences.
- `doc/access-policies/USE_CASES.md` UC-6: change the integration-test line so `AccessPolicyCompositionIT` covers the
  uid-collision case, and say that the depth limit is covered by `PolicyResolverTest`, because production carriers
  cannot build a chain deep enough to reach it.
- `doc/access-policies/TICKETS.md` AP-11: no scope change. Note the decision that bundles are not walked, and under
  criterion 4 that an inherited policy is forwarded with the entity being read (the offering), so admitting a spec's
  owner to its offerings is the PAP's job (the hard rule in "Design decisions"; ARCHITECTURE.md's "The API forwards,
  the PAP decides"). ARCHITECTURE.md's PDP contract section gets one line saying the same for composed policies.
- `AGENTS.md`: one line under the `access-policy` entry naming `PolicyResolver` (walk over the `@StorageAdapter`
  delegate), `ComposedReference`/`composedOf`, and the `policy-compositions` cache, which must be configured wherever
  `decisions` is. **Deferred to plan mode:** step agents may not edit `AGENTS.md`, so this line goes in on the plan
  branch (see the step-5 `[plan-update]` comment).
- Acceptance: the docs match the merged code. `mvn test -pl access-policy -am` is green.
