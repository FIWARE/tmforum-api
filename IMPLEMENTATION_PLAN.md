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
3. **`use` asks the same composed set as `read`**, minus legacy bindings: own, composed and container policies.
   This means no container writer can widen access. The consequence is that every policy on an orderable
   offering's path must grant `use` (ODRL default deny). The docs say so. `ContractPolicyCheck` keeps its
   resource-side refusal (`subjectSideOnly`) unchanged. It now applies to the whole plain policy, so an orderable
   offering's policies must stay subject-side (UC-7 owner clauses belong on non-orderable entities until ticket 25,
   per-operation policies). **The reviewer of this plan should confirm this, or choose own-policy-only at `use`.**
4. **Dual-read precedence:** none is needed. Both bindings are collected, equal bodies collapse by hash, and
   different bodies must both permit. A legacy binding can only narrow access.
5. **Legacy read-compat** is gated by `access-policy.legacy-bindings` (default `true`, deprecated, with a WARN at
   startup while it is on). Carriers always emit legacy policies tagged `LEGACY_VISIBILITY`. The property is
   applied at resolution, per call, so cached `CompositionNode`s do not depend on it.
6. **Audit:** `AccessAuditRecord.scope` becomes `action` (`read`/`use`). The same field rename applies to the
   list summary and the logging sink's structured fields. Everything else in the audit is unchanged.
7. **Schema location:** `extension-schemas/tmf-access-policy.json` (draft 2020-12, `accessPolicy: {type: object}`,
   `required` absent). When an entity needs another extension too, its own schema must `allOf` this one. The
   migrator never overwrites a foreign `@schemaLocation`.
8. **Not taken:** a typed `accessPolicy` field in the OpenAPI specs under `api/tm-forum/` (it diverges from TMF and
   would touch 21 modules' codegen plus all-in-one's 24 executions). There is also no bridge for `contractPolicy`.

## Steps

### Step 1: Ship the `tmf-access-policy.json` schema and serve it to the ITs
- Add `extension-schemas/tmf-access-policy.json`: `$schema` draft 2020-12, `type: object`, `properties.accessPolicy:
  {type: object}`, no `required`, `additionalProperties` not restricted. Its `$id` must be stable; use the raw
  GitHub URL of the file on `main` and record it as the production default in Step 8's docs.
- Add the same body as key `tmf-access-policy.json` to the `schema-provider` ConfigMap in
  `k3s/schema-provider/static-fileserver.yaml`, served at `http://localhost:3000/schemas/tmf-access-policy.json`.
  Keep `entity-access-policy-schema.json` and `product-offering-term-policy-schema.json` for now, because existing
  ITs use them. Later steps move the ITs over, and Step 7 deletes the old keys.
- Add a unit test in `common` (e.g. `common/src/test/.../accesspolicy/AccessPolicySchemaTest`). It parses the
  repo file and the ConfigMap entry (read the YAML with the Jackson YAML module, or with the SnakeYAML that Micronaut
  already brings) and asserts that the two are equal JSON, that `required` is absent, and that `accessPolicy` is an
  object. Use a parameterized test for "accepts `{accessPolicy:{}}`", "accepts no `accessPolicy`" and "accepts
  extra keys" if a JSON-schema validator is already on the test classpath (`common` uses one for `@schemaLocation`
  validation). Reuse it, and do not add a new one.
- Acceptance: `mvn test -pl common` is green, and the ConfigMap serves the file. Nothing else changes.

### Step 2: One top-level `accessPolicy` binding on every governed type; `contractPolicy` no longer read
- `access-policy`: add `PolicyBinding` enum (`ACCESS_POLICY`, `LEGACY_VISIBILITY`). Change `CarriedPolicy` to
  `(String location, Object value, PolicyBinding binding)`. Treat a null `binding`, which comes from JSON written by
  the previous release, as `ACCESS_POLICY` in the compact constructor. Use a boxed or nullable enum, not a
  primitive: Jackson 3 fails on null primitives by default. Make sure a `CompositionNode` cached by the previous
  release is never read, because it still holds `contractPolicy` entries. To do that, version the
  `CompositionCache` entry keys (a named constant such as `KEY_VERSION = "v2"`), and extend
  `CompositionNodeSerializationTest` with the binding round trip and with an old-format node.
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
  `git grep -n contractPolicy -- '*/src/main'` finds nothing outside docs.

### Step 3: Replace `PolicyScope` with `PolicyAction` across the engine (wire-preserving)
- Add `PolicyAction` enum (`READ("read")`, `USE("use")`) in `access-policy`. Replace every `PolicyScope` parameter
  with it: `PolicyCarrier.resolve`, `PolicyCarriers.resolve`, `PolicyResolver.resolve/resolveListed/union/
  isContainerHeldOnly`, `PolicyDecider.decideOn/decide` (the separate `String action` parameter collapses into it;
  remove `ACTION_READ`/`ACTION_USE` in favour of the enum), `PolicyEnforcingEntityRepository`,
  `ContractPolicyCheck`, `ListAudit`, `AccessAuditRecord` (`scope` -> `action`, also in `ListSummary`) and
  `LoggingAccessAuditSink` (structured field `scope` -> `action`).
- `ScopedPolicyResolution.resolve(carried, own, action)` keeps its current narrowing for now. It maps the action to
  the scope string internally (`READ` -> `catalog`, `USE` -> `contract.negotiation`) and drops `LEGACY_VISIBILITY`
  policies for `USE`, and for every action when `legacy-bindings` is `false`. The property is read per call through
  `AccessPolicyProperties`, so pass the flag in from `PolicyResolver`/`PolicyCarrier.resolve`.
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
- The only behaviour change in this step is that legacy bindings stop gating `use` (Decision 2), which affects
  only ITs that relied on contract-scoped rules inside an `authorizationPolicy` characteristic. Move those rules to
  the top-level binding.
- Acceptance: `mvn test -pl access-policy -am` and the shared-models tests are green, and the existing ITs pass
  apart from the audit field rename in `AccessPolicyAuditIT` and the legacy case above.

### Step 4: Opaque policies keyed by canonical hash; delete the scope machinery
- Rewrite `ScopedPolicyResolution` as `PolicyResolution`, and rename the test to `PolicyResolutionTest` (this is
  the ticket's "`ScopedPolicyResolutionTest` (rewritten)"). For each carried policy:
  - A null entry stays `UnreadablePolicy` (`NULL_CARRIED_POLICY`), and so does a non-object (`NOT_AN_OBJECT`).
    These are the only body-level unreadable reasons that remain.
  - Every other policy is kept whole, keyed by `CanonicalJson.policyDigest(policy)`, in carried order. An equal
    digest collapses.
  - Keep the binding/action filter from Step 3.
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
  stay as they are. `UnreadablePolicy.failClosed` stays, because `ContractPolicyCheck` and the container index still
  use it.
- `DecisionKey`: drop the `UID` part. The policy digest already identifies the body, so a label change cannot split
  a cache entry.
- Flip the `request-scopes` default to empty, so `scope` is omitted from the PDP request. Update the fixtures under
  `access-policy/src/test/resources/pdp/` (no `scope`), and add one fixture with a configured scope.
- `ContractPolicyCheck`: Javadoc and `RESOURCE_SIDE_POLICY` text lose "contract.negotiation" and
  "dspace:membershipType" (say "subject attributes only"). Behaviour, the 403 and `subjectSideOnly` stay unchanged,
  now applied to the plain policies resolved for `USE`.
- Update the existing ITs and fixtures. Policies drop `dspace:scope`, UC-2 becomes one policy with an unconstrained
  `read` permission and a constrained `use` permission, and the old schema keys move to `tmf-access-policy.json`.
  This touches `AccessPolicy*IT` in product-catalog, `AccessPolicyOrderingIT`, `AccessPolicyQuoteIT`,
  `AccessPolicyDocumentSpecificationIT` and `ServiceSpecificationPolicyRoundTripIT`. Update the stub PDP's
  scope-based rules (`StubPolicyDecisionPoint` in the access-policy test-jar) to key on action.
- Tests (parameterized where possible): `PolicyResolutionTest` covers a body with `dspace:scope` as a rule key, as
  a `leftOperand`, and inside an `odrl:target` refinement, each forwarded byte-equal (canonically) with no
  unreadable. It also covers equal bodies on two paths -> one entry, different bodies -> two entries (and with a
  `PolicyDeciderTest`/`DecisionCacheTest`: either one denying denies, and a deny on the first stops the second PDP
  call), the label from `odrl:uid`/`@id` versus the digest fallback, and null or non-object -> unreadable. Also
  update `PolicyResolverTest`, `PolicyResolverContainerTest`, `ContractPolicyCheckTest` (`use` asks the plain
  policy; a resource-side policy is still refused fail-closed), `DecisionKeyTest` and
  `ValidationRequestSerializationTest`.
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
  `ResourceConstraintDetector`, or stays a file with an ArchUnit rule allowing only `ResourceConstraintDetector` to
  access it. Prefer the nested class.
- Add the vocabulary guard test (`access-policy/src/test/.../architecture/DspVocabularyGuardTest`). It walks every
  file under `access-policy/src/main` (java and resources), and asserts that `dspace`, `w3id.org/dspace` and
  `transfer.process` (case-insensitive) occur only on the `DEFAULT_*` constant lines of `AccessPolicyProperties`.
  Parameterize it over the three strings.
- Tests: `ResourceConstraintDetectorTest` keeps today's cases on the defaults (parameterized). Add new cases for "a
  configured operand is subject-side", "a removed default is resource-side again" and "a configured prefix
  expands". Add binding defaults to `AccessPolicyPropertiesTest`, guard rejections, and `DecisionKeyTest`/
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
  `odrl:target` refinement reaches the stub PDP unchanged. Assert on the stub's recorded request body and on the
  absence of an `UNREADABLE` audit record.
- Composition: two equal policies over different paths make one PDP call (stub request counter), and two different
  ones both apply, with either one denying denying.
- Round trip: `ProductOfferingPolicyRoundTripIT` and `ServiceSpecificationPolicyRoundTripIT` write and read back
  the top-level `accessPolicy` byte-equal. Run them with `-Dbroker=orion-ld`, `-Dbroker=scorpio` and
  `-Dbroker=postgresql`, and fix any adapter-specific `@schemaLocation`/`additionalProperties` gaps found.
- Remove the now-unused `entity-access-policy-schema.json` and `product-offering-term-policy-schema.json` keys from
  `k3s/schema-provider/static-fileserver.yaml`, unless a legacy-binding IT still needs the term schema. If one does,
  keep only that key and comment why.
- Regression: `AccessPolicyDefaultsIT` (enabled unset: no beans, unchanged responses), `AccessPolicyPaginationIT`,
  `AccessPolicyAuditIT`, `AccessPolicyCompositionIT` and `AccessPolicyCursorMemoIT` all stay green.
- Acceptance: the listed ITs pass on orion-ld, scorpio and postgresql (with `-Dcache=redis` once for the
  composition cache key-version change).

### Step 7: `data-migrator` command moving legacy bindings to the top-level `accessPolicy`
- Add a picocli subcommand `migrate-access-policies` to `data-migrator/postgresql-migrator`. It reuses
  `Application`, `MigrationContexts` and `EntityTypeRegistry`. A separate module would duplicate that
  infrastructure. Use `--storage broker|postgresql`, plus `--dry-run` (the default) and `--apply`.
  `--remove-legacy` is off by default.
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
    legacy entries in the same write.
- Writes must not fire TMForum events or outbox rows. Use the adapter-level update path the import uses, or add a
  narrow `PostgresEntityRepository`/NGSI-LD update that skips the outbox. Verify this in a test. The command is
  idempotent, so a second `--apply` run reports zero changes.
- The report lists, per entity, the action (`migrated`, `skipped-*`, `conflict`, `contract-policy-dropped`) and a
  final summary. Every migrated policy now also governs `use` (Decision 3), so the report flags each migrated
  entity "now governs orders: add a `use` permission if it should stay orderable".
- Tests: `MigrateAccessPoliciesCommandTest` (unit, parameterized over the skip/migrate cases) and
  `MigrateAccessPoliciesIT` against broker and postgresql (idempotence, no event emitted, round trip read through
  the new carrier).
- Document the command in `data-migrator/README.md`, and in `RUNBOOK_POSTGRESQL.md` if it is relevant there.

### Step 8: Documentation: AP-11 and the corrected model
- `doc/access-policies/DECISIONS.md`: add **AP-11 - One plain access policy as a schema extension**. It covers
  why (the DSP vocabulary and the divergence from `fdsc-edc`, and that `contractPolicy` belongs to the
  connector), the binding table (before and after), the rejected typed-field/codegen alternative, Decisions 1-8
  above (`scope` dropped plus `request-scopes`; legacy visibility-only; `use` over the composed set and its
  consequences; hash keying instead of uid; the audit field), and the deliberate absence of a `contractPolicy`
  bridge, including the upgrade window in which orders previously gated only by `contractPolicy` fall back to the
  default decision. Mark the superseded parts of AP-2 and AP-10.
- `ARCHITECTURE.md`: remove scoped resolution, uid keying and the "a policy written once is evaluated the same way
  on both paths" claim. Describe the opaque body, digest keying, `PolicyBinding`, `legacy-bindings`, the
  configurable detector vocabulary and the `scope`-less request.
- `POLICY_EXAMPLES.md`: rewrite every example as one top-level `accessPolicy` without `dspace:scope`. UC-2 uses
  `read` and `use` permissions. Replace § Scoping with § Actions (`read` = visible, `use` = orderable/quotable;
  every policy on the path must grant `use`; a `use` policy must constrain only the subject). Update § What the PDP
  receives (no `scope`), and add a short section on authoring for both this project and the connector.
- `README.md` (in `doc/access-policies/`), `AP-01_FINDINGS.md` (the `contract-definition.json` `required`
  defect is resolved by `tmf-access-policy.json`) and `USE_CASES.md` where they describe two policies or scopes.
- Document the production hosting obligation in the README. Every deployment must serve `tmf-access-policy.json`
  (or a schema that `allOf`s it) at a URL reachable by the API, and an unreachable `@schemaLocation` answers `400`.
- Document the upgrade procedure: deploy with `legacy-bindings=true`, author `use` permissions, run
  `migrate-access-policies --dry-run`, then `--apply`, then set `legacy-bindings=false`.
- Update `AGENTS.md` (the access-policy block) so it reflects the final model.
- Acceptance: no doc under `doc/access-policies/` describes `dspace:scope` as read by this project, and
  `git grep -n "contract.negotiation\|PolicyScope" -- doc access-policy/src/main` returns only historical mentions
  in DECISIONS.md.
