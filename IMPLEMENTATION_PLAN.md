# Implementation Plan: TMForum - Access Policies - 10 - Bypass, owner exemption, observe mode

## Overview
AP-09 with **every** access decision made by the ODRL-PAP while access policies are enabled. The
decorator forwards the governed entity, whole and in its TMF representation (the body `GET` returns),
and the validated bearer token to the PDP, and extracts nothing from either. Ownership and anonymous
access are then policy matters. The local switches `owner-exempt`, `anonymous-decision`,
`bypass-unauthenticated`, `bypass-roles` and `bypass-subjects` are removed: a tokenless request goes
to the PDP as anonymous like any other, and an infrastructure caller is permitted by policy or not at
all. One local switch remains, `mode:
observe`. It does not decide anything: the PDP is asked exactly as in `enforce`, a would-be drop is
logged at `INFO`, and nothing is filtered. As in AP-08, everything applies to `get` only. Lists wait
for AP-12.

## Authority for diverging from the ticket description
The ticket description has `owner-exempt` (default `true`, decided before any PDP call),
`anonymous-decision` and `bypass-unauthenticated` as local switches. wistefan (product owner)
overruled that on PR #20 twice. First, asked whether owner exemption and anonymous access become
policy-level:

> Yes, all access decisions belong to the ODRL-PAP. The tmforum should only validate the token and
> then enforce the decisions from the ODRL-PAP

Second, asked whether the API should resolve an Organization's DID for `relatedParty` and whether
`bypass-unauthenticated` stays:

> All access decisions belong to the ODRL-PAP, as long as this feature is activated. The TMForum
> should not extract anything, just forward entities and token to the ODRL-PAP

So the bypass goes too, no `relatedParty` (or `catalog`/`category`) is extracted or resolved, and
mapping a party reference such as `urn:ngsi-ld:organization:<uuid>` to a DID is the PAP's job. The
same ruling removes the identity bypass (`bypass-roles`/`bypass-subjects`, planned for AP-21): an
exemption by role or allowlist is as much a local decision as an exemption by missing token. The
consequence has to be stated, not hidden: `contract-management`, the EDC connector and
`consent-facade` call without a token today, so once access policies are enabled their reads of a
governed entity go to the PDP as anonymous and a restricted entity answers `404`. Enabling the feature
therefore requires those callers to present a token the PAP permits (or a policy that permits
anonymous reads of what they need). Step 7 rewrites ANALYSIS C2, DECISIONS AP-6 and ARCHITECTURE §
Bypass accordingly.
`mode: observe` stays: it changes whether a verdict is enforced, never what the verdict is. These
acceptance criteria replace the description's (Step 7 copies them verbatim into `TICKETS.md` AP-09):

1. The PDP request for a governed entity carries the entity whole, in its TMF representation, under
   `jsonInput.payload.resource.entity`, next to `type` and `id`. That representation is, field for
   field, the body `GET /<resource>/{id}` returns without `fields` (TMF names such as
   `@referredType`, `@schemaLocation`, extension fields as top-level keys). The API picks, drops and
   resolves no field of it.
2. The PDP request carries the validated bearer token as presented, under `jsonInput.subject.token`.
   A request without a token, or with a rejected one, carries no token and goes to the PDP as
   anonymous.
3. `access-policy.owner-exempt`, `access-policy.anonymous-decision`,
   `access-policy.bypass-unauthenticated`, `access-policy.bypass-roles` and
   `access-policy.bypass-subjects` no longer exist. Setting any of them fails the boot with a message
   saying the PDP now decides it.
4. Owner exemption is written in the policy over the forwarded entity's `relatedParty`. A policy that
   permits the owner lets the owner read, and the owner read costs a PDP call like any other.
5. With `mode: observe`, the PDP is asked exactly as in `enforce`, nothing is dropped, and each
   would-be drop is logged once at `INFO` without claims, token or entity body.
6. All of the above apply to `get`; lists stay unfiltered until AP-12.

Decisions this plan fixes, so step agents do not reopen them:
- **Token.** The filter validates the bearer token (signature, expiry, JWKS) as in AP-08. Only a
  token that passed is forwarded, as the raw compact JWT. A rejected token is never forwarded and the
  request is anonymous. The token never enters a log line, `Subject.toString()` or the DecisionKey.
- **Identity and claims stay on the wire.** `jsonInput.subject.identity` and `claims.vc` remain as in
  AP-08. They come from the same validated token, the reference PDP reads them, and the decorator
  needs the identity locally for the cache key and the observe log. Dropping them from the wire is a
  one-line follow-up if wistefan wants a token-only subject.
- **Cache key.** The subject part stays identity plus credential fingerprint, so a refreshed token with
  the same credentials keeps its cached verdict (AP-08). When `ResourceConstraintDetector` flags a
  policy (it is fail-safe: whatever it cannot prove subject-side counts), the resource part covers
  `type`, `id` and a digest of the canonical entity.
- **Entity representation.** The PDP sees the TMF resource, not the internal domain class. The
  application mapper's view of a domain object is not a TMF document (`atReferredType` instead of
  `@referredType`, an extra `entityId`, `atSchemaLocation`, extensions as an `additionalProperties`
  list of `UnmappedProperty`), and any domain rename would silently change the PDP contract. So
  `access-policy` defines `PolicyResourceView<T>`, implemented in the API module that serves the type,
  where the MapStruct `TMForumMapper` and the generated VOs are visible. It returns the VO the
  controller's `retrieve` returns, and the decorator turns it into a map with the injected
  `io.micronaut.json.JsonMapper` (the same mapper the HTTP codec uses; `access-policy` keeps no main
  dependency on `jackson-databind`). all-in-one compiles the module sources, so it gets the same views.
- **`fields` never reaches the PDP entity.** That mapper serializes every registered VO through
  `FieldCleaningSerializer`, which reads `fields` from `ServerRequestContext.currentRequest()` and drops
  every other key. Rendered inside the request, `?fields=id` would let the caller choose what the
  policy sees (evading a prohibition on `relatedParty`, locking the owner out) and would change the
  DecisionKey digest, and whether the request context is visible inside `filterWhen` depends on the
  thread the backend emits on. So the render (view call and mapper) runs in a `PropagatedContext`
  with the `ServerHttpRequestContext` element removed. With no current request, `FieldCleaningSerializer`
  writes the full node, which is exactly the `GET` body without `fields`, so the mapper stays the
  HTTP codec's and criterion 1 holds whatever the caller passes. The response itself is still cleaned
  by `fields` as today.
- **Rendering failure is fail-closed and says so.** No view for a governed type, or a view or mapper
  that throws, gives `AccessDecision.entityUnrenderable(reason)` with the new
  `Source.ENTITY_UNRENDERABLE`. It never permits, whatever `fail-open` is: an entity that cannot be
  rendered is a code defect, not an operator's policy, and `fail-open` stays the PDP-outage and
  unreadable-policy switch. The PDP is not called. A distinct source keeps the AP-18 audit from
  reporting a broken policy when the policy is fine.
- **Removed keys.** A removed property that is still set fails the boot through
  `AccessPolicyConfigurationGuard`, whatever `enabled` is. It is never silently ignored.
- **Infrastructure callers.** No HTTP caller is exempted locally. A caller is permitted because
  the PAP permits its token (or anonymous access), and the docs say that enabling the feature
  requires it (Step 7).
- **Out-of-request reads stay unfiltered.** A `get` with no current HTTP request (data-migrator and
  `postgresql-migrator`, `TMForumEventHandler`, the outbox) passes through as in AP-08: it is the
  server reading its own store, not a caller's access, so it is outside the ruling and no step
  changes it. It is the one pass-through left, and Step 7 documents it next to the
  infrastructure-caller requirement. A request the `SubjectResolutionFilter` did not run for is a
  different case: it is a caller and goes to the PDP as anonymous (Step 4).
- **Rendering cost.** `TMForumMapper::map` runs `BaseMapper.afterMappingFromEntity`, which for an
  entity with `@schemaLocation` fetches the schema over HTTP synchronously. The view does this inside
  the decorator's `filterWhen` and the controller's `retrieve` does it again, so a governed `get` of
  such an entity pays two blocking fetches. Accepted as a first cut, since the controller already
  blocks. The entity is rendered at most once per `get` (never per carried policy), and the render
  call carries a one-line comment naming the cost so AP-12, which renders whole pages, deals with it.
- **Not touched by this ticket.** `default-decision` (a governed entity carrying no policy) and
  `fail-open` (an unreadable policy) are AP-08 settings for cases where there is no policy to send.
  They stay as they are.
- `mode` is read from `AccessPolicyProperties` on every call, never copied into a field, so ITs can
  flip it on the injected bean per parameterized case and restore it in `@AfterEach`.

## Steps

### Step 1: The PDP request carries the whole entity
- `access-policy/.../ValidationRequest.java`: `Resource` becomes
  `Resource(String type, String id, Map<String, Object> entity)`, with `@JsonInclude(NON_NULL)` kept.
  Delete `catalog`, `category`, `relatedParty` and the `RelatedParty` record. Nothing in main code
  fills them today (`get` sends `null`), and the entity carries all three.
- `access-policy/.../DecisionKey.java`: `resourceMap` writes `type`, `id` and
  `entity` = `CanonicalJson.digest(entity)` (new `RESOURCE_ENTITY` constant). Delete the catalog,
  category, relatedParty and party constants and `relatedPartyMap`. In `DecisionKeyTest`, replace the
  guarded field-name list with `type`, `id`, `entity`, and keep the parameterized "differs only in one
  field gives a different key" case for each (two entities differing in one nested value, e.g. a
  `relatedParty[].role`, give different keys for a resource-constrained policy and the same key for a
  subject-only one).
- `access-policy`: new `PolicyResourceView<T>` (`Class<T> viewedType()`, `Object view(T entity)`:
  the TMF object `GET` returns for `entity`) and an eager registry `PolicyResourceViews`
  (`@Context`, gated on `access-policy.enabled` like `PolicyCarriers`, same subclass lookup and the
  same boot failure for two views of related types). At startup it logs one `INFO` line naming the
  carried types with no view: carriers live in the shared-models modules, so most modules (e.g.
  product-ordering, party-role) carry types they never read by id, and a boot-time `WARN` would fire
  on every correct deployment. A governed `get` that actually hits a missing view logs one `WARN`
  per type (first hit only, a concurrent set of warned types), next to the per-request
  `ENTITY_UNRENDERABLE` decision.
- `AccessDecision`: add `Source.ENTITY_UNRENDERABLE` and `entityUnrenderable(String reason)`
  (`permitted` always `false`, `policyUid` `null`), one-line Javadoc. `AccessDecisionTest` case: not
  permitted under either `fail-open` value.
- `access-policy`: new `PolicyResourceRenderer` (`@Singleton`, gated like the views, injects
  `JsonMapper` and `PolicyResourceViews`), whose `render(entity)` returns the entity map or throws
  `EntityUnrenderableException` carrying the reason. It looks up the view, then runs the view call and
  `jsonMapper.readValue(jsonMapper.writeValueAsBytes(view), Argument.mapOf(String.class, Object.class))`
  inside `PropagatedContext.getOrEmpty()` minus its `ServerHttpRequestContext` element (if any),
  `propagate()`d in a try-with-resources scope, so `FieldCleaningSerializer` never sees `fields`
  (§ `fields` never reaches the PDP entity; one-line comment there). It is a public bean so the
  module tests below render through exactly the decorator's code path.
- `PolicyEnforcingEntityRepository`: inject `PolicyResourceRenderer`. Build the
  `Resource` inside the per-entity path, after the entity is loaded and only when it carries a policy
  (an entity decided by `default-decision` is never rendered), once per entity and before the
  per-policy `Flux`, so every carried policy shares one `Resource` (§ Rendering cost; one-line
  comment at the render call). No view, or an exception from the view or the mapper, gives
  `AccessDecision.entityUnrenderable(NO_RESOURCE_VIEW / ENTITY_NOT_RENDERABLE + …)` (named constants)
  and no PDP call. `access-policy/pom.xml`: `micronaut-json-core` in compile scope if it is not
  already transitive; `micronaut-jackson-databind` stays test-only.
- Views, gated on `access-policy.enabled`, delegating to the module's `TMForumMapper::map` used by
  `retrieve`: `product-catalog` `ProductOfferingResourceView` and `ProductSpecificationResourceView`,
  `service-catalog` `ServiceSpecificationResourceView`. Then grep the other modules that have a carrier
  bean on the classpath (every `product-shared-models`/`service-shared-models` consumer) for a
  request-path `EntityRepository.get` of a carried type. If one exists, add a view there or record
  it in the step's completion comment; do not render the domain class as a fallback.
- Tests (access-policy): update `validation-request-full.json` **and**
  `validation-request-null-credential.json` (both carry `relatedParty` today) to the new `Resource`
  shape; their `entity` is copied from the real-mapper fixture below, not written by hand. Delete
  `validation-request-empty-lists.json` and its `ValidationRequestSerializationTest` case: the
  `catalog`/`category`/`relatedParty` lists it pins no longer exist on `Resource`. Fix every
  `new ValidationRequest.Resource(…)` in `DecisionCacheTest`, `ValidationRequestSerializationTest`,
  `PolicyDecisionPointHttpTest`, `DecisionKeyTest` and `PolicyEnforcingEntityRepositoryTest`.
  `PolicyEnforcingEntityRepositoryTest` asserts the captured `Resource.entity()` equals the mapper's
  view of the stubbed view object, and is parameterized over no view / throwing view / throwing
  mapper × `fail-open`: always `ENTITY_UNRENDERABLE`, empty, and no `decisionCache.decide(...)`.
  `PolicyResourceRendererTest` (access-policy is below `common`, so no `FieldCleaningSerializer`
  here): parameterized over no current request / a current request with `?fields=name`, a stub view
  and a stub mapper record `ServerRequestContext.currentRequest()` during the render; both are empty
  in both cases, and the request is current again after `render` returns.
- Tests (product-catalog): `ProductSpecificationResourceViewTest` builds a real `ProductSpecification`
  with two `relatedParty` entries (`provider`, `customer`, with `@referredType`) and an extension
  field under a `@schemaLocation` (stub the schema source if `coerceToSchema` needs one), renders it
  through the view and the real application `JsonMapper`, and compares the map with the committed
  `product-catalog/src/test/resources/access-policy/product-specification-resource-entity.json`. The
  fixture shows `@referredType`, the extension as a top-level key, and no `entityId`,
  `atReferredType` or `additionalProperties`. It is the shape Step 7 documents. The test renders
  through the `PolicyResourceRenderer` bean, so it runs with product-catalog's `VOFieldCleaningModule`,
  and is parameterized over no current request / `ServerRequestContext.with(HttpRequest.GET(
  "/productSpecification/x?fields=name"), …)`: both give the full fixture, never a map cut to
  `id`/`href`/`name`.
- Acceptance: `mvn test -pl access-policy,product-catalog,service-catalog` is green.

### Step 2: The PDP request carries the validated token
- `Subject`: add a `token` component (the raw compact JWT). `ANONYMOUS` has `token == null`, and an
  identified subject requires one. `Subject.of(identity, claims, expiresAt, token)` replaces the
  three-argument factory. `toString()` leaves the token out, and the fingerprint does not cover it.
  `BearerTokenValidator.resolve` passes the token it validated. Update the four `new Subject(`
  sites and every `Subject.of(` in tests.
- `ValidationRequest.RequestSubject` becomes `(String identity, Map<String, Object> claims, String token)`;
  `of(...)` copies `subject.token()`. One-line Javadoc: the validated token as presented, absent for
  an anonymous caller.
- `DecisionKey`: unchanged in behaviour. Add a `DecisionKeyTest` case: two subjects that differ only
  in `token` give the same key.
- Tests: `SubjectTest` (token required for an identified subject, absent from `toString`),
  `SubjectResolutionFilterTest` parameterized over none / valid / rejected / a `Basic` header (only
  valid yields a subject with that token), `BearerTokenValidatorTest`, and the serialization fixtures
  from Step 1 gain `subject.token` (the null-credential one stays anonymous, so no token).
- Acceptance: `mvn test -pl access-policy` is green.

### Step 3: Remove owner-exempt, anonymous-decision and every bypass key
- `AccessPolicyProperties`: delete `ownerExempt`, `anonymousDecision`, `bypassUnauthenticated`,
  `bypassRoles` and `bypassSubjects`. `Decision` stays, because `default-decision` uses it.
- `AccessPolicyConfigurationGuard`: remove the five from `TYPED_KEYS`. Add a `REMOVED_KEYS` map (key
  to hint, named constants) that throws `ConfigurationException` whenever one of them is set, whatever
  `enabled` is. Hints: owner exemption is written in the policy over the forwarded entity's
  `relatedParty` (POLICY_EXAMPLES.md); an anonymous or tokenless request is decided by the PDP; an
  infrastructure caller presents a token the PAP permits (ARCHITECTURE.md § Bypass).
- `AccessPolicyPropertiesTest`: drop the five default and binding cases (including the
  `bypass-roles`/`bypass-subjects` rows). Add parameterized guard
  cases for each removed key, with `enabled` `true` and `false`.
- Grep every `application*.yaml` and test resource for the five keys and remove them.
- Acceptance: `mvn test -pl access-policy` is green, and a boot with
  `access-policy.bypass-unauthenticated: true` fails with the hint.

### Step 4: One AccessDecision per entity
- `AccessDecision`: add `Source.DEFAULT` with factory `defaultDecision(boolean permitted)` for a
  governed entity that carries no policy, with a one-line Javadoc. Update `AccessDecisionTest`
  (parameterized over the factories: source, permitted, unaffected by fail-open).
- `PolicyEnforcingEntityRepository`: reduce the per-entity check to one `Mono<AccessDecision>`
  outcome (package-private `decide(...)`): the default decision, the `ENTITY_UNRENDERABLE` decision
  from Step 1, or `Flux.concat(unreadable, carried).takeUntil(d -> !d.permitted()).last()`. This
  keeps today's short-circuit: the first denial is the outcome and stops further PDP calls. `get`
  filters on `AccessDecision::permitted`. AP-18 hooks the audit at this single outcome point, so leave
  a one-line comment there. Every request is decided: no token, a rejected token and a request the
  filter never ran for all go to the PDP as `Subject.ANONYMOUS`.
- `PolicyEnforcingEntityRepositoryTest`: parameterized over request kind (no token / rejected token /
  valid token / filter not run). Assert one `decisionCache.decide(...)` per carried policy until the
  first denial, the subject passed (anonymous with no token for the first, second and fourth), and
  the outcome's `Source` through `decide`.
- Acceptance: `mvn test -pl access-policy` is green.

### Step 5: observe mode
- `PolicyEnforcingEntityRepository.get`: when `properties.getMode() == Mode.OBSERVE`, compute the
  same outcome as in enforce, then emit the entity whatever the outcome. A non-permitting outcome is
  logged once at `INFO`: resource type and id, subject identity (or `anonymous`), source, policy uid
  and reason. Never log claims, the token or the entity body. Use a named constant for the format.
- Update the class Javadoc: every governed `get` in a request is decided by the PDP; observe logs
  instead of drops. Keep the sentence that out-of-request reads pass through unfiltered.
- `PolicyEnforcingEntityRepositoryTest`: parameterized over `Mode` × verdict. Assert the same
  `decisionCache.decide(...)` invocations and arguments in both modes, the entity emitted in
  `OBSERVE` even on deny, empty in `ENFORCE` on deny, and fail-closed unreadable policies and
  `ENTITY_UNRENDERABLE` outcomes also observed rather than dropped. Capture the `INFO` line with a logback `ListAppender`
  (`logback-classic` is already a test dependency) and assert it holds no token.
- Acceptance: `mvn test -pl access-policy` is green.

### Step 6: ITs — owner exemption by policy, anonymous requests, UC-9
- `access-policy/src/test/.../StubPolicyDecisionPoint.java` (test-jar): add
  `permitRelatedParty(String policyUid, String role, String partyId, String identity)`. It permits
  when `resource.entity.relatedParty` holds `{role, id: partyId}` and the subject identity equals
  `identity`. It models a PAP that resolves the party id to the caller's DID, which per wistefan is
  the PAP's job; its Javadoc says so. It is checked before the `(uid, identity)` rules and cleared by
  `reset()`. Add `lastToken()` (or expose the recorded `subject.token`) for the assertions below.
  Add cases to `StubPolicyDecisionPointTest`.
- `product-catalog/src/test/.../AccessPolicyOwnerExemptionIT.java` on `ProductSpecification`
  (governed by `ProductSpecificationPolicyCarrier`, with `relatedParty` in the model). Class Javadoc:
  the id-to-DID resolution is assumed on the PAP side, so this IT proves the entity and token reach
  the PDP, not that a DID policy matches.
  - Fixture: a spec whose `authorizationPolicy` characteristic carries a catalog-scope policy with a
    `tmf:relatedParty` constraint (committed JSON under `product-catalog/src/test/resources/access-policy/`),
    and `relatedParty` `[{id: urn:ngsi-ld:organization:provider-a, role: provider},
    {id: urn:ngsi-ld:organization:customer-c, role: customer}]`. Write it through the injected
    `EntityRepository.createDomainEntity` (it passes through the decorator), so no organization
    entity has to exist on any backend. Cleanup through `getEntityType()` = the spec type.
  - Stub: `permitRelatedParty(uid, "provider", "urn:ngsi-ld:organization:provider-a", IDENTITY_A)`
    and `permitRelatedParty(uid, "provider", "urn:ngsi-ld:organization:customer-c", IDENTITY_C)`,
    every other request denied. C is listed on the spec, but as `customer`.
  - Parameterized over caller: A (owner) gets `200`, B (not listed) gets `404` with the same body as a
    missing entity, and C gets `404`, which proves the role is matched and not just the id.
  - The recorded request's `resource.entity.relatedParty` equals a committed fixture
    (`.../access-policy/owner-exemption-related-party.json`, both parties, TMF field names), its
    `resource.entity` equals the body owner A's `GET` returned (criterion 1, end to end on every
    backend), and its `subject.token` equals the token the caller sent.
  - A `?fields=name` row for owner A: `200`, the response cut to `id`/`href`/`name`, and the recorded
    `resource.entity` still equal to the full body of A's `GET` without `fields` (the caller cannot
    shape what the policy sees, § `fields` never reaches the PDP entity). Invalidate the decision
    cache before it, so the row really reaches the PDP.
  - Runs on every backend (no `BrokerOnly`), with `@BeforeEach` clearing the decision cache and
    resetting the stub, as in `AccessPolicyProductOfferingIT`.
- `product-catalog/src/test/.../AccessPolicyAnonymousIT.java` on the UC-1 offering fixture
  (`/access-policy/uc1-product-offering-term.json`): parameterized over request kind (no
  `Authorization` header / an **expired** token / a `Basic` header) × the stub's anonymous verdict
  (`permit(uid, null)` / `deny(uid, null, …)`). A `@BeforeEach` invalidates the decision cache
  (`cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll()`) and calls `pdp().reset()`; each
  case then applies its own rule. Every case shares one DecisionKey, so without this the `deny` case
  would read the `permit` case's cached verdict. Assert exactly one PDP request with no `identity` and
  no `token`, and the status follows the verdict (`200`/`404`).
- `AccessPolicySubjectResolutionIT`: complete UC-9. Read a governed offering with tokens A, B and NONE
  in `enforce` and in `observe` (mode flipped on the injected `AccessPolicyProperties` per case and
  restored in `@AfterEach`, the stub permitting A only). Assert the status per cell (enforce: A `200`,
  B and NONE `404`; observe: all `200`). In `observe`, assert that the recorded PDP requests equal
  those from `enforce` for the same caller and that the body for a denied caller equals the body for
  a permitted one. Between the `enforce` and `observe` runs for a caller, copy the stub's recorded
  requests, then invalidate the decision cache, `reset()` the stub and re-apply its rules; otherwise
  the second run is served from the cache and records no PDP request. Remove the class-Javadoc
  sentence saying these dimensions land with AP-09.
- Acceptance: the three ITs and the existing `AccessPolicy*IT` are green with
  `mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT' -DskipTests`, on the default
  broker and with `-Dbroker=postgresql`.

### Step 7: Design docs say every decision is the PAP's
Update `doc/access-policies/`:
- `ARCHITECTURE.md`: rewrite § Bypass. Replace the `bypass-unauthenticated`, `bypass-roles` /
  `bypass-subjects` and **Owner exemption** paragraphs and the "enable with the bypass on → give
  tokens → turn it off" migration: while access policies are enabled, every governed read goes to the
  PDP; the API validates the token and forwards entity and token; owner exemption is written in the
  policy; no caller is exempted locally. State the rejected-token rule. State the infrastructure-caller
  requirement: before enabling, `contract-management`, the EDC connector and `consent-facade` must
  present a token the PAP permits for the governed entities they read (or the policies must permit
  anonymous reads of them), otherwise order activation and catalog building get `404`. Reads made
  outside an HTTP request (migrators, TMF notifications, the outbox) are not caller reads and still
  pass through unfiltered (§ Decisions, Out-of-request reads); keep that sentence. The new
  migration is: run in `observe`, read the `INFO`
  lines for those callers, give them tokens and policies, then switch to `enforce`. In § The
  PDP contract, describe `resource.entity` (the TMF representation, the `GET` body, through
  `PolicyResourceView`, never cut by the caller's `fields`; `ENTITY_UNRENDERABLE` when a type has no
  view) and `subject.token`, and name
  the **external requirement**:
  the PAP resolves a party reference id (e.g. `urn:ngsi-ld:organization:<uuid>`) to a DID when a policy
  compares `tmf:relatedParty` with a DID. In § Defaults and failure modes and in the YAML block,
  remove the five keys and add the `ENTITY_UNRENDERABLE` row (fail-closed, `fail-open` does not
  apply). Mark `observe` in rollout phase 2 (log at `INFO`, audit still phase 5).
- `ANALYSIS.md` C2: keep the constraint's history, and add that wistefan's ruling replaces "read
  unfiltered" with "read because the PAP permits them": with the feature enabled, infrastructure
  callers need a permitted token. Fix the C2 reference in `TICKETS.md` (AP-09 area) to match.
- `DECISIONS.md` AP-6: amend for the removed switches, quoting both rulings from § Authority above.
  Replace the `bypass-unauthenticated` bullet and the "keep working with no change" consequence:
  the infrastructure callers keep working only once they present a token the PAP permits, so the
  feature can no longer be enabled without touching them. `observe` is the step that makes that
  visible first.
- `TICKETS.md` AP-09: replace scope, acceptance criteria and tests with the ones in § Authority above,
  citing wistefan's decisions on PR #20. Rewrite AP-21 (and its row in the ticket table) from "Bypass
  by identity" to "Infrastructure callers by policy": no `bypass-roles`/`bypass-subjects`; scope is
  documenting and testing that a caller whose token the PAP permits reads and an anonymous one is
  decided by the PDP, with the audit (AP-18) telling them apart by subject; the observe-first
  migration. In AP-22, replace the `bypass-unauthenticated` deployment obligation with the
  infrastructure-caller requirement. Reword the owner-exemption bullets in AP-23 (writes) and AP-11 ("does not hide
  its own products from the owner") to "by policy". In AP-14 (catalog and category policies), note
  that the PDP request no longer has `resource.catalog`/`category` fields: the PAP reads them from the
  forwarded entity.
- `USE_CASES.md` UC-7 (preconditions: a policy over `relatedParty`, no `owner-exempt`), UC-9 (no
  bypass dimension), UC-10 step 3, and the infrastructure-caller paragraph ("None of them sends a
  token, so the first iteration …") to the token requirement.
- `POLICY_EXAMPLES.md`: in § Vocabulary, `tmf:relatedParty`, `tmf:catalog` and `tmf:category` are
  evaluated by the PAP over the forwarded entity, and DID resolution of a party id is the PAP's. Add
  an owner-exemption ODRL example (an `odrl:or` of the business constraint and `tmf:relatedParty`
  `odrl:eq` the provider), whose constraint names the keys that are on the wire in
  `product-specification-resource-entity.json` (`relatedParty[].id`, `role`, `@referredType`).
  Rewrite § What the PDP receives from observed output, not hand-written JSON: `resource.entity` is
  copied from that real-mapper fixture (Step 1), which Step 6's IT also checks against the `GET` body;
  `subject.token` from the Step 2 fixture. Say that `resource.entity` is the TMF resource as `GET`
  returns it, and that any field visible there is visible to the policy.
- `AGENTS.md`: one line under Key Conventions. While access policies are enabled, every governed
  `get` is one `AccessDecision` from the PDP (`Source.DEFAULT`/`POLICY`/…), the request forwards the
  whole entity (TMF representation via a module-side `PolicyResourceView`) and the validated token,
  and nothing is extracted or bypassed locally; only reads outside an HTTP request pass unfiltered.
- Acceptance: no remaining mention of the five removed keys as a live setting
  (`git grep -n "owner-exempt\|anonymous-decision\|bypass-unauthenticated\|bypass-roles\|bypass-subjects"`
  only hits "removed" notes), no doc still promises that infrastructure callers work unchanged, and the
  intra-doc anchors still resolve.
