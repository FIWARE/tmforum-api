# Implementation Plan: TMForum - Access Policies - 10 - Bypass, owner exemption, observe mode

## Overview
AP-09 with ownership and anonymous access as **policy-level** decisions. The decorator hands the PDP the subject and the entity (type, id and `relatedParty`), and
the local `owner-exempt` and `anonymous-decision` switches are removed. Two local switches stay:
`bypass-unauthenticated` (no token means no filtering and no PDP call, tagged with its own
`AccessDecision.Source.BYPASS`) and `mode: observe` (decide, log the would-be drop at `INFO`, filter
nothing). As in AP-08, everything applies to `get` only. Lists wait for AP-12.

## Authority for diverging from the ticket description
The ticket description still has `owner-exempt` (default `true`, decided before any PDP call) and
`anonymous-decision` as local switches. wistefan (product owner) overruled that on PR #20, in reply to
the reviewer's question whether owner exemption and anonymous access become policy-level:

> Yes, all access decisions belong to the ODRL-PAP. The tmforum should only validate the token and
> then enforce the decisions from the ODRL-PAP

`bypass-unauthenticated` and `mode: observe` stay: they are deployment switches about whether and how
enforcement runs, not decisions about an entity. These acceptance criteria replace the description's
(Step 7 copies them verbatim into `TICKETS.md` AP-09):

1. The PDP request for a governed entity carries its `relatedParty` (`id`, `role`, and `did` when the
   id is a `did:` URI). A policy with a `tmf:relatedParty` constraint permits the owner and denies
   everyone else; the owner read goes through the PDP like any other.
2. `access-policy.owner-exempt` and `access-policy.anonymous-decision` no longer exist. Setting either
   fails the boot with a message naming the policy-level replacement.
3. With `bypass-unauthenticated: true`, a request with no bearer token is served unfiltered with no
   PDP call (`AccessDecision.Source.BYPASS`). A presented but rejected token is never bypassed: it
   goes to the PDP as anonymous.
4. With `bypass-unauthenticated: false`, a tokenless request goes to the PDP as anonymous, and the
   PDP's verdict decides it.
5. With `mode: observe`, the PDP is asked exactly as in `enforce`, nothing is dropped, and each
   would-be drop is logged once at `INFO` without claims or token.
6. All of the above apply to `get`; lists stay unfiltered until AP-12.

Decisions this plan fixes, so step agents do not reopen them:
- "Token" means the subject `SubjectResolutionFilter` already resolves (identity plus presented
  credentials). The raw JWT never reaches the PDP.
- The bypass applies only to a request that presented **no** bearer token. A presented but rejected
  token (expired, bad signature) resolves to `Subject.ANONYMOUS` and goes to the PDP. A request the
  filter never ran for is also decided as anonymous and never bypassed (today's "never unchecked"
  rule in `PolicyEnforcingEntityRepository.get`).
- A removed property that is still set fails the boot through `AccessPolicyConfigurationGuard`, with
  a message pointing to the policy-level replacement. It is never silently ignored.
- `relatedParty` on the wire carries the stored party reference `id` and `role`. `did` is set only
  when the reference id is itself a `did:` URI. Otherwise the PAP resolves the DID from the id.
- `mode` and `bypass-unauthenticated` are read from `AccessPolicyProperties` on every call, never
  copied into a field. ITs can then flip them on the injected bean per parameterized case and
  restore them in `@AfterEach`.

## Steps

### Step 1: The PDP request carries the entity's relatedParty
Hand the entity's parties to the PDP, so a policy can express the owner exemption with the
`tmf:relatedParty` left operand.

- `access-policy/.../ValidationRequest.java`: change `RelatedParty` to `RelatedParty(String id, String role, String did)`,
  with `@JsonInclude(NON_NULL)` kept. Add a static factory `RelatedParty.of(String id, String role)`
  that sets `did = id` when `id` starts with `did:` (named constant), else `null`.
- `access-policy/.../DecisionKey.java`: `resourceMap` already adds `relatedParty` through
  `relatedPartyMap(party)`, which writes `role` and `did` only. Add the party `id` there (new
  `PARTY_ID` constant), not as a second entry in `resourceMap`. In `DecisionKeyTest`, add
  "relatedParty id" to the guarded field-name list and `id` to the `relatedPartyMap` key-set case, and
  add a case where two resources differing only in a party id get different keys for a
  resource-constrained policy.
- `access-policy/.../PolicyCarrier.java`: add
  `default List<ValidationRequest.RelatedParty> relatedParties(T entity) { return List.of(); }`
  (one-line Javadoc: the parties a policy may constrain on; never null). Add
  `PolicyCarriers.relatedParties(Object entity)`, which dispatches like `resolve` and returns an
  empty list for null, ungoverned or ambiguous entities and when a carrier throws.
- `common/.../common/accesspolicy/`: add a small helper (e.g. `RelatedParties.toRequest(List<RelatedParty>)`)
  that maps `common.domain.RelatedParty` (`getId()`, `getRole()`) to `ValidationRequest.RelatedParty`
  and skips null elements and null ids. `access-policy` may not see `common` (enforcer `below-common`),
  so the mapping belongs here.
- Override `relatedParties` in `product-shared-models/.../ProductSpecificationPolicyCarrier.java` and
  `service-shared-models/.../ServiceSpecificationPolicyCarrier.java` through that helper.
  `ProductOfferingPolicyCarrier` keeps the default, because the model has no `relatedParty`.
- `PolicyEnforcingEntityRepository.get`: build `ValidationRequest.Resource` inside the per-entity
  path, after the entity is loaded, with `relatedParty` from `policyCarriers.relatedParties(entity)`.
  An empty list goes out as `null`, so `ProductOffering` requests and their cache keys stay
  byte-identical to AP-08.
- Tests: `ValidationRequestSerializationTest` gains a committed fixture
  `access-policy/src/test/resources/pdp/validation-request-related-party.json` (one party with a
  `did:` id, one with a `urn:ngsi-ld:organization:` id). Update `validation-request-full.json` for the
  new field order. Extend `PolicyCarriersTest`, `ProductSpecificationPolicyCarrierTest` and
  `ServiceSpecificationPolicyCarrierTest` (parameterized: null list, null element, role absent).
  `PolicyEnforcingEntityRepositoryTest` asserts the captured `Resource.relatedParty()` for a carrier
  that returns parties, and `null` for one that returns none. `ResourceConstraintDetectorTest` asserts
  that a `tmf:relatedParty` constraint counts as resource-side, if no such case exists yet.
- Acceptance: `mvn test -pl access-policy,common,product-shared-models,service-shared-models -am` is green.

### Step 2: Remove the local owner-exempt and anonymous-decision switches
- `AccessPolicyProperties`: delete `ownerExempt` and `anonymousDecision`. `Decision` stays, because
  `default-decision` uses it. Update the class Javadoc of `bypassUnauthenticated`: with it off, an
  anonymous request goes to the PDP as `Subject.ANONYMOUS`.
- `AccessPolicyConfigurationGuard`: remove both from `TYPED_KEYS`. Add a `REMOVED_KEYS` map (key to
  replacement hint, as named constants) that throws `ConfigurationException` whenever
  `access-policy.owner-exempt` or `access-policy.anonymous-decision` is set, whatever `enabled` is.
  Messages: owner exemption is expressed in the policy with `tmf:relatedParty` (POLICY_EXAMPLES.md),
  and an anonymous request is decided by the PDP once `bypass-unauthenticated` is `false`.
- `AccessPolicyPropertiesTest`: drop the two default and binding cases. Add parameterized guard cases
  for both removed keys, each with a value and with `enabled` `true` and `false`.
- Grep every `application*.yaml` and test resource for the two keys and remove them.
- Acceptance: `mvn test -pl access-policy` is green, and a boot with `access-policy.owner-exempt: true`
  fails with the hint.

### Step 3: bypass-unauthenticated with a BYPASS decision source
- `SubjectResolutionFilter`: also publish whether a bearer token was presented, as a new attribute
  `TOKEN_PRESENTED_ATTR` (Boolean, `true` even when the token is then rejected). Add a static
  `tokenPresented(HttpRequest<?>)` returning `Optional<Boolean>` (empty when the filter has not run).
  Extend `SubjectResolutionFilterTest` (parameterized: none, valid, rejected, a `Basic` header).
  Assert `tokenPresented` per case: `false` for none, `true` for valid and rejected, and `false` for
  `Basic`, because `bearerToken()` finds no bearer token there, so a `Basic` request is bypassed.
- `AccessDecision`: add `Source.BYPASS` with factory `bypass(String reason)` (`permitted = true`,
  `policyUid = null`), and `Source.DEFAULT` with factory `defaultDecision(boolean permitted)` for a
  governed entity that carries no policy. Each gets a one-line Javadoc. Update `AccessDecisionTest`
  (parameterized over the factories: source, permitted, unaffected by fail-open).
- `PolicyEnforcingEntityRepository`:
  - Reduce the per-entity check to one `Mono<AccessDecision>` outcome (package-private `decide(...)`):
    a bypass, the default decision, or `Flux.concat(unreadable, carried).takeUntil(d -> !d.permitted()).last()`.
    This keeps today's short-circuit: the first denial is the outcome and stops further PDP calls.
    `get` filters on `AccessDecision::permitted`.
  - Bypass check right after the governed check: `properties.isBypassUnauthenticated()` and
    `tokenPresented(request).equals(Optional.of(false))` give `AccessDecision.bypass(...)` with no carrier
    walk and no PDP call, and the entity is returned unfiltered. Log the bypass at `DEBUG`. AP-18
    hooks the audit at this single outcome point, so leave a one-line comment there.
  - Update the class Javadoc: a tokenless request bypasses while `bypass-unauthenticated` is on.
- `PolicyEnforcingEntityRepositoryTest`: parameterized over `bypass-unauthenticated` and request kind
  (no token / rejected token / valid token / filter not run). Assert `decisionCache` interactions
  (none on bypass), the outcome's `Source` through `decide`, and that a rejected token with bypass on
  still reaches the PDP as `Subject.ANONYMOUS`. Existing anonymous cases need the attribute set
  explicitly (`withoutSubject` stays "filter not run").
- Acceptance: `mvn test -pl access-policy` is green.

### Step 4: observe mode
- `PolicyEnforcingEntityRepository.get`: when `properties.getMode() == Mode.OBSERVE`, compute the
  same outcome as in enforce, then emit the entity whatever the outcome. A non-permitting outcome is
  logged once at `INFO`: resource type and id, subject identity (or `anonymous`), source, policy uid
  and reason. Never log claims or the token. A bypass is not a would-be drop and is not logged at
  `INFO`. Use a named constant for the log message format.
- Update the class Javadoc with one line on observe.
- `PolicyEnforcingEntityRepositoryTest`: parameterized over `Mode` × verdict. Assert the same
  `decisionCache.decide(...)` invocations and arguments in both modes, the entity emitted in
  `OBSERVE` even on deny, empty in `ENFORCE` on deny, and fail-closed unreadable policies also
  observed rather than dropped. If the module already has a logback test dependency, capture the
  `INFO` line with a `ListAppender`. Otherwise skip the log assertion.
- Acceptance: `mvn test -pl access-policy` is green.

### Step 5: Owner exemption by policy — stub rule and AccessPolicyOwnerExemptionIT
- `access-policy/src/test/.../StubPolicyDecisionPoint.java` (test-jar): add
  `permitRelatedParty(String policyUid, String role, String partyId, String identity)`. It permits
  when the request's `resource.relatedParty` holds `{role, id: partyId}` and the subject identity
  equals `identity`, modelling a PAP that resolves the party's DID. It is checked before the
  `(uid, identity)` rules and cleared by `reset()`. Add cases to `StubPolicyDecisionPointTest`.
- `product-catalog/src/test/.../AccessPolicyOwnerExemptionIT.java` on `ProductSpecification`
  (governed by `ProductSpecificationPolicyCarrier`, with `relatedParty` in the model):
  - Fixture: a spec whose `authorizationPolicy` characteristic carries a catalog-scope policy with a
    `tmf:relatedParty` constraint (committed JSON under `product-catalog/src/test/resources/access-policy/`),
    and `relatedParty` `[{id: urn:ngsi-ld:organization:provider-a, role: provider},
    {id: urn:ngsi-ld:organization:customer-c, role: customer}]`. Write it through
    the injected `EntityRepository.createDomainEntity` (it passes through the decorator), so no
    organization entity has to exist on any backend. Cleanup through `getEntityType()` = the spec type.
  - Stub: `permitRelatedParty(uid, "provider", "urn:ngsi-ld:organization:provider-a", IDENTITY_A)`
    and `permitRelatedParty(uid, "provider", "urn:ngsi-ld:organization:customer-c", IDENTITY_C)`,
    with every other request denied by default. C is listed on the spec, but as `customer`.
  - Parameterized over caller: A (owner) gets `200`, B (another provider, not listed) gets `404` with
    the same body as a missing entity, and C gets `404`, which proves the role is matched and not just
    the id.
  - The recorded PDP request's `jsonInput.payload.resource` equals a committed fixture
    (`.../access-policy/owner-exemption-resource.json`, with both parties), which proves the
    relatedParty reaches the PDP.
  - Runs on every backend (no `BrokerOnly`), with `@BeforeEach` clearing the decision cache and
    resetting the stub, as in `AccessPolicyProductOfferingIT`.
- Acceptance: `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyOwnerExemptionIT -DskipTests`
  is green on the default broker and with `-Dbroker=postgresql`.

### Step 6: AccessPolicyBypassIT and AccessPolicySubjectResolutionIT completed
- `product-catalog/src/test/.../AccessPolicyBypassIT.java` on the UC-1 offering fixture
  (`/access-policy/uc1-product-offering-term.json`): parameterized over `bypass-unauthenticated`
  (`true`/`false`) × the stub's anonymous verdict (`permit(uid, null)` / `deny(uid, null, …)`), with
  requests made without an `Authorization` header. Set the property on the injected
  `AccessPolicyProperties` and restore it in `@AfterEach`. A `@BeforeEach` invalidates the decision
  cache (`cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll()`) and calls `pdp().reset()`,
  as `AccessPolicyProductOfferingIT` does; each case then applies its own stub rule after the reset.
  Every bypass-off case has the same DecisionKey (same uid, anonymous subject, same offering), so
  without this the `deny` case would read the `permit` case's cached verdict.
  - Bypass on: `200` whatever the verdict, and `pdp().requestCount() == 0`.
  - Bypass off: exactly one PDP request with no `identity`, and the status follows the verdict
    (`200`/`404`).
  - One extra case: bypass on with an **expired** token reaches the PDP as anonymous.
- `AccessPolicySubjectResolutionIT`: complete UC-9. Read a governed offering with tokens A, B and
  NONE against the settings `{bypass on, enforce}`, `{bypass off, enforce}` and `{bypass off, observe}`
  (properties flipped per case as above, the stub permitting A only). Assert the status per cell. In
  `observe`, assert that the recorded PDP requests equal those from `enforce` for the same caller and
  that the body for a denied caller equals the body for a permitted one. Between the `enforce` run and
  the `observe` run for a caller, copy the stub's recorded requests, then invalidate the decision cache
  (`cacheManager.getCache(DecisionCache.CACHE_NAME).invalidateAll()`) and `reset()` the stub and
  re-apply its rules; otherwise the second run is served from the cache and records no PDP request. Remove the class-Javadoc
  sentence saying these dimensions land with AP-09.
- Acceptance: both ITs and the existing `AccessPolicy*IT` are green with
  `mvn integration-test -pl product-catalog -Dit.test='AccessPolicy*IT' -DskipTests`, on the default
  broker and on postgresql.

### Step 7: Design docs say ownership and anonymous access are policy-level
Update `doc/access-policies/`:
- `ARCHITECTURE.md`: in § Bypass, replace the **Owner exemption** paragraph with the policy-level
  model (the PDP receives `relatedParty` and the provider writes the exemption with `tmf:relatedParty`).
  State the rejected-token rule, and drop `anonymous-decision` from the bypass-roles paragraph. In
  § Defaults and failure modes and in the YAML block, remove `owner-exempt` and `anonymous-decision`.
  Mark `observe` in rollout phase 2 (log at `INFO`, audit still phase 5). Note `Source.BYPASS`.
- `DECISIONS.md` AP-6: amend for the removed switches, with the reason (all access decisions belong
  to the ODRL-PAP; the TMForum API validates the token and enforces; the PAP gets what it needs).
- `TICKETS.md` AP-09: replace scope, acceptance criteria and tests with the ones in § Authority for
  diverging from the ticket description above, citing wistefan's decision on PR #20. In AP-21, replace "decided by `anonymous-decision`" with "decided by the PDP".
  Reword the owner-exemption bullets in AP-23 (writes) and AP-11 ("does not hide its own products
  from the owner") to "by policy".
- `USE_CASES.md` UC-7 (preconditions: a policy with `tmf:relatedParty`, no `owner-exempt`), UC-9 and
  UC-10 step 3.
- `POLICY_EXAMPLES.md`: add an owner-exemption ODRL example (an `odrl:or` of the business constraint
  and `tmf:relatedParty` `odrl:eq` the provider), and show `id` next to `did` in § What the PDP
  receives, matching the Step 1 fixture.
- `AGENTS.md`: one line under Key Conventions. The decorator's outcome is a single `AccessDecision`
  per entity (`Source.BYPASS`/`DEFAULT`/`POLICY`/…), and owner exemption is policy-level through
  `PolicyCarrier.relatedParties`.
- Acceptance: no remaining mention of `owner-exempt` or `anonymous-decision` as a live setting
  (`git grep -n "owner-exempt\|anonymous-decision"` only hits "removed" notes), and the intra-doc
  anchors still resolve.
