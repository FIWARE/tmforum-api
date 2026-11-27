# Implementation Plan: TMForum - Access Policies - 09 - The decorator, get only

## Overview
Add `PolicyEnforcingEntityRepository` to `access-policy`, a decorator of the `storage-api` `EntityRepository`. With `access-policy.enabled=true` it checks every `get` of a governed entity at scope `catalog`. On denial it returns `Mono.empty()`, so the existing controller `switchIfEmpty` answers the standard `404`. Lists and writes pass through unchanged. This is AP-08 in `doc/access-policies/TICKETS.md`, including correction D5. The DELETE hole (D6) is pinned by a test, not fixed.

**Prerequisite:** the work branch needs ticket 186 (the `PolicyCarrier` SPI: `PolicyCarriers`, `PolicyScope`, `ResolvedPolicies`, `UnreadablePolicy`, and the carriers in `product-shared-models`/`service-shared-models`). On 2026-11-27 it existed only on `origin/ticket-186/work`, and `access-policy` was still at ticket 185. Step 1 begins by checking for it (see there).

## Design decisions (apply to all steps)
- **Wiring:** `@Singleton @Primary @Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`. The constructor takes `@StorageAdapter EntityRepository delegate`, `PolicyCarriers`, `DecisionCache` (not `PolicyDecisionPoint` directly: the cache from AP-06 is the entry point and never errors) and `AccessPolicyProperties`. This follows the ticket-180 convention in `AGENTS.md`. Never name an adapter class. Never inject an unqualified `EntityRepository`. Mirror `storage-postgresql/src/test/java/org/fiware/tmforum/decoration/RecordingEntityRepositoryDecorator.java`.
- **Decision flow for `get(id, entityClass)`**, in this order:
  1. **Read the subject eagerly, when `get` is called (not inside `Mono.defer`).** The controller calls `get` on the request thread, where `ServerRequestContext.currentRequest()` is populated.
  2. **No current request** (data-migrator, notification handling, outbox, any off-request caller): delegate unchanged. These are infrastructure reads and must stay unfiltered. Document this in the class Javadoc.
  3. **A request with no subject attribute** (the filter did not run): treat it as `Subject.ANONYMOUS` (fail-safe). Never skip the check in this case. Use `ServerRequestContext.currentRequest()` together with `SubjectResolutionFilter.subjectOf(request)`, not `SubjectResolutionFilter.current()`, which cannot tell "no request" apart from "no subject".
  4. **`!policyCarriers.isGoverned(entityClass)`:** delegate unchanged. This is checked before reading, and nothing is resolved.
  5. **Delegate `get`, then resolve:** call `delegate.get(id, entityClass)` eagerly, in the body of `get` and outside any `Mono.defer`/`fromCallable`, and chain only the resolve and decide steps onto the `Mono` it returns. This keeps the port contract (`EntityReadRepository.get` throws `IllegalArgumentException` *synchronously* for a class the backend cannot persist) identical on the governed and ungoverned paths. Then `policyCarriers.resolve(entity, PolicyScope.CATALOG)`. A delegate result that is already empty stays empty and causes no PDP call.
  6. **`ResolvedPolicies.isEmpty()`:** apply `default-decision`. `ALLOW` returns the entity, `DENY` returns empty. Neither makes a PDP call (UC-8).
  7. **Otherwise every policy must permit (conjunction).** Each `policies()` entry goes through `decisionCache.decide(uid, policy, PolicyScope.CATALOG.value(), ACTION_READ, resource, subject)`. Each `unreadable()` entry becomes `UnreadablePolicy.decision(properties.isFailOpen())` and is never skipped. Combine with `Flux.concat(...).all(AccessDecision::permitted)`, which short-circuits on the first deny. Return the entity on permit and `Mono.empty()` on deny.
- **`ValidationRequest.Resource`:**
  - `type` is the `<type>` segment of the NGSI-LD id `urn:ngsi-ld:<type>:<id>`. It is backend-neutral and needs no dependency on `common`, which the `below-common` enforcer rule forbids. If the id does not have that shape, fall back to `entityClass.getSimpleName()`.
  - `id` is the id string. `catalog`, `category` and `relatedParty` stay `null`. AP-09 and AP-14 fill them.
  - Define `"read"` as a named constant.
- **Anonymous callers** are evaluated like any other subject in this ticket. The `bypass-unauthenticated`, `anonymous-decision`, `owner-exempt` and `mode` switches are AP-09. Do not read them here.
- **The write path reads the store unfiltered (broker backends).** `DirectEntityEventPublisher` (common, `notEnv = postgresql`) injects an unqualified `EntityRepository`, which with the feature on becomes this decorator. Its `updateWithEvent` reads the old state, writes, then reads the new state and fires the update event from that. If the new state is denied to the caller (a PATCH that adds or changes a `productOfferingTerm` policy, UC-7, with no owner exemption before AP-09), the write lands, the post-write read comes back empty, no event fires, and `patch` answers `404` for a write that succeeded. Whether it triggers also depends on whether `ServerRequestContext` is still set on the thread running that `flatMap`. Fix (Step 1): `DirectEntityEventPublisher` injects `@StorageAdapter EntityRepository`. Its reads are infrastructure reads, the same way `OutboxEntityEventPublisher` uses its adapter directly on PostgreSQL, and it names no adapter class, so ArchUnit stays green. The caller is still gated, because `AbstractApiController#patch` does its own `repository.get` through the decorator before calling `updateWithEvent`.
- **Delegate unchanged:** `findEntities` (both overloads), `findEntitiesPolymorphic`, and all write methods of `EntityWriteRepository`. Do **not** implement `EntityEventPublisher` (D5).
- **No `block()`** anywhere. Use named constants, no magic strings. Javadoc is short (sparse density, tabs, as in the other `access-policy` classes).

## Steps

### Step 1: `PolicyEnforcingEntityRepository` with unit tests and the D5 exemption
**First:** check that `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyCarriers.java` exists on the work branch. If it is missing, run `git fetch origin` and look for it on `origin/access-policy`. If 186 has been merged there, merge `origin/access-policy` into the step branch. If it has not been merged, write `completion-status.json` with status `blocked` and the reason "ticket 186 (PolicyCarrier SPI) not merged into access-policy". Do not copy 186's code.

Files:
- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingEntityRepository.java` (new). Implement the flow in *Design decisions*. The class Javadoc states three things: off-request reads pass through, a denial is an empty `Mono` so the 404 matches a genuine miss, and lists and writes pass through until AP-12 and AP-23.
- `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingEntityRepositoryTest.java` (new). JUnit 5 with Mockito: mock the delegate, `PolicyCarriers`, `DecisionCache` and properties. Set the current request through `ServerRequestContext.with(request, ...)`. Use `StepVerifier` (add `reactor-test` with test scope to `access-policy/pom.xml` if it is not already on the classpath). The cases, parameterized wherever they differ only in data:
  - no request: delegate result returned, no `PolicyCarriers` or `DecisionCache` interaction
  - delegate throws `IllegalArgumentException` from `get` on a governed type, with a request present: the decorator rethrows it synchronously (`assertThrows` around the `get` call itself, before any subscription)
  - ungoverned type: delegated, and `resolve` is never called
  - delegate empty: empty, no decision
  - no policies × `default-decision` `ALLOW`/`DENY`: entity or empty, zero `decide` calls
  - single policy, permit and deny
  - two policies with the first denying: empty, and the second is never asked
  - unreadable-only × `fail-open` true/false: an unreadable-only result is not treated as empty
  - request without a subject attribute: `decide` receives `Subject.ANONYMOUS`
  - the subject from the request attribute is passed to `decide` with scope `catalog` and action `read`
  - resource type taken from the id segment, plus the fallback
  - `findEntities`/`findEntitiesPolymorphic`/`createDomainEntity`/`updateDomainEntity`/`deleteDomainEntity` delegate their arguments and results unchanged, with no policy interaction (parameterized)
- `common/src/main/java/org/fiware/tmforum/common/notification/DirectEntityEventPublisher.java`: inject the repository as `@StorageAdapter EntityRepository` (see *Design decisions*). There is no `lombok.config`, so `@RequiredArgsConstructor` would drop a field qualifier. Replace it with an explicit constructor that carries `@StorageAdapter` on the parameter. Extend the class Javadoc by one line: it reads through the adapter because its reads are infrastructure reads, and the controller has already done the gated read.
- `common/src/test/java/org/fiware/tmforum/common/notification/DirectEntityEventPublisherTest.java`: keep it compiling against the new constructor.
- `common/src/test/java/org/fiware/tmforum/common/notification/DirectEntityEventPublisherWiringTest.java` (new) plus a test-only `PublisherWiringProbes.java` beside it. This is a context-level check that the publisher's reads hit the `@StorageAdapter` bean and not the `@Primary` one. Recipe:
  - Both probe beans are gated by a test-only property (`PublisherWiringProbes.PROBE_PROPERTY = "publisher-wiring-probe.enabled"`, `@Requires(property = PROBE_PROPERTY, value = "true")`), the way `GateProbes.CASE_PROBE_PROPERTY` gates them in access-policy. Without the gate, `common`'s test beans would join every other context started there (`NotificationWiringTest`, `StorageBoundaryTest`, ...), and an ungated `@Primary EntityRepository` would change their wiring.
  - Stub adapter: `@Singleton @StorageAdapter @Replaces(NgsiLdEntityRepository.class)`, a recording `EntityRepository` (`get` returns a fixed entity, writes return `Mono.empty()`, `findEntities` returns `Flux.empty()`). The `@Replaces` is required: in the broker environment, where `DirectEntityEventPublisher` lives (`notEnv = postgresql`), `NgsiLdEntityRepository` is also a `@StorageAdapter EntityRepository` on `common`'s classpath, so the qualified lookup would otherwise throw `NonUniqueBeanException`. `@Replaces` is fine in a test bean: `ControllerStorageBoundaryTest` imports with `DO_NOT_INCLUDE_TESTS`, and the no-`@Replaces` rule is for decorators.
  - Stub decorator: `@Singleton @Primary`, constructor-injects `@StorageAdapter EntityRepository`, records its own `get` calls and delegates everything.
  - Test: `ApplicationContext.run(Map.of(PROBE_PROPERTY, "true"))` (default broker environment). Assert `context.getBean(EntityRepository.class)` is the decorator. Call `updateWithEvent` on `context.getBean(DirectEntityEventPublisher.class)` and block in the test only. Assert that the adapter returned by `context.getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class))` recorded both `get` calls and the decorator recorded none. Count only `get`: the real `TMForumEventHandler` may still call `findEntities` through the `@Primary` bean.
- `doc/access-policies/TICKETS.md` (AP-23): `updateWithEvent` no longer reads through the decorator, so replace the "quieter version of the same shape" paragraph and its in-scope bullet ("A test that `updateWithEvent` cannot write with an empty old state for a denied entity") with one sentence: the publisher reads through `@StorageAdapter` since AP-08, so the write gate must live in the controller or the decorator's write methods, not in the publisher's reads.
- `all-in-one/src/test/java/org/fiware/tmforum/architecture/ControllerStorageBoundaryTest.java`: exempt `PolicyEnforcingEntityRepository` from the eventless-write rule by its fully qualified name (`.and().doNotHaveFullyQualifiedName(PolicyEnforcingEntityRepository.class.getName())` or equivalent). Add a one-line *why* comment: it writes nothing of its own and fires no events.
- `doc/access-policies/ARCHITECTURE.md` (`PolicyEnforcingEntityRepository` section): add a short paragraph on how the subject is reached and on the no-request pass-through.

Acceptance:
- `mvn test -pl access-policy` is green, and `mvn test -pl common -Dtest='DirectEntityEventPublisher*'` is green.
- `mvn test -pl all-in-one -Dtest=ControllerStorageBoundaryTest` is green, and so are `mvn test -pl common` (`StorageBoundaryTest`) and the `access-policy` `DomainBoundaryTest`.
- `grep -n "block()" access-policy/src/main` returns nothing.

### Step 2: Wiring is asserted on the context, with the feature off and on
Files:
- `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/PolicyEnforcingEntityRepositoryContextTest.java` (new). Follow `SubjectResolutionFilterContextTest`/`GateProbes`. Use `ApplicationContext.run(...)` parameterized over `access-policy.enabled` (`false`/`true`), with a test-only `@Singleton @StorageAdapter EntityRepository` stub bean and the minimum properties the enabled beans need (`jwt.jwks-uri`, `jwt.issuer`, `pdp.url`, the `decisions` cache).
  - Off: no bean definition from package `org.fiware.tmforum.accesspolicy` (test classes excluded) exists, and `getBean(EntityRepository.class)` is the same instance as `getBean(EntityRepository.class, Qualifiers.byStereotype(StorageAdapter.class))`.
  - On: `getBean(EntityRepository.class)` is a `PolicyEnforcingEntityRepository`, and the `@StorageAdapter` lookup still returns the stub.
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyWiringIT.java` (new). Run the same two assertions against the real module context. This runs on every backend (orion-ld, scorpio, postgresql), so do not tag it `BrokerOnly`. With the feature off, the injected `EntityRepository` is the `@StorageAdapter` bean. With it on, it is the decorator, and the decorator's delegate is the `@StorageAdapter` bean. Compare against the qualifier lookup, never against an adapter class (ArchUnit). The JWKS and PDP URLs only have to be syntactically valid, because nothing calls them.

Acceptance:
- Both tests are green.
- `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyWiringIT -DskipTests` passes with the default broker, and with `-Dbroker=postgresql`.

### Step 3: `AccessPolicyProductOfferingIT`, the `get` half of UC-1
Files:
- `product-catalog/pom.xml`: add `org.fiware.tmforum:access-policy` `test-jar` with `test` scope, for `StubPolicyDecisionPoint`.
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyTestSupport.java` (new, test helper). Extract the JWKS server and token minting from `AccessPolicySubjectResolutionIT`, and add starting a `StubPolicyDecisionPoint` and the `access-policy.*` properties (`jwt.*`, `pdp.url`). Switch `AccessPolicySubjectResolutionIT` over only if the change is mechanical.
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyProductOfferingIT.java` (new). Extends `AbstractApiIT`, implements `TestPropertyProvider`, `@Property(name = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")`. It creates an offering carrying the UC-1 policy from `src/test/resources/access-policy/uc1-product-offering-term.json` (term with `@schemaLocation`). The stub permits subject A for the policy uid and denies subject B. Cases:
  - A: `GET /productOffering/{id}` returns `200` with the offering.
  - **B: identical 404.** Capture B's `GET /{id}` response (status, headers minus `Date`, raw body). Then delete the entity **through the API** (`DELETE /productOffering/{id}`; it is not gated in this ticket, so any token works). Do not use `NgsiLdTestEntityCleaner` or a raw `EntitiesApiClient.removeEntityById`: neither invalidates the `entities` cache (`expire-after-write: 2s` in the test profiles), so the second GET could be served from the cache and denied again, comparing a deny with a deny. The API delete is `@CacheInvalidate`d and works on every backend, including postgresql, which has no `EntitiesApiClient` path. Next, `GET` the same id as **A** and assert `404`, which proves the entity is really gone and the next response is a genuine miss. Finally `GET` the same id again as B and assert that status, headers and body equal the captured ones. Using the same id keeps any id-bearing message identical.
  - B: `PATCH /{id}` answers `404`, and a read-back as A shows the entity unchanged.
  - **A permitted PATCH that leaves the caller denied.** Register a hub for `ProductOfferingAttributeValueChangeEvent` the way `HubEventDeliveryIT` does (`RecordingHubController`). As A, `PATCH` the offering so that its `productOfferingTerm` now carries a second policy uid that the stub denies for A. Expect `200` with the patched body, and expect the hub to receive the update event. A follow-up `GET` as A answers `404`. This guards the `DirectEntityEventPublisher` fix from Step 1: through the decorator, the post-write read would be empty, no event would fire and the PATCH would answer `404`. The PATCH path is the same on postgresql (outbox), so the case runs on every backend.
  - **Known gap D6/AP-23:** `DELETE /{id}` as B is *not* denied. It answers a 2xx (currently `204`) and the entity is gone. Assert the current behaviour, name the test `deleteOfDeniedEntityIsNotYetBlocked_AP23`, and add a comment saying AP-23 must flip it.
  - The stub's request counter shows one PDP call per (uid, subject) across repeated GETs, which is the decision cache in effect.
- Must pass on orion-ld, scorpio and postgresql, so no `BrokerOnly` tag.

Acceptance:
- `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyProductOfferingIT -DskipTests` is green, with `-Dbroker=postgresql` too.

### Step 4: `AccessPolicyDefaultsIT` (UC-8), parameterized over `default-decision`
Files:
- `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/AccessPolicyDefaultsIT.java` (new). Parameterized over `AccessPolicyProperties.Decision` (`ALLOW`/`DENY`). Each parameter needs its own context, so for each value start an `EmbeddedServer` through `ApplicationContext.run(EmbeddedServer.class, properties, environments)` (reuse the environments the module IT run uses), inside the one class `AccessPolicyDefaultsIT`. Do not split it into subclasses per value: subclass names would not match `-Dit.test=AccessPolicyDefaultsIT`, and nested classes are skipped by failsafe's default `**/*$*` exclude and share the outer Micronaut context. It reuses `AccessPolicyTestSupport`. Cases per decision:
  - An offering **without** any policy, read as a token-bearing subject: `ALLOW` gives `200`, `DENY` gives `404`. The stub's request counter is **0** in both.
  - An ungoverned type (`Category`, which no carrier governs until AP-14): `200` under both decisions, 0 PDP calls.
  - An offering whose policy is unreadable (a malformed policy fixture), with `fail-open` at its default `false`: `404` and 0 PDP calls, because an unreadable policy is not "no policy".
- The UC-8 headline must be visible: `default-decision: allow` with no policy makes zero PDP calls.

Acceptance:
- `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyDefaultsIT -DskipTests` is green on the default broker and on postgresql.
- `mvn test -pl access-policy,all-in-one` is still green.
