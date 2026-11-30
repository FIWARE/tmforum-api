# Implementation Plan: TMForum - Access Policies - 10 - Bypass, owner exemption, observe mode

## Overview
AP-09 with **every** access decision made by the ODRL-PAP while access policies are enabled. The
decorator forwards the governed entity, whole and as stored, and the validated bearer token to the
PDP, and extracts nothing from either. Ownership and anonymous access are then policy matters. The
local switches `owner-exempt`, `anonymous-decision` and `bypass-unauthenticated` are removed: a
tokenless request goes to the PDP as anonymous like any other. One local switch remains, `mode:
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
mapping a party reference such as `urn:ngsi-ld:organization:<uuid>` to a DID is the PAP's job.
`mode: observe` stays: it changes whether a verdict is enforced, never what the verdict is. These
acceptance criteria replace the description's (Step 7 copies them verbatim into `TICKETS.md` AP-09):

1. The PDP request for a governed entity carries the entity whole, as the application's `JsonMapper`
   serializes the stored domain object, under `jsonInput.payload.resource.entity`, next to `type` and
   `id`. The API picks, drops and resolves no field of it.
2. The PDP request carries the validated bearer token as presented, under `jsonInput.subject.token`.
   A request without a token, or with a rejected one, carries no token and goes to the PDP as
   anonymous.
3. `access-policy.owner-exempt`, `access-policy.anonymous-decision` and
   `access-policy.bypass-unauthenticated` no longer exist. Setting any of them fails the boot with a
   message saying the PDP now decides it.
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
- **Entity serialization.** The decorator injects `io.micronaut.json.JsonMapper` (the application's
  Jackson mapper; `access-policy` keeps no main dependency on `jackson-databind`) and converts the
  loaded entity to a JSON map once per `get`. If that throws, the outcome is an `UnreadablePolicy`
  decision (fail-open applies), never an unchecked read.
- **Removed keys.** A removed property that is still set fails the boot through
  `AccessPolicyConfigurationGuard`, whatever `enabled` is. It is never silently ignored.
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
- `PolicyEnforcingEntityRepository`: inject `JsonMapper`. Build the `Resource` inside the per-entity
  path, after the entity is loaded, with `entity` from the mapper
  (`readValue(writeValueAsBytes(entity), Argument.mapOf(String.class, Object.class))` or the
  mapper's tree conversion). A serialization failure becomes
  `new UnreadablePolicy(entityClass.getName(), null, ENTITY_NOT_SERIALIZABLE + e).decision(failOpen)`
  (named constant). `access-policy/pom.xml`: `micronaut-json-core` in compile scope if it is not
  already transitive; `micronaut-jackson-databind` stays test-only.
- Tests: update `validation-request-full.json` **and** `validation-request-null-credential.json`
  (both carry `relatedParty` today) to the new `Resource` shape, with a small nested `entity` that
  includes a `relatedParty` array. Fix every `new ValidationRequest.Resource(…)` in
  `DecisionCacheTest`, `ValidationRequestSerializationTest`, `PolicyDecisionPointHttpTest`,
  `DecisionKeyTest` and `PolicyEnforcingEntityRepositoryTest`. `PolicyEnforcingEntityRepositoryTest`
  asserts the captured `Resource.entity()` equals the mapper's view of the stubbed entity, and a
  mapper that throws gives the unreadable outcome (parameterized over `fail-open`).
- Acceptance: `mvn test -pl access-policy` is green.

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

### Step 3: Remove owner-exempt, anonymous-decision and bypass-unauthenticated
- `AccessPolicyProperties`: delete `ownerExempt`, `anonymousDecision` and `bypassUnauthenticated`.
  `Decision` stays, because `default-decision` uses it.
- `AccessPolicyConfigurationGuard`: remove the three from `TYPED_KEYS`. Add a `REMOVED_KEYS` map (key
  to hint, named constants) that throws `ConfigurationException` whenever one of them is set, whatever
  `enabled` is. Hints: owner exemption is written in the policy over the forwarded entity's
  `relatedParty` (POLICY_EXAMPLES.md); an anonymous or tokenless request is decided by the PDP.
- `AccessPolicyPropertiesTest`: drop the three default and binding cases. Add parameterized guard
  cases for each removed key, with `enabled` `true` and `false`.
- Grep every `application*.yaml` and test resource for the three keys and remove them.
- Acceptance: `mvn test -pl access-policy` is green, and a boot with
  `access-policy.bypass-unauthenticated: true` fails with the hint.

### Step 4: One AccessDecision per entity
- `AccessDecision`: add `Source.DEFAULT` with factory `defaultDecision(boolean permitted)` for a
  governed entity that carries no policy, with a one-line Javadoc. Update `AccessDecisionTest`
  (parameterized over the factories: source, permitted, unaffected by fail-open).
- `PolicyEnforcingEntityRepository`: reduce the per-entity check to one `Mono<AccessDecision>`
  outcome (package-private `decide(...)`): the default decision, the serialization-failure decision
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
- Update the class Javadoc: every governed `get` is decided by the PDP; observe logs instead of drops.
- `PolicyEnforcingEntityRepositoryTest`: parameterized over `Mode` × verdict. Assert the same
  `decisionCache.decide(...)` invocations and arguments in both modes, the entity emitted in
  `OBSERVE` even on deny, empty in `ENFORCE` on deny, and fail-closed unreadable policies also
  observed rather than dropped. Capture the `INFO` line with a logback `ListAppender`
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
    (`.../access-policy/owner-exemption-related-party.json`, both parties), its `resource.entity.id`
    is the spec id, and its `subject.token` equals the token the caller sent.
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
- `ARCHITECTURE.md`: in § Bypass, replace the bypass and **Owner exemption** paragraphs: while access
  policies are enabled, every governed read goes to the PDP; the API validates the token and forwards
  entity and token; owner exemption is written in the policy. State the rejected-token rule. In § The
  PDP contract, describe `resource.entity` and `subject.token`, and name the **external requirement**:
  the PAP resolves a party reference id (e.g. `urn:ngsi-ld:organization:<uuid>`) to a DID when a policy
  compares `tmf:relatedParty` with a DID. In § Defaults and failure modes and in the YAML block,
  remove `owner-exempt`, `anonymous-decision` and `bypass-unauthenticated`. Mark `observe` in rollout
  phase 2 (log at `INFO`, audit still phase 5).
- `DECISIONS.md` AP-6: amend for the removed switches, quoting both rulings from § Authority above.
- `TICKETS.md` AP-09: replace scope, acceptance criteria and tests with the ones in § Authority above,
  citing wistefan's decisions on PR #20. In AP-21, replace "decided by `anonymous-decision`" with
  "decided by the PDP". Reword the owner-exemption bullets in AP-23 (writes) and AP-11 ("does not hide
  its own products from the owner") to "by policy". In AP-14 (catalog and category policies), note
  that the PDP request no longer has `resource.catalog`/`category` fields: the PAP reads them from the
  forwarded entity.
- `USE_CASES.md` UC-7 (preconditions: a policy over `relatedParty`, no `owner-exempt`), UC-9 (no
  bypass dimension) and UC-10 step 3.
- `POLICY_EXAMPLES.md`: in § Vocabulary, `tmf:relatedParty`, `tmf:catalog` and `tmf:category` are
  evaluated by the PAP over the forwarded entity, and DID resolution of a party id is the PAP's. Add
  an owner-exemption ODRL example (an `odrl:or` of the business constraint and `tmf:relatedParty`
  `odrl:eq` the provider). Rewrite § What the PDP receives to match the Step 1 and Step 2 fixtures
  (`resource.entity`, `subject.token`).
- `AGENTS.md`: one line under Key Conventions. While access policies are enabled, every governed
  `get` is one `AccessDecision` from the PDP (`Source.DEFAULT`/`POLICY`/…), the request forwards the
  whole entity and the validated token, and nothing is extracted or bypassed locally.
- Acceptance: no remaining mention of `owner-exempt`, `anonymous-decision` or
  `bypass-unauthenticated` as a live setting (`git grep -n "owner-exempt\|anonymous-decision\|bypass-unauthenticated"`
  only hits "removed" notes), and the intra-doc anchors still resolve.
