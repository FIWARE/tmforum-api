# Implementation Plan: TMForum - Access Policies - 13 - Composition walk and policy union

## Overview
AP-11 (`doc/access-policies/TICKETS.md#ap-11`, UC-6): an entity's catalog decision covers the union of its own
policies and those of the entities it is composed of (offering → `ProductSpecification` → `ServiceSpecification`s),
keyed by `odrl:uid`. A new `PolicyResolver` in `access-policy` walks the composition **through the `@StorageAdapter`
delegate**, reports a cross-entity uid collision as an error naming both sources, stops at a depth limit, and caches
each walked node by id. `PolicyEnforcingEntityRepository` switches from `policyCarriers.resolve(entity, CATALOG)` to
the resolver. Lists still pass through until AP-12, so everything here is observable on `get` (read by id).

## Design decisions (apply to every step)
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
- **Unresolvable reference fails closed.** A delegate miss (empty) or a delegate error on a composed read becomes an
  `UnreadablePolicy` naming the referring entity and the reference ("composed entity not found" / "composed entity
  unreadable: <exception>"). This matches the analysis and the `fail-open: false` default: an unknown composition is an
  unknown restriction. A composed type no carrier governs is not read at all (`policyCarriers.isGoverned`).
- **The resolver never errors and never completes empty.** Failures become unreadables, just like
  `PolicyCarrier#resolve`.
- **Walk cache.** It caches one entry per walked node, keyed by the node's id. The value is
  `CompositionNode(List<CarriedPolicy> carried, List<UnreadablePolicy> unreadable, List<ComposedReference> composedOf)`
  holding that node's own carried policies and its direct references, never the whole subtree. Evicting one changed
  id is then exact: a changed `ServiceSpecification` does not leave a stale `ProductSpecification` entry behind. The
  root entity (already loaded by `get`) is never cached. Only a successful read is cached. A miss or a delegate error
  is not, so a transient failure is not pinned for a TTL.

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
  - failures: delegate empty, delegate error, a carrier throwing in `carriedPolicies` or `composedOf`, and an
    ungoverned reference type (not read, no unreadable).
  - A test named `compositionWalkReadsThroughTheDelegateNotTheDecorator`. It builds a real
    `PolicyEnforcingEntityRepository` over the same mock delegate inside an active `ServerRequestContext` with a
    denying decision cache, then asserts that the resolver still returns the child's policies (the child is read via
    the delegate mock, and the decorator's `get` is never involved). Add an ArchUnit rule in
    `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/architecture/` saying that every `EntityRepository`
    constructor parameter of `PolicyResolver` carries `@StorageAdapter`.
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
  - `PolicyEnforcingEntityRepositoryContextTest`: the context still starts and wires `PolicyResolver` with the
    `@StorageAdapter` delegate.
  - `ProductOfferingPolicyCarrierTest`, `ProductSpecificationPolicyCarrierTest`: parameterized `composedOf` cases
    (null ref, single ref, several service specs, null entries skipped).
- Acceptance: `mvn test -pl access-policy,product-shared-models,service-shared-models -am` is green, and the existing
  access-policy ITs in `product-catalog` are still green
  (`mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT' -DskipTests`).

### Step 3: The composition walk cache keyed by entity id, with eviction on write
- `access-policy/.../CompositionNode.java`: the cached value record (see "Design decisions"). It must round-trip
  through the redis `value-serializer` (`io.micronaut.jackson.serialize.JacksonObjectSerializer`). `Class<?>` in
  `ComposedReference` does not round-trip reliably, so the node stores the type **name**, and the resolver maps it back
  through a new `PolicyCarriers` lookup of governed types. An unknown name is treated as ungoverned.
- `access-policy/.../CompositionCache.java` (`@Context`, `@Requires` enabled), modelled on `DecisionCache`:
  `public static final String CACHE_NAME = "policy-compositions"`. It fails at startup with `ConfigurationException`
  when the cache is not configured (same check and message style as `DecisionCache`). It offers a
  `Mono<CompositionNode> node(ComposedReference ref, Mono<CompositionNode> load)` that serves a hit, loads and stores
  on a miss, and stores only nodes that came from a successful read. A cache error counts as a miss. Also
  `void evict(String id)`.
- `PolicyResolver`: read each composed node through `CompositionCache`.
- `PolicyEnforcingEntityRepository`: `updateDomainEntity` and `deleteDomainEntity` evict the id after the delegate
  completes successfully (`then(Mono.fromRunnable(...))` or `doOnSuccess`), so a policy change on a specification
  takes effect in this process at once. Other replicas get it after the TTL, or at once when they share Redis.
- Configuration: add a `policy-compositions` block next to every existing `decisions` block, in every
  `application-in-memory.yaml` and `application-redis.yaml` under `*/src/main/resources` and `*/src/test/resources`
  (`grep -rl "decisions:" --include='application*.yaml' . | grep -v target`, 72 files today, including
  `all-in-one` and `data-migrator` if listed). TTL `expire-after-write: ${access-policy.decision-ttl:60s}`, so a policy
  change and its decision age out together and no new property is added. In-memory gets the same `maximumSize` as
  `decisions`, and redis gets the same `value-serializer` as `decisions`.
- Docs: in `doc/access-policies/ARCHITECTURE.md`, update the Caching table row: key "composed entity id (one node per
  entry)", eviction on write through the decorator, TTL `decision-ttl`.
- Tests:
  - `CompositionCacheTest` (parameterized like `DecisionCacheTest`, using `TestCaches`): hit, miss-then-store,
    unsuccessful read not stored, evict, cache error treated as a miss, missing cache fails construction.
  - `CompositionNodeSerializationTest`, mirroring `CachedDecisionSerializationTest`.
  - `PolicyResolverTest`: a second resolve does not call the delegate again, and after `evict(id)` it does.
  - `PolicyEnforcingEntityRepositoryTest`: update/delete evict the id; a failed write does not evict.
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
  3. **Criterion 4, owner:** the service spec's policy is permitted by the stub for the owner identity
     (`permit(uid, ownerIdentity)` or `permitRelatedParty` over the offering's `relatedParty`). The owner reads the
     offering (`200`), and another identity gets `404`.
  4. **The walk reads through the delegate** (name the test after the bug, e.g.
     `restrictedSpecificationStaysResolvableToTheWalk`). A relatedParty-constrained policy P sits on the product spec,
     and the stub uses `permitRelatedParty(P, role, partyA, identityA)`. The spec's `relatedParty` is party B and the
     offering's is party A. `identityA` reading the spec itself gets `404` (the forwarded spec is B's), but reading the
     offering gets `200` (the forwarded offering is A's, and the inherited P permits it). Had the walk gone through the
     decorator, the spec read would have been denied and the offering would answer `404`.
  5. **Union:** the offering's own permitted policy plus the inherited denied one is `404`. With both permitted it is
     `200`, and the stub saw both uids.
  6. **Eviction:** updating the service spec's policy (through `EntityRepository#updateDomainEntity`) changes the
     offering's outcome on the next read, without waiting for the TTL.
- The depth limit is not reachable with production carriers (the chain is 2 deep, below the limit). It is covered by
  `PolicyResolverTest`, and the IT class Javadoc says so in one line.
- Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyCompositionIT -DskipTests` is green
  on orion-ld (default) and, if time allows, with `-Dbroker=postgresql`. All existing `AccessPolicy*IT` stay green.

### Step 5: Documentation and context
- `doc/access-policies/ARCHITECTURE.md`: in the Components/Policy sources section, describe in a few lines how the
  walk is actually built (`composedOf` SPI, one-pass union via `ScopedPolicyResolution`, `MAX_COMPOSITION_DEPTH`,
  fail-closed on a missing reference, prefix format of composed locations).
- `doc/access-policies/TICKETS.md` AP-11: no scope change. Only note the decision that bundles are not walked.
- `AGENTS.md`: one line under the `access-policy` entry naming `PolicyResolver` (walk over the `@StorageAdapter`
  delegate), `ComposedReference`/`composedOf`, and the `policy-compositions` cache, which must be configured wherever
  `decisions` is.
- Acceptance: the docs match the merged code. `mvn test -pl access-policy -am` is green.
