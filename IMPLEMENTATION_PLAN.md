# Implementation Plan: TMForum - Access Policies - 24 - A plain access policy as a schema extension

## Overview
Replace the scoped, two-policy model with one opaque `accessPolicy` per governed entity: a top-level schema
extension on `ProductOffering`, `ProductSpecification`, `ServiceSpecification`, `Catalog` and `Category`, forwarded
to the PDP untouched and keyed by its canonical hash. ODRL `action` (`read` / `use`) replaces `dspace:scope` as the
discriminator. The enforcement engine (composition walk, container index, page refill, audit, observe/enforce,
fail-open/closed) stays as it is. This ticket changes the input format only.

## Decisions taken by this plan (recorded in `DECISIONS.md` AP-11, Step 8)

1. **`scope` leaves `ValidationRequest.Payload`.** `protocol: "tmf"` and `action` carry the purpose. A
   PAP with rules keyed on scope can configure `access-policy.pdp.request-scopes` (map action -> scope string, empty
   by default). The field is sent only for an action that has an entry.
2. **The binding decides the purpose, never the body.** `CarriedPolicy` gains a `binding`
   (`PolicyBinding.ACCESS_POLICY` | `PolicyBinding.LEGACY_VISIBILITY`). A legacy binding (the `authorizationPolicy`
   characteristic, or a term's `accessPolicy`) is a visibility policy: it is consulted for `read` and skipped for
   `use`. The new top-level `accessPolicy` is consulted for both.
3. **`use` asks the entity's plain policy, not its containers** (the ticket's "asking the entity's plain access
   policy with `action: use`"). At `use`, `PolicyResolver` consults the offering's own top-level policy plus the
   policies of the non-container entities it is composed of (e.g. its `ProductSpecification`), without legacy
   bindings. **Containers are excluded by type, not by link direction.** `Walk.childHeld` is not enough: it only
   excludes paths that crossed a link found through the container index, while the offering's own `category` refs
   (`ProductOfferingPolicyCarrier.composedOf`) and each category's `parentId` (`CategoryPolicyCarrier.composedOf`)
   are ordinary composed links. So at `use` the walk never enters an entity of a container type
   (`PolicyCarriers.containerTypes()`, today `Catalog` and `Category`), whichever link reaches it, and never asks
   the container index. A category referenced from `offering.category`, its `parentId` chain and every catalog are
   therefore left out, and so is anything reachable only through them. That also covers their failures: an
   unreadable or too-deep category reached over `offering.category` is not visited by the `use` resolution and
   records no `UnreadablePolicy` there (today it sets `childHeldUnreadable` at `contract.negotiation` too).
   **This removes only the containers' `use` evaluation, not their effect on orders.** The order and quote paths
   read the offering through the `read` gate first (reference validation through
   `PolicyEnforcingReferenceReadRepository`, and `ContractPolicyCheck.contractCheckFor` through
   `entityDecorator.gatedOrUnavailable`, which skips hidden ids), and that gate resolves at `read`, containers and
   their failures included. So a container whose `read` policy hides the offering from the caller, or an unreadable
   or too-deep category (fail-closed, a too-deep container even under `fail-open`), still makes the order or quote
   `400` exactly as today; the container fail-closed rules keep applying to every read, the order's included. A
   *missing* category is a confirmed absence and restricts nothing at either action (`PolicyResolver.visit`), as
   today. What goes away is a container's `use` rules gating an order of an offering it lets the caller see, and an
   unreadable container being recorded a second time at `use`. Leaving a container out cannot widen access: an
   offering without own or composed policy falls back to the default decision at `use`, exactly as today.
   `ContractPolicyCheck` keeps its resource-side refusal, but `subjectSideOnly` only looks at the rules that can
   apply to a `use` request: `permission`, `prohibition` and `obligation` entries whose `action` is absent, not a
   plain string (an object, an array, anything unparseable: conservatively applicable), or `use` / `odrl:use` /
   `http://www.w3.org/ns/odrl/2/use` (keys and values resolved with the detector's prefix/context handling).
   Policy-level keys outside the rule arrays (a policy-level `target`, `inheritFrom`) apply to every rule and are
   still checked. A `read` rule with a UC-7 owner clause or a `dspace:scope` target refinement therefore no longer
   makes the policy unorderable. This is ODRL vocabulary, not DSP, so Step 5's guard is unaffected. Consequence,
   recorded in AP-11: an orderable offering's own and composed policies must grant `use` (ODRL default deny at the
   PDP), and a container's `use` rules (a catalog's, or a category's reached over `offering.category`), which today
   could gate orders at `contract.negotiation`, no longer do. A container that hides the offering at `read`, and an
   unreadable or too-deep category, still refuse the order through the `read` gate (see above).
   **PDP assumption.** From Step 4 on the whole body reaches the PDP at `use`, `read` rules included, and a `read`
   rule may constrain the resource (UC-7 owner clause), which at `use` is the caller-written order or quote. Skipping
   those rules in `subjectSideOnly` is sound only because the plan requires the PDP to answer a request with action
   `a` from rules whose action is `a` or broader than `a`, never from a narrower one. Both exact action matching and
   ODRL's `includedIn` hierarchy (`read` is `includedIn` `use`, so a `read` rule never answers a `use` request)
   satisfy it. A PDP that ignores `action`, or lets a narrower rule answer a broader request, does not: it cannot
   express UC-2 either, and it would let a caller shape the resource a `read` rule checks. AP-11 and
   POLICY_EXAMPLES § Actions state this requirement for every PDP behind this API (the connector's included).
4. **Dual-read precedence:** none is needed. Both bindings are collected, equal bodies collapse by hash, and
   different bodies must both permit. A legacy binding can only narrow access. **Order:** the binding/action filter
   runs first, the digest collapse second, so a body present under both bindings survives at `use` via its
   `ACCESS_POLICY` entry (and, with `legacy-bindings=false`, at every action). When the same digest survives
   twice, the `ACCESS_POLICY` entry's location and label are kept.
5. **Legacy read-compat** is gated by `access-policy.legacy-bindings` (default `true`, deprecated, with a WARN at
   startup while it is on). Carriers always emit legacy policies tagged `LEGACY_VISIBILITY`. The property is
   applied at resolution, per call, so cached `CompositionNode`s do not depend on it.
6. **Audit:** `AccessAuditRecord.scope` becomes `action` (`read`/`use`). The same field rename applies to the
   list summary and the logging sink's structured fields. Everything else in the audit is unchanged. Log
   consumers see the change: the key `scope` with `catalog`/`contract.negotiation` becomes the key `action` with
   `read`/`use`, so a SIEM query or alert on `scope` must be updated on deploy (Step 8's upgrade procedure and AP-11).
7. **Schema location:** `extension-schemas/tmf-access-policy.json` (draft 2020-12, `accessPolicy: {type: object}`,
   `required` absent). When an entity needs another extension too, its own schema must `allOf` this one. The
   migrator never overwrites a foreign `@schemaLocation`.
8. **Visibility consequence of opaque bodies (Step 4).** Today `ScopedPolicyResolution.narrow` returns null for
   a body with no rule scoped `catalog`, so at `read` that body has no effect and the default decision applies.
   From Step 4 on the whole body is sent at `action: read`, on every binding, legacy ones included (they are read
   at `read` while `legacy-bindings` is on). A body without a `read`-applicable permission (an EDC-style term
   `accessPolicy` with only `odrl:use` permissions, an `authorizationPolicy` holding only `contract.negotiation`
   rules, a top-level policy with only `use` rules) then hides its entity under ODRL default deny, from the deploy
   on and before any migration. Equally, a body the previous release rejected as unreadable (fail-closed) is
   forwarded whole and may start to permit. The plan does not soften this in the engine (that would bring back a
   body-reading switch); it is made visible before deploy instead: Step 7's dry run flags both cases, and Step 8's
   upgrade procedure and AP-11 tell operators to add a `read` permission wherever the entity should stay visible.
   Whether a body without a `read` rule really hides its entity depends on the PDP's action matching (Decision 3):
   under exact matching it does; under ODRL's hierarchy a `use` permission also grants `read`, so a `use`-only body
   stays visible. `hidden-on-deploy` is therefore a conservative heuristic, not a certainty: it is certain for a
   body with no `read`-, `use`- or action-less permission, and qualified "only under exact action matching" for a
   body whose only applicable permissions are `use`.
9. **Not taken:** a typed `accessPolicy` field in the OpenAPI specs under `api/tm-forum/` (it diverges from TMF and
   would touch 21 modules' codegen plus all-in-one's 24 executions). There is also no bridge for `contractPolicy`.

## Steps

### Step 1: Ship the `tmf-access-policy.json` schema and serve it to the ITs
- Add `extension-schemas/tmf-access-policy.json`: `$schema` draft 2020-12, `type: object`, `properties.accessPolicy:
  {type: object}`, no `required`, `additionalProperties` not restricted. Its `$id` must be stable; use the raw
  GitHub URL of the file on `main` and record it as the production default in Step 8's docs.
- Add the same body as key `tmf-access-policy.json` to the `schema-provider` ConfigMap in
  `k3s/schema-provider/static-fileserver.yaml`, served at `http://localhost:3000/schemas/tmf-access-policy.json`.
  Keep `entity-access-policy-schema.json` and `product-offering-term-policy-schema.json` for now, because existing
  ITs use them. Steps 2 and 4 move the ITs over, and Step 6 deletes `entity-access-policy-schema.json`. It keeps
  `product-offering-term-policy-schema.json`, because that schema admits `contractPolicy` and `accessPolicy` on a
  term, which the legacy-binding and `contractPolicy`-ignored ITs need.
- Add a unit test in `common` (e.g. `common/src/test/.../accesspolicy/AccessPolicySchemaTest`). It parses the
  repo file and the ConfigMap entry (read the YAML with the Jackson YAML module, or with the SnakeYAML that Micronaut
  already brings) and asserts that the two are equal JSON, that `required` is absent, and that `accessPolicy` is an
  object. Use a parameterized test for "accepts `{accessPolicy:{}}`", "accepts no `accessPolicy`" and "accepts
  extra keys" if a JSON-schema validator is already on the test classpath (`common` uses one for `@schemaLocation`
  validation). Reuse it, and do not add a new one.
- Acceptance: `mvn test -pl common` is green, and the ConfigMap serves the file. Nothing else changes.

### Step 2: One top-level `accessPolicy` binding on every governed type; `contractPolicy` no longer read
- `access-policy`: add `PolicyBinding` enum (`ACCESS_POLICY`, `LEGACY_VISIBILITY`). Change `CarriedPolicy` to
  `(String location, Object value, PolicyBinding binding)`. There is **no 2-arg constructor and no null default**:
  the compact constructor rejects a null `binding` (`Objects.requireNonNull`), so a re-wrap that forgets the
  binding fails loudly instead of silently promoting a legacy policy to `ACCESS_POLICY` (which would make it gate
  `use`). Every place that rebuilds a `CarriedPolicy` passes `policy.binding()` through: `PolicyResolver.walk` (the
  location prefixing, today `new CarriedPolicy(prefixed(id, policy.location()), policy.value())`),
  `PolicyResolver.stored`, `CompositionNode.of` and `PolicyValues`. A `CompositionNode` cached by the previous
  release (no `binding`, and still holding `contractPolicy` entries) is never read: version the `CompositionCache`
  entry keys (a named constant such as `KEY_VERSION = "v2"`). Extend `CompositionNodeSerializationTest` with the
  binding round trip for both values and with an old-format node, which must fail to bind rather than default.
- `common/src/main/java/org/fiware/tmforum/common/accesspolicy/PolicyValues.java`: add
  `ownAccessPolicies(List<UnmappedProperty>, ObjectMapper)`, which returns the top-level `accessPolicy` entries as
  `CarriedPolicy` with binding `ACCESS_POLICY`, and a `legacy(...)` variant that tags `LEGACY_VISIBILITY`. Fix its
  Javadoc ("on an offering term" is no longer the binding).
- `product-shared-models/.../product/OwnAccessPolicyCarrier.java`: delegate to `PolicyValues.ownAccessPolicies`.
  Make `ProductOfferingPolicyCarrier` and `ProductSpecificationPolicyCarrier` extend it (or call the helper) for the
  top-level binding. Delete `CONTRACT_POLICY`, `POLICY_PROPERTIES` and every `contractPolicy` read.
  `ProductOfferingPolicyCarrier` keeps reading `productOfferingTerm[i].accessPolicy`, on any term name as today, but
  tagged `LEGACY_VISIBILITY`. `ProductSpecificationPolicyCarrier` keeps the `authorizationPolicy` characteristic
  tagged `LEGACY_VISIBILITY`.
- `service-shared-models/.../service/ServiceSpecificationPolicyCarrier.java` and `CharacteristicPolicyValues.java`:
  the same treatment. The top-level binding comes from `PolicyValues` (service-shared-models cannot see
  `OwnAccessPolicyCarrier`), and the characteristic is tagged `LEGACY_VISIBILITY`.
- `AccessPolicyProperties`: add `legacy-bindings` (boolean, default `true`). `AccessPolicyConfigurationGuard` logs
  a deprecation WARN at startup while it is `true`. The filtering itself happens in Step 3/4. In this step the scoped
  resolution still applies to every carried policy, so legacy and new bindings behave identically.
- Existing ITs that put `contractPolicy` on a term (`AccessPolicyOrderingIT`, `AccessPolicyQuoteIT`,
  `AccessPolicyProductOfferingIT`, `ProductOfferingPolicyRoundTripIT`, and the fixtures under
  `product-catalog/src/test/resources/access-policy/`) move their contract rules into a top-level `accessPolicy`
  pointing at `tmf-access-policy.json`. In this step that policy still carries `dspace:scope`. Adapt fixtures only
  as far as needed to stay green.
- Tests: `ProductOfferingPolicyCarrierTest`, `ProductSpecificationPolicyCarrierTest`,
  `ServiceSpecificationPolicyCarrierTest`, `CatalogAndCategoryPolicyCarrierTest`: parameterized over the five types
  for "top-level `accessPolicy` is read with binding `ACCESS_POLICY`", plus "legacy binding is tagged
  `LEGACY_VISIBILITY`" and "a `contractPolicy` on a term yields nothing". Both `PolicyViewCoverageTest`s still pass.
  `PolicyCarrierTest` and `PolicyCarriersTest` are adapted to the new `CarriedPolicy` arity.
- Acceptance: `mvn test -pl access-policy,common,product-shared-models,service-shared-models -am` is green, and
  `git grep -nw contractPolicy -- '*/src/main/*'` finds nothing (`-w` so `contractPolicyCheck` does not match; the
  pathspec needs the trailing `/*`, since `'*/src/main'` matches no file and passes vacuously). That includes the
  Javadoc of `OwnAccessPolicyCarrier` (`:19`) and `ProductOfferingPolicyCarrier` (`:21`), which are rewritten to
  name only the bindings that are read. Step 7's migrator later reads `contractPolicy` under
  `data-migrator/*/src/main` to report it; from then on the check excludes `data-migrator`.

### Step 3: Replace `PolicyScope` with `PolicyAction` across the engine (wire-preserving)
- Add `PolicyAction` enum (`READ("read")`, `USE("use")`) in `access-policy`. Replace every `PolicyScope` parameter
  with it: `PolicyCarrier.resolve`, `PolicyCarriers.resolve`, `PolicyResolver.resolve/resolveListed/union/
  isContainerHeldOnly`, `PolicyDecider.decideOn/decide` (the separate `String action` parameter collapses into it;
  remove `ACTION_READ`/`ACTION_USE` in favour of the enum), `PolicyEnforcingEntityRepository`,
  `ContractPolicyCheck`, `ListAudit`, `AccessAuditRecord` (`scope` -> `action`, also in `ListSummary`) and
  `LoggingAccessAuditSink` (structured field `scope` -> `action`).
- `ScopedPolicyResolution.resolve(carried, own, action)` keeps its current narrowing for now. It maps the action to
  the scope string internally (`READ` -> `catalog`, `USE` -> `contract.negotiation`) and drops `LEGACY_VISIBILITY`
  policies for `USE`, and for every action when `legacy-bindings` is `false`. This binding filter runs before any
  collapse (Decision 4). The property is read per call through `AccessPolicyProperties`, so pass the flag in from
  `PolicyResolver`/`PolicyCarrier.resolve`.
- At `USE` the walk leaves containers out by type (Decision 3). `Walk` carries the action. At `USE`, `next` asks
  the container index for nothing (`containers` returns an empty list, so the index is never fetched), and `walk`
  skips a step whose reference type is a container type before it marks it visited, reads it, or checks its depth.
  Add `PolicyCarriers.isContainerType(Class<?>)` over `containerTypes()` for that check. So `walk.carried`,
  `walk.unreadable` and `childHeldUnreadable` at `USE` hold only the root and its non-container composition, and
  `union` resolves them as at `READ`. `isContainerHeldOnly` is false at `USE` by construction, and is only computed
  for `READ`. At `READ` the walk is unchanged, and the index is still fetched at most once per decision.
- `ValidationRequest.of(policy, action, resource, subject, scope)` takes the scope as an optional (nullable) value.
  `AccessPolicyProperties.Pdp` gets `request-scopes` (`Map<String,String>`), and `DecisionCache` looks it up per
  action. In this step the defaults are `read: catalog` and `use: contract.negotiation`, so the wire request is
  unchanged.
- `DecisionKey.of` includes the sent scope only when it is present. `CursorMemo.key` drops `SCOPE` (`:86`) and keeps
  `ACTION`.
- Delete `PolicyScope`.
- Tests: adapt `DecisionKeyTest`, `CursorMemoTest`, `DecisionCacheTest`, `PolicyResolverTest`,
  `PolicyResolverContainerTest`, `PolicyEnforcingEntityRepositoryTest`, `ContractPolicyCheckTest`,
  `AccessAuditRecordTest`, `LoggingAccessAuditSinkTest`, `ListAuditTest` and `ValidationRequestSerializationTest`
  (the fixtures in `access-policy/src/test/resources/pdp/` are unchanged, which proves the wire is identical). Add
  a parameterized `ScopedPolicyResolutionTest` case for "legacy binding is dropped for `USE`" and "dropped for every
  action with `legacy-bindings=false`".
  Add `PolicyResolverContainerTest` cases, parameterized over the path that reaches the container: a catalog
  listing the offering (container index), a category in the offering's own `category` list, and that category's
  `parentId` parent. For each, a `read`-only (in this step: `catalog`-scoped) container policy is not consulted at
  `USE` and still is at `READ` (the subject it denies is hidden). Add the failure cases: an unreadable and a
  too-deep category over `offering.category` record no `UnreadablePolicy` at `USE` and still do at `READ`, a missing
  one records none at either action, and at `USE` the container index is never fetched. These are
  resolution-level assertions only; order outcomes are Step 6's.
  Add a `PolicyResolverTest` case for the re-wrap: an offering composed of a `ProductSpecification` whose
  `authorizationPolicy` characteristic (`LEGACY_VISIBILITY`) reaches the union with its binding intact, so it is
  dropped at `USE` and kept at `READ` (and dropped at both with `legacy-bindings=false`).
- The behaviour changes in this step are that legacy bindings stop gating `use` (Decision 2) and containers stop
  gating `use` (Decision 3). They affect only ITs that relied on contract-scoped rules inside an
  `authorizationPolicy` characteristic or on a catalog/category. Move those rules to the offering's top-level
  binding.
- Acceptance: `mvn test -pl access-policy -am` and the shared-models tests are green, and the existing ITs pass
  apart from the audit field rename in `AccessPolicyAuditIT` and the legacy case above.

### Step 4: Opaque policies keyed by canonical hash; delete the scope machinery
- Rewrite `ScopedPolicyResolution` as `PolicyResolution`, and rename the test to `PolicyResolutionTest` (this is
  the ticket's "`ScopedPolicyResolutionTest` (rewritten)"). For each carried policy:
  - A null entry stays `UnreadablePolicy` (`NULL_CARRIED_POLICY`), and so does a non-object (`NOT_AN_OBJECT`).
    These are the only body-level unreadable reasons that remain.
  - First apply the binding/action filter from Step 3 (drop `LEGACY_VISIBILITY` for `USE`, and for every action
    with `legacy-bindings=false`).
  - Then keep every remaining policy whole, keyed by `CanonicalJson.policyDigest(policy)`, in carried order. An
    equal digest collapses; when an `ACCESS_POLICY` and a `LEGACY_VISIBILITY` entry share a digest, the
    `ACCESS_POLICY` one's location and label are kept.
  - Delete `DSPACE_SCOPE`, `SCOPE`, `KNOWN_SCOPES`, `TRANSFER_PROCESS_SCOPE`, `WRONG_SCOPE_IRI`, `SCOPE_GIVEN_TWICE`,
    `UNREADABLE_SCOPE`, `UNKNOWN_SCOPE`, `MISPLACED_SCOPE`, `SCOPE_LEFT_OPERAND`, `UNREADABLE_LEFT_OPERAND`,
    `checkNested`, `narrow`, the uid reader as a control input, `CONFLICTING_UID`, the `own` parameter and the
    context and keyword checks (`UNTRUSTED_CONTEXT`, `VOCAB_CONTEXT`, `UNINTERPRETED_KEY`, `KEYWORD_NOT_ALLOWED`,
    `RULE_NOT_OBJECT`, `KEYWORD_ONLY_RULE`, `INHERITED_RULES`). The body is opaque.
- Add an audit label. `ResolvedPolicies.policies` becomes an ordered map from digest to a small record
  `ResolvedPolicy(String label, Map<String,Object> body)`, or carry the label alongside. The label is the literal
  value of a top-level `odrl:uid`, `uid`, `@id` or `http://www.w3.org/ns/odrl/2/uid` key when it is a string, else
  the digest. It feeds `AccessDecision.policyUid` and the audit, and nothing else. Update the Javadoc of
  `ResolvedPolicies` (no "at one scope", no "keyed by odrl:uid").
- `PolicyResolver`: remove `Walk.own` and the conflicting-uid hint message (`:52`). `childHeld` and `containerHeldOnly`
  stay as they are (both only matter at `READ`), and so does Step 3's container pruning at `USE`. `UnreadablePolicy.failClosed` stays, because `ContractPolicyCheck` and the container index still
  use it.
- `DecisionKey`: drop the `UID` part. The policy digest already identifies the body, so a label change cannot split
  a cache entry.
- Flip the `request-scopes` default to empty, so `scope` is omitted from the PDP request. Update the fixtures under
  `access-policy/src/test/resources/pdp/` (no `scope`), and add one fixture with a configured scope.
- `ContractPolicyCheck`: Javadoc and `RESOURCE_SIDE_POLICY` text lose "contract.negotiation" and
  "dspace:membershipType" (say "subject attributes only"). The 403 and the fail-closed refusal stay. `subjectSideOnly`
  now asks `ResourceConstraintDetector` about the `use`-applicable rules only (Decision 3): add
  `ResourceConstraintDetector.constrainsResourceFor(policy, PolicyAction)`, which checks the policy-level keys plus
  the rules whose `action` is absent, not a plain string, or `use` in compact, prefixed or expanded form. Keep
  `constrainsResource(policy)` for `DecisionKey`, which is action-independent. The rule/action matcher is one
  public static method on the detector itself, `ResourceConstraintDetector.applicableRules(policy, PolicyAction,
  Vocabulary)` (`read` matched like `use`), so the JSON-LD expansion it needs (`JsonLdKeys`) never leaves the
  detector, and the detector and Step 7's migrator share the same code. There is no separate `PolicyActions`
  class. `Vocabulary` is a public record nested in the detector holding the whole expansion vocabulary: `prefixes`
  **and** `trustedRemoteContexts` (Step 5 adds the subject-side operands and namespaces). In this step
  `Vocabulary.DEFAULTS` is built from today's `JsonLdKeys` constants; Step 5 moves the defaults into
  `AccessPolicyProperties` and builds the record from configuration.
- Behaviour change in this step (Decision 8): a body without a `read`-applicable permission now hides its entity at
  `read`, and a body the old resolver rejected as unreadable is now forwarded. ITs whose fixtures relied on
  `narrow` dropping a body at `read` get an explicit `read` permission.
- Update the existing ITs and fixtures. Policies drop `dspace:scope`, UC-2 becomes one policy with an unconstrained
  `read` permission and a constrained `use` permission, and the old schema keys move to `tmf-access-policy.json`.
  This touches `AccessPolicy*IT` in product-catalog, `AccessPolicyOrderingIT`, `AccessPolicyQuoteIT`,
  `AccessPolicyDocumentSpecificationIT` and `ServiceSpecificationPolicyRoundTripIT`. Update the stub PDP's
  scope-based rules (`StubPolicyDecisionPoint` in the access-policy test-jar) to key on action.
- Tests (parameterized where possible): `PolicyResolutionTest` covers a body with `dspace:scope` as a rule key, as
  a `leftOperand`, and inside an `odrl:target` refinement, each forwarded byte-equal (canonically) with no
  unreadable. It also covers equal bodies on two paths -> one entry, different bodies -> two entries (and with a
  `PolicyDeciderTest`/`DecisionCacheTest`: either one denying denies, and a deny on the first stops the second PDP
  call), the label from `odrl:uid`/`@id` versus the digest fallback, and null or non-object -> unreadable. It also
  covers the same body under both bindings: resolved for `USE` (and for `READ` with `legacy-bindings=false`) it
  still yields one policy, with the `ACCESS_POLICY` location. Also update `PolicyResolverTest`,
  `PolicyResolverContainerTest`, `DecisionKeyTest` and `ValidationRequestSerializationTest`.
- `ContractPolicyCheckTest`, parameterized: a read-only catalog policy does not block an order; a `read` rule with a
  UC-7 owner clause does not block an order; a `dspace:scope` target refinement on a `read` rule yields no
  unreadable at `use`; a `use` permission with a resource-side constraint is still refused fail-closed (also under
  `fail-open`); a rule without `action`, or with an object/array `action`, and a policy-level `target` are still
  checked. `ResourceConstraintDetectorTest` gets the matching `constrainsResourceFor` cases.
- Update the `AGENTS.md` line on `ScopedPolicyResolution` ("uid keying, conflicting-uid -> UnreadablePolicy").
- Acceptance: the full unit build is green, and the product-catalog, product-ordering-management, quote,
  service-catalog and document-management ITs pass on orion-ld.

### Step 5: `ResourceConstraintDetector` vocabulary as configuration; `JsonLdKeys` private to it; vocabulary guard
- Add `access-policy.resource-constraints.*` to `AccessPolicyProperties` (or a nested `ResourceConstraints` class):
  - `subject-side-operands` (`Set<String>`). The default is today's `SUBJECT_SIDE_IRIS`
    (`https://w3id.org/dspace/2024/1/membershipType`, `.../scope`, `http://www.w3.org/ns/odrl/2/spatial`), plus
    the `VC_NAMESPACE` prefix rule, kept as `subject-side-namespaces` with default `https://w3id.org/fiware/dsc/vc#`.
  - `prefixes` (`Map<String,String>`). The default is `JsonLdKeys.DEFAULT_PREFIXES` (`vc`, `dspace`, `odrl`).
  - `trusted-remote-contexts` (`Set<String>`). The default is `JsonLdKeys.TRUSTED_REMOTE_CONTEXTS`, which holds
    the DSP context URL.
  
  Every default is a named `DEFAULT_*` constant in one place, `AccessPolicyProperties`. These are the only
  occurrences of `dspace` and `w3id.org/dspace` under `access-policy/src/main`. `AccessPolicyConfigurationGuard`
  validates that each prefix value and operand is an absolute `http(s)` IRI.
- `ResourceConstraintDetector` becomes a `@Singleton` gated by `access-policy.enabled`, reading the properties.
  `DecisionKey.of` takes the detector's boolean (or the detector) from `DecisionCache`, and `ContractPolicyCheck`
  injects it. `JsonLdKeys` loses its `DSPACE_*`, `ODRL_CONTEXT` and `DEFAULT_PREFIXES` constants (the prefix table
  comes in as a parameter of `collectContexts`) and becomes a private static nested class of
  `ResourceConstraintDetector` (no ArchUnit-rule alternative: Step 4 already made the detector the only caller).
  The public surface stays `ResourceConstraintDetector.applicableRules(policy, action, Vocabulary)` and the
  `Vocabulary` record, which now also carries `subjectSideOperands` and `subjectSideNamespaces`. A static
  `Vocabulary.of(AccessPolicyProperties.ResourceConstraints)` builds it from configuration, and the singleton
  holds the one built at startup, so the running detector and the migrator expand a body the same way for the same
  configuration.
- Add the vocabulary guard test (`access-policy/src/test/.../architecture/DspVocabularyGuardTest`). It walks every
  file under `access-policy/src/main` (java and resources), and asserts that `dspace`, `w3id.org/dspace` and
  `transfer.process` (case-insensitive) occur only on the `DEFAULT_*` constant lines of `AccessPolicyProperties`.
  Parameterize it over the three strings.
- Tests: `ResourceConstraintDetectorTest` keeps today's cases on the defaults (parameterized). Add new cases for "a
  configured operand is subject-side", "a removed default is resource-side again" and "a configured prefix
  expands", plus parameterized `applicableRules` cases on one body whose `use`/`read` actions are written compact,
  with a configured prefix, expanded, and under a trusted remote ODRL `@context` (each resolves the same rules)
  and under an untrusted remote context (handled as the detector handles it today, the same for both callers). Add binding defaults to `AccessPolicyPropertiesTest`, guard rejections, and `DecisionKeyTest`/
  `ContractPolicyCheckTest` with the injected detector.
- Acceptance: `mvn test -pl access-policy` is green, and the guard test fails if a stray `dspace` is added to main.

### Step 6: Acceptance ITs for the new model on all three storages
- `AccessPolicyProductOfferingIT`, `AccessPolicyCatalogAndCategoryIT`, and a new or extended spec IT in
  product-catalog/service-catalog: a top-level `accessPolicy` (with `@schemaLocation` pointing at
  `http://localhost:3000/schemas/tmf-access-policy.json`) governs `GET`, list and reference reads of
  `ProductOffering`, `ProductSpecification`, `ServiceSpecification`, `Catalog` and `Category`. Use a
  `@ParameterizedClass` or parameterized tests over the types where the fixtures allow it.
- `AccessPolicyOrderingIT` and `AccessPolicyQuoteIT`: UC-2 as one policy (`read` unconstrained, `use` constrained).
  The offering is visible, and the order or quote is `403` for a non-member and created for a member. A term
  carrying `contractPolicy` with a denying body has no effect on any read or order. A legacy term `accessPolicy`
  governs reads and not orders. With `access-policy.legacy-bindings=false` it governs nothing.
- `dspace:scope` pass-through: a policy with `dspace:scope` as a rule key, as a `leftOperand` and in an
  `odrl:target` refinement of its `read` rule reaches the stub PDP unchanged, on a read and on an order. Assert on
  the stub's recorded request body and on the absence of an `UNREADABLE` audit record.
- Containers at `use`, parameterized over the three paths that reach a container: a catalog listing the offering,
  a category in the offering's own `category` list, and that category's `parentId` parent. Two parts, because
  the order and quote paths read the offering through the `read` gate before the `use` check (Decision 3):
  (a) the container's policy permits subject S at `read` and has no `use` permission (and, as a second case, a
  `use` permission denying S). The order and quote are created for S when the offering's own policy grants S
  `use`. This proves the container is not asked at `use`. (b) A container whose `read` policy denies S, an
  unreadable category and a too-deep category in `offering.category` each still make S's order and quote `400`, as
  today, because the read gate hides the offering. A missing category in `offering.category` does not affect the
  order.
- Composition: two equal policies over different paths make one PDP call (stub request counter), and two different
  ones both apply, with either one denying denying.
- Round trip: `ProductOfferingPolicyRoundTripIT` and `ServiceSpecificationPolicyRoundTripIT` write and read back
  the top-level `accessPolicy` byte-equal. Run them with `-Dbroker=orion-ld`, `-Dbroker=scorpio` and
  `-Dbroker=postgresql`, and fix any adapter-specific `@schemaLocation`/`additionalProperties` gaps found.
- Remove the now-unused `entity-access-policy-schema.json` key from `k3s/schema-provider/static-fileserver.yaml`.
  Keep `product-offering-term-policy-schema.json`, with a comment that the legacy-binding and
  `contractPolicy`-ignored ITs need it (it admits both keys on a term).
- Regression: `AccessPolicyDefaultsIT` (enabled unset: no beans, unchanged responses), `AccessPolicyPaginationIT`,
  `AccessPolicyAuditIT`, `AccessPolicyCompositionIT` and `AccessPolicyCursorMemoIT` all stay green.
- Acceptance: the listed ITs pass on orion-ld, scorpio and postgresql (with `-Dcache=redis` once for the
  composition cache key-version change).

### Step 7: `data-migrator` command moving legacy bindings to the top-level `accessPolicy`
- Add a picocli subcommand `migrate-access-policies` to `data-migrator/postgresql-migrator`. It reuses
  `Application`, `MigrationContexts` and `EntityTypeRegistry`. A separate module would duplicate that
  infrastructure. Use `--storage broker|postgresql`, plus `--dry-run` (the default) and `--apply`.
  `--remove-legacy` is off by default and only ever removes the `authorizationPolicy` characteristic. A term's
  `accessPolicy` is never removed, because `fdsc-edc` still reads it as the EDC access policy (the ticket keeps that
  duplication deliberately). The README and AP-11 say so.
- The dry run is meant to run against the live storage **before** the new API version is deployed (it only reads),
  so the visibility and orderability flags below arrive in time.
- Run it with `access-policy.enabled=false`, so reads are unfiltered. For every `ProductOffering`,
  `ProductSpecification` and `ServiceSpecification`:
  - Collect its legacy bodies: term `accessPolicy` entries and `authorizationPolicy` characteristic values.
    Ignore `contractPolicy`, but report it, because its rules are lost.
  - If there is none, skip.
  - If the distinct canonical bodies number more than one, skip and report "manual merge needed". An entity
    carries exactly one plain policy, and the migrator never merges ODRL bodies.
  - If the entity already has a top-level `accessPolicy`, skip when it is canonically equal and report a conflict
    otherwise.
  - If `@schemaLocation` is absent, set it to the configured schema URL (option `--schema-location`, default the
    URL from Step 1). If it is present and different, skip and report "custom schema: must allOf
    tmf-access-policy.json".
  - Otherwise write the top-level `accessPolicy` with the body verbatim. With `--remove-legacy`, remove the
    `authorizationPolicy` characteristic in the same write; term `accessPolicy` entries always stay.
- Writes must not fire TMForum events or outbox rows. The migrator calls the adapter's `updateDomainEntity`
  (`PostgresEntityRepository`, `NgsiLdBaseRepository`) directly: neither writes an outbox row or fires an event
  (events come only from `AbstractApiController`, outbox rows only from `updateWithEvent`). No new write path is
  needed; `importDomainEntity` is insert-only and is not used.
- The write is a **partial** domain object of the entity's class carrying only the id, the new top-level
  `accessPolicy` and, when it was absent, `@schemaLocation`, never the whole entity read back. Both adapters write
  only the carried attributes (Postgres `DocumentMode.CARRIED_ATTRIBUTES`; the broker PATCHes them, or replaces
  just those with `replaceOnUpdate`), so an API PATCH landing between the migrator's read and write survives. The
  remaining window is limited to the attributes the migrator itself writes, which it has just read as absent.
  Under `--remove-legacy` the partial object also carries the `productSpecCharacteristic`/
  `specCharacteristic` list without the `authorizationPolicy` entry; that list is written whole, so a
  concurrent change to it would be lost. The runbook therefore requires a write freeze on specifications for an
  `--apply --remove-legacy` run (plain `--apply` needs none). The command is idempotent, so a second
  `--apply` run reports zero changes. On `--storage broker` the broker still notifies its own NGSI-LD
  subscriptions (`NgsiLdEventHandler`, `POST /callback`); that cannot be suppressed from the migrator, so the
  runbook states that NGSI-LD subscribers may see the update.
- The report lists, per entity, the action (`migrated`, `skipped-*`, `conflict`, `contract-policy-dropped`) and a
  final summary. Every migrated policy now also governs `use` (Decision 3), so the report flags each migrated
  entity "now governs orders: add a `use` permission if it should stay orderable". It also flags (without
  writing) each offering/spec whose existing top-level `accessPolicy` has no `use`-applicable permission, since
  that entity becomes unorderable once deployed.
- Visibility flags (Decision 8, flag-only, never written). For every governed entity (the three types above plus
  `Catalog` and `Category`), each body it carries on any binding (top-level, term `accessPolicy`,
  `authorizationPolicy`; `contractPolicy` excluded) is checked:
  - Every action check here (and the `use` check above) goes through
    `ResourceConstraintDetector.applicableRules(policy, action, vocabulary)`. The vocabulary is
    `Vocabulary.of(...)` over the `AccessPolicyProperties` bound in the one context `--storage` starts: the source
    (broker) context through `MigrationContexts.startSource()` for `--storage broker`, the target context through
    `startTarget()` for `--storage postgresql`. A PostgreSQL-only deployment therefore needs no broker. The
    properties bean is not gated by `access-policy.enabled`, so it binds with the feature off, and falls back to the
    `DEFAULT_*` constants.
  - The configuration reaches that context one way: a new option `--access-policy-config <file>` (the API's YAML,
    or a file holding just the block). The command reads it and forwards only the `access-policy.resource-constraints.*`
    keys into the started context's properties, next to `sourceProperties()`/`targetProperties()`. Other keys in
    the file are ignored, so the API's `access-policy.enabled` cannot switch filtering on. Micronaut's own env-var
    and system-property sources stay as they are, but the README names only the option, because map keys such as
    `prefixes.vc` do not survive the env-var form reliably. Running the migrator with the API's file therefore
    expands bodies exactly as the deployed detector does; without it, the defaults apply and the report's header
    says so.
  - `hidden-on-deploy`: no `permission` applies to `read` (action absent, non-string, or `read` / `odrl:read` /
    `http://www.w3.org/ns/odrl/2/read`). Message: "add a `read` permission where the body should keep the entity
    visible". It is a conservative heuristic (Decision 8): when the body has a `use`-applicable permission, the
    entry carries the qualifier "only under exact action matching; a PDP applying ODRL's `includedIn` hierarchy
    already grants `read` through `use`".
  - `previously-unreadable`: the body is one the previous release failed closed on. The scope reader is gone after
    Step 4, so the migrator carries a small, self-contained classifier of the old control input (a `dspace:scope`
    key, compact, prefixed or expanded, on a rule: non-string, unknown value, given twice, or misplaced in a nested
    constraint or `leftOperand`). Message: "was unreadable and failed closed; it is now sent to the PDP whole and
    may permit". The classifier lives in `data-migrator`, so Step 5's `access-policy/src/main` guard is
    unaffected; it never feeds a decision.
- Tests: `MigrateAccessPoliciesCommandTest` (unit, parameterized over the skip/migrate cases, plus
  `--remove-legacy` removes the characteristic and keeps a term's `accessPolicy`, plus a parameterized visibility
  case: a term `accessPolicy` with only `odrl:use` permissions, an `authorizationPolicy` with only
  `contract.negotiation` rules and a top-level policy with only `use` rules are each flagged `hidden-on-deploy`
  (the `use`-only ones with the exact-matching qualifier, a body with only an unrelated action such as `odrl:print`
  without it); a body with a `read` permission, or a rule without `action`, is not; a body whose `read` action
  is written under a trusted remote ODRL `@context` resolves as it does in the detector; a body whose `read`
  action uses a prefix defined only in an `--access-policy-config` file is `hidden-on-deploy` without the file and
  not with it, for both `--storage broker` and `--storage postgresql` (the latter starting no source context); a body with a non-string or unknown
  `dspace:scope` is flagged `previously-unreadable`) and `MigrateAccessPoliciesIT`
  against broker and postgresql (idempotence, no TMForum event and no outbox row, round trip read through the new
  carrier, and a lost-update case: an unrelated attribute changed after the migrator's read, through a test hook
  between read and write, survives the write).
- Document the command in `data-migrator/README.md`, and in `RUNBOOK_POSTGRESQL.md` if it is relevant there,
  including the NGSI-LD subscription note and `--access-policy-config` (pass the API's configuration file, or
  the flags use the default vocabulary).

### Step 8: Documentation: AP-11 and the corrected model
- `doc/access-policies/DECISIONS.md`: add **AP-11 - One plain access policy as a schema extension**. It covers
  why (the DSP vocabulary and the divergence from `fdsc-edc`, and that `contractPolicy` belongs to the
  connector), the binding table (before and after), the rejected typed-field/codegen alternative, Decisions 1-9
  above (`scope` dropped plus `request-scopes`, marked as the product owner's choice for wistefan to confirm before
  merge; legacy visibility-only; `use` over the entity's own and composed policies, containers left out by type (so also a category reached
  over `offering.category` and its `parentId` chain) from the `use` resolution only, while the order path's `read`
  gate keeps every container rule and fail-closed case in force for orders exactly as before, with
  `subjectSideOnly` limited to `use`-applicable rules, and its consequences; filter-then-collapse; hash keying
  instead of uid; the audit field (consequence: the logged key `scope` with `catalog`/`contract.negotiation`
  becomes `action` with `read`/`use`, so audit queries and alerts must follow); `--remove-legacy` never touching a term's `accessPolicy`, which `fdsc-edc`
  reads), and the deliberate absence of a `contractPolicy`
  bridge, including the upgrade window in which orders previously gated only by `contractPolicy` fall back to the
  default decision. Its consequences also list the visibility side (Decision 8): a body without a `read`
  permission hides its entity from the deploy on (certain under exact action matching, not for a `use`-only body
  under ODRL's hierarchy), and a previously unreadable body is forwarded. It also states the PDP requirement from
  Decision 3: a request with action `a` is answered only by rules whose action is `a` or broader (exact matching
  or ODRL's `includedIn` hierarchy both qualify), because `read` rules may constrain the resource and reach the
  PDP at `use`. Mark the superseded parts of AP-2 and AP-10.
- `ARCHITECTURE.md`: remove scoped resolution, uid keying and the "a policy written once is evaluated the same way
  on both paths" claim. Describe the opaque body, digest keying, `PolicyBinding`, `legacy-bindings`, the
  configurable detector vocabulary and the `scope`-less request.
- `POLICY_EXAMPLES.md`: rewrite every example as one top-level `accessPolicy` without `dspace:scope`. UC-2 uses
  `read` and `use` permissions. Replace § Scoping with § Actions (`read` = visible, `use` = orderable/quotable;
  the offering's own and composed policies must grant `use`, containers (catalogs, and categories however they are linked) are not asked at `use`, but an order still needs
  the offering visible at `read`, so a container that hides it, or an unreadable one, still refuses the order; a `use` rule must
  constrain only the subject, a `read` rule may constrain the resource, which relies on the PDP never answering
  a `use` request from a `read` rule (Decision 3)). Update § What the PDP
  receives (no `scope`), and add a short section on authoring for both this project and the connector.
- `README.md` (in `doc/access-policies/`), `AP-01_FINDINGS.md` (the `contract-definition.json` `required`
  defect is resolved by `tmf-access-policy.json`) and `USE_CASES.md` where they describe two policies or scopes.
- Document the production hosting obligation in the README. Every deployment must serve `tmf-access-policy.json`
  (or a schema that `allOf`s it) at a URL reachable by the API, and an unreachable `@schemaLocation` answers `400`.
- Document the upgrade procedure: before deploying, run `migrate-access-policies --dry-run --access-policy-config <the API's file>` against the current
  storage; add a `use` permission to every existing top-level offering or spec `accessPolicy` that should stay
  orderable, add a `read` permission where the body should keep the entity visible (`hidden-on-deploy`, any binding,
  containers included), and review every `previously-unreadable` body. A flagged term `accessPolicy` is also the
  EDC access policy: if adding a `read` rule there is unwanted for `fdsc-edc`, migrate it to the top level, add
  `read` to the top-level copy, and deploy with `legacy-bindings=false` instead (with it on, the term body still
  applies at `read`). Update every audit-log query, dashboard or alert that matches the field `scope`: from the
  deploy on the key is `action` and the values `catalog`/`contract.negotiation` become `read`/`use`. Then deploy with
  `legacy-bindings=true`, author `use` permissions, run
  `migrate-access-policies --dry-run`, then `--apply` (with a write freeze on specifications only if
  `--remove-legacy` is passed), then set `legacy-bindings=false`.
- Update `AGENTS.md` (the access-policy block) so it reflects the final model.
- Acceptance: no doc under `doc/access-policies/` describes `dspace:scope` as read by this project, and
  `git grep -n "contract.negotiation\|PolicyScope" -- doc access-policy/src/main` returns only historical mentions
  in DECISIONS.md.
