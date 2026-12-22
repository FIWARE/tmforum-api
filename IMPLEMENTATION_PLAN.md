# Implementation Plan: [TMF] A use rule cannot be decided on a credential claim: the subject-side detector refuses the whole policy

## Overview
At `use`, `ContractPolicyCheck` sends the order or quote the caller just wrote as the PDP resource. To keep the caller from granting itself access, it refuses every policy that `ResourceConstraintDetector` cannot prove subject-side. The detector misreads `ovc:leftOperand: "$.credentialSubject.x"` as resource-side, so no claim rule can be decided at `use`.

This plan implements the ticket's primary fix: send the **governing offering** (provider-controlled, rendered as the read gate renders it) instead of the caller-written resource, and remove the subject-side refusal from the `use` path. The code that only served that refusal is removed afterwards: `refusedAtUse`/`constrainsResourceFor`, `pdp.matches-action`, and the migrator's `refused-at-use` flag.

The ticket's fallbacks (classify operands by the PAP's definition, refuse per rule) only apply if the order stays in the request, so they are out of scope.

Scope decisions (binding for all steps):
- `ResourceConstraintDetector` is **kept**. `DecisionKey.of` still uses `constrainsResource(policy)` to decide whether the resource digest enters the cache key, on both `read` and `use`. `applicableRules(...)` is kept too, because the migrator's `UNORDERABLE` flag uses it. The `access-policy.resource-constraints.*` properties, their defaults and the guard's IRI checks therefore **stay**.
- Only the `use`-refusal API is removed: `refusedAtUse` (both overloads) and `constrainsResourceFor`.
- `access-policy.pdp.matches-action` has no reader left after this change. It is removed from `AccessPolicyProperties`. A deployment that still sets it must keep booting, so the guard **warns** and does not fail (no `REMOVED_KEYS` entry).
- The PDP request at `use` becomes `resource = {type: <offering type>, id: <offering id>, entity: renderer.render(offering)}`, the same resource the read gate sends for that offering. Audit records and log lines keep naming the order or quote (`resourceType`/`resourceId`) as the written resource.
- Two `DecisionKey`s for the same offering stay distinct across `read` and `use`, because the key includes the action (`DecisionKeyTest` already covers this). No cache change is needed.
- Out of scope: data-space-connector `doc/ACCESS_POLICIES.md` Flow 4 (acceptance criterion 4). This change unblocks it, but it belongs to a follow-up in that repository. Teaching the detector the PAP's `ovc:leftOperand` would only make cache keys tighter and is not needed for correctness, so it is out of scope too.

## Steps

### Step 1: Decide `use` against the offering and drop the subject-side refusal
Files:
- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/ContractPolicyCheck.java`
  - In `contractCheckFor`, build the resource per offering inside the `concatMap`:
    `() -> new ValidationRequest.Resource(PolicyEnforcingEntityRepository.resourceType(id, entityClass), id.toString(), renderer.render(entity))`.
    This mirrors `PolicyEnforcingEntityRepository.decideOn`. `PolicyDecider` calls the supplier only when a policy is carried, so an offering without a policy is never rendered.
  - Remove `subjectSideOnly`, `RESOURCE_SIDE_POLICY`, `RESOURCE_SIDE_REASON`, the `RenderOnce` class and the `ResourceConstraintDetector` constructor parameter and field. Call `decider.decideOn(policyResolver.resolve(entity, id, PolicyAction.USE), PolicyAction.USE, resource, subject)` directly.
  - Drop the `Object tmfResource` parameter: `contractCheckFor(Class<T> entityClass, String resourceType, URI resourceId)`. `resourceType`/`resourceId` stay for audit and logs.
  - Reword `UNRENDERABLE_RESOURCE` to say that the offering cannot be rendered, and update the class Javadoc. The current text ("its access policies against the order or quote", "not provably subject-only ... denied") must become "against the offering that carries them". Keep the doc terse.
- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/ContractPolicyDeniedException.java`: reword `UNRENDERABLE_MESSAGE` (the body the caller receives on an `ENTITY_UNRENDERABLE` denial) from "the order or quote could not be checked" to "the offering could not be checked against its access policy".
- `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyResourceRenderer.java`: remove `renderTmf`. Its only caller was the order render. Check with `git grep renderTmf`.
- `product-shared-models/src/main/java/org/fiware/tmforum/product/OfferingContractCheck.java`: `prepare(...)` loses `Object tmfResource`.
- `product-ordering-management/.../rest/ProductOrderingApiController.java` (`prepareContractCheck`) and `quote/.../rest/QuoteApiController.java` (`prepareContractCheck`): stop passing the order or quote.
- `product-ordering-management/.../rest/ProductOrderingApiControllerTest.java` and `quote/.../rest/QuoteApiControllerTest.java`: change the mocks from `contractCheckFor(any(), any(), any(), any())` to three arguments.
- `product-shared-models/src/test/java/org/fiware/tmforum/product/OfferingContractCheckTest.java`: drop the `new Object()` argument from `OfferingContractCheck.prepare(...)` (~line 22).

Unit tests in `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/ContractPolicyCheckTest.java`:
- Replace the `renderTmf` render-once tests (around lines 454 and 466) with these:
  - each offering is rendered with `renderer.render(entity)`, once per offering;
  - an offering without a policy is not rendered;
  - the `ValidationRequest.Resource` passed to the decider/cache carries the offering's type and id and never the order.
- Replace `resourceSidePolicies` / `aResourceSideRuleForAnotherAction*` (around lines 587-690) with one parameterized test. Cases are a use rule on `ovc:leftOperand: "$.credentialSubject.country"`, an `odrl:target`, a `tmf:relatedParty` owner clause, and a policy-level `target`. For each, check that the policy now reaches the PDP (it is no longer refused without a call), with PDP permit -> completes and PDP deny -> `ContractPolicyDeniedException` whose source is the PDP denial (the "does not grant use" message), not the unreadable or fail-closed source.
- Add a test with two resolved policies on one offering, the second a claim rule. This is the only coverage of criterion 3 (see step 2.4). `PolicyDecider.decide` stops at the first denial (`takeUntil(d -> !d.permitted())`, deny-overrides), so parameterize over:
  - first permitted, claim rule permitted -> completes, two PDP calls;
  - first permitted, claim rule denied -> `ContractPolicyDeniedException` whose source is the claim rule's PDP denial, two PDP calls;
  - first denied -> `ContractPolicyDeniedException` from that denial, exactly one PDP call (the claim rule is never asked).
  In every case no `UnreadablePolicy` or fail-closed source appears, so no policy is refused before the PDP is asked.

Existing ITs whose expectations change (keep the build green):
- `product-ordering-management/src/test/java/org/fiware/tmforum/productordering/AccessPolicyOrderingIT.java`:
  - `aResourceSideReadRuleRefusesTheOrderOnlyUnderAPdpIgnoringAction` with `resourceSideReadRules`/`ResourceSideReadRule`: under `matches-action: false` this now answers `201`. Replace it with `aResourceSideRuleIsDecidedAgainstTheOffering`, which has no `matchesAction` argument. It must not call `properties.getPdp().setMatchesAction`, because step 3 removes that property.
  - Rename `decidesTheContractPolicyAgainstTheOrder` to `...AgainstTheOffering`.
  - The `@AfterEach` (~line 207) also calls `properties.getPdp().setMatchesAction(true)`. Leave it in step 1, since the property still exists, and remove it in step 3.
- `quote/src/test/java/org/fiware/tmforum/quote/AccessPolicyQuoteIT.java`: same rename for `decidesTheContractPolicyAgainstTheQuote`.

Acceptance:
- `mvn test -pl access-policy,product-shared-models,product-ordering-management,quote -am` passes.
- `mvn integration-test -pl product-ordering-management,quote -DskipTests` passes, using the IT commands in `AGENTS.md`.
- `git grep -n "subjectSideOnly\|renderTmf\|RenderOnce" -- '*.java'` finds nothing.

### Step 2: Acceptance ITs for claim rules and resource-side rules at `use`
Add parameterized ITs to `AccessPolicyOrderingIT` and `AccessPolicyQuoteIT`. Reuse the existing helpers (`storeOffering`, `withTopLevelPolicy`, `rule`, `assertDeniedWithoutWrite`, `pdp()`) and `StubPolicyDecisionPoint` (`permit`/`deny` per action, `permitRelatedParty`, `permitEntity`). The k3s setup has no odrl-pap, so "decided by the PAP" is asserted against the stub. Put fixture values in named constants.

Stub setup, binding for every case below. The stub does not evaluate the policy body, so a policy's `read` permission has no effect on its answer. `StubPolicyDecisionPoint.answer` tries relatedParty rules, then entity rules, then `(uid, identity, action)`, then `(uid, identity)`, then the default deny. `contractCheckFor` reads the offering through `gatedOrUnavailable`, and an offering the caller cannot read is skipped like an unknown id, so a `read` denial would yield a 400 or an undecided 201, never the `use` verdict under test. Therefore:
- every case sets `pdp().permit(uid, <identity>, "read")` for the calling identity, and never the action-less `permit(uid, identity)`, which would also permit `use`;
- no case sets a `use` permit, except the admitted identity in 2.1, where `permit(uid, ADMITTED_IDENTITY, "use")` stands in for odrl-pap evaluating the claim. The `use` verdict otherwise comes only from the relatedParty, entity or claim rule under test, or from the default deny;
- every case asserts `pdp().requestCount(uid, <identity>, "use") == 1`, so a test that skipped the offering cannot pass by accident.

1. **Claim rule (criterion 1):** an offering whose `use` permission is constrained by `{"ovc:leftOperand": "$.credentialSubject.country", "odrl:operator": "odrl:isAnyOf", "odrl:rightOperand": ["DE","AT","CH"]}` (or another operator odrl-pap supports), with an unconstrained `read` permission. Make one test parameterized over (admitted identity, `read` and `use` permitted -> `201` and the order/quote is stored; other identity, `read` permitted only -> `403` from the default deny at `use`).
   - The `403` body carries the "does not grant use" message (from `ContractPolicyDeniedException.POLICY_MESSAGE`). It must not carry "cannot be evaluated for use" (`UNREADABLE_POLICY_MESSAGE`). Those constants are `private` and stay so: the IT asserts on named substring constants of its own, `GRANTS_NO_USE = "does not grant use"` and `UNEVALUABLE_FOR_USE = "cannot be evaluated for use"`.
   - The stub recorded a `use` request for the policy uid, so the PDP was asked. Select it from `pdp().requests()` by `StubPolicyDecisionPoint.action(request)` equal to `use`, because the same uid is also decided at `read` (reference validation, the read gate).
2. **Resource is the offering:** the recorded `use` request (selected by action, as in 1) has the offering's `resource.type`/`resource.id`, and its `resource.entity` carries no field that exists only on the order or quote, such as `productOrderItem` or `quoteItem`.
3. **Resource-side rule cannot be self-granted (criterion 2):** parameterize over
   - a `tmf:relatedParty` owner clause, as a POST. Use `permitRelatedParty` for the caller. The caller writes itself as `relatedParty` of the order or quote, while the offering's `relatedParty` does not name it. Expect `403` and no write.
   - an `odrl:target` rule, as a PATCH. A created order's or quote's id is server-generated (`IdHelper.toNgsiLd(UUID.randomUUID()...)` in both controllers), so it is unknown before a POST. Store the order or quote first, as `decidesOnlyTheOfferingsAPatchAdds` does, then call `permitEntity` with its stored id and send a PATCH that adds a second offering carrying the `odrl:target` policy (only added offerings are decided). Expect `403` and the stored items unchanged, because the PDP sees the offering id.

   For both cases also assert `Set.copyOf(pdp().forwardedEntityIds(uid, IDENTITY))` equals `Set.of(offeringId)`: never the order's or quote's id. Compare as a set, because `forwardedEntityIds` does not filter by action and also holds the offering id of every `read` request for that uid.
   Add the positive control as a POST: `permitEntity` on the offering id gives `201`.
4. **No veto across policies (criterion 3):** covered by the step 1 unit test with two resolved policies on one offering, not by an IT. At `use`, `PolicyResolver` skips the container index (`action == PolicyAction.USE ? Mono.empty()`), and `aContainerIsNotAskedAtUse`, `aLegacyTermPolicyGovernsReadsButNotOrders` and `aTermContractPolicyDecidesNothing` assert that container and term policies never decide `use`, so a second policy from a term or category cannot reach the PDP at `use`. The limit that remains, by design (AP-12 consequences): an *unreadable* policy still fails closed and still vetoes. Only the subject-side refusal stops vetoing.

Acceptance: `mvn integration-test -pl product-ordering-management,quote -DskipTests` passes, also with `-Dbroker=postgresql`. The new ITs carry no broker-only tag.

### Step 3: Remove the use-refusal API, `pdp.matches-action` and the migrator's `refused-at-use` flag
- `access-policy/.../ResourceConstraintDetector.java`:
  - Remove `refusedAtUse(Map, boolean)`, `public static refusedAtUse(Map, boolean, Vocabulary)` and `constrainsResourceFor`.
  - Keep `constrainsResource`, `applicableRules` (public static and private) and `Vocabulary`.
  - Trim the class Javadoc to its one remaining job, the cache-key decision.
- `access-policy/.../AccessPolicyProperties.java`: remove `Pdp.matchesAction` and its Javadoc.
- `access-policy/.../AccessPolicyConfigurationGuard.java`:
  - Remove `typedKey("pdp.matches-action", Boolean.class)`.
  - Add a WARN when `access-policy.pdp.matches-action` is set: "ignored: the use check sends the offering, so no rule is refused for its action". Use a named constant for the key and the message. It is not a `REMOVED_KEYS` entry, because an existing deployment must keep booting.
  - Update the class Javadoc.
- `access-policy/src/test/.../ResourceConstraintDetectorTest.java`: drop the `refusedAtUse`/`constrainsResourceFor` cases. Keep `constrainsResource` and `applicableRules` coverage.
- `AccessPolicyPropertiesTest` (it also tests `AccessPolicyConfigurationGuard`) uses `pdp.matches-action` in three places, and all three go:
  - the default case (~105, `isMatchesAction()` -> `true`);
  - the binding case (~211, `"false"` -> `isMatchesAction()` false);
  - the guard's typed-value case `Map.of(key("pdp.matches-action"), "ture")` (~269), which expects the boot to fail. Once the `typedKey` is gone it boots, so turn it into the "set `pdp.matches-action` -> boots and warns" case (capture the WARN with a logback `ListAppender`).
- `AccessPolicyOrderingIT`: remove the `setMatchesAction(true)` reset in `@AfterEach` (~207).
- `data-migrator/postgresql-migrator`:
  - `MigrateAccessPoliciesCommand`: remove `flagRefusedAtUse`, the `matchesAction` field/constructor parameter, `REFUSED_AT_USE`, `USE_RULE` and `ANY_RULE`.
  - `MigrateAccessPoliciesReport`: remove `Outcome.REFUSED_AT_USE` from the enum and from the flagged-outcome list.
  - `ResourceConstraintsConfig`: drop `MATCHES_ACTION_KEY`, and stop reading or reporting it in the report header.
  - `Application` (lines ~315/336): stop reading `getPdp().isMatchesAction()`.
  - `MigrateAccessPoliciesCommandTest`: remove `flagsAMigratedBodyTheOrderCheckRefuses` and the refused-case assertions (~271-287), the `matches-action` config-file case (~534-539) and the `run(..., matchesAction)` overload.
  - `MigrateAccessPoliciesIT`: check for and adapt any `refused-at-use` expectations.

Acceptance:
- `mvn test -pl access-policy,data-migrator/postgresql-migrator -am` passes.
- `git grep -n "refusedAtUse\|constrainsResourceFor\|REFUSED_AT_USE\|isMatchesAction\|setMatchesAction" -- '*.java'` finds nothing.
- `mvn clean install -DskipTests -DskipITs` builds.

### Step 4: Documentation, decision record AP-12, release note and AGENTS.md
- `doc/access-policies/DECISIONS.md`: add **AP-12 — At `use` the PDP judges the offering, not the order**.
  - Context: the caller-written resource, and the detector's false positives on `ovc:leftOperand` claim paths.
  - Decision: send the offering that carries the policy, and refuse nothing up front.
  - Consequences: claim rules work at `use`; order-field rules never match; a `tmf:relatedParty`/`odrl:target` rule is judged against the provider's offering; `pdp.matches-action` is gone; the detector remains only for cache keys; an unreadable policy still fails closed and vetoes the write, so only the subject-side refusal stops vetoing.
  - Rejected alternatives: the ticket's fallbacks 1 and 2.
- `doc/access-policies/ARCHITECTURE.md`:
  - Rewrite "Action matching" (~line 505-516), keeping action matching as a PDP requirement but without the switch.
  - Update the file map entries (~359, 373, 397).
  - Rewrite the `subjectSideOnly` passage in "Writes: ordering and quoting" (~849-860 and ~919).
  - Remove the `pdp.matches-action` row (~1062) and the matching example config line (~1272), and reword the `resource-constraints.*` row (~1080) as "cache-key vocabulary".
  - Drop the refusal row (~1107).
  - Link AP-12.
- `doc/access-policies/POLICY_EXAMPLES.md` (~53, ~324, ~346-354, ~484): state that the `use` resource is the offering. Update the "What the PDP receives" `use` example, and add a `use` permission example with `ovc:leftOperand: "$.credentialSubject.country"`.
- `doc/access-policies/README.md` (~348-349, ~394): remove the `matches-action` advice.
- `access-policy/README.md` (~125-142): remove the `pdp.matches-action` row, reword `resource-constraints.*`, and mention the obsolete-key WARN.
- `data-migrator/README.md` (~146-160): remove `pdp.matches-action` and the `refused-at-use` outcome row.
- New `release-notes/RELEASE_NOTES_USE_DECIDED_ON_OFFERING.md`. It covers:
  - the PDP resource at `use` is now the offering;
  - claim-path `use` rules are decided;
  - `access-policy.pdp.matches-action` is ignored and warned about;
  - the migrator's `refused-at-use` outcome is removed.

  Also add a pointer from `release-notes/RELEASE_NOTES_PLAIN_ACCESS_POLICY.md` (~20, ~35), whose `matches-action` statements are now outdated.
- `AGENTS.md`: replace the ticket-221 note on `ContractPolicyCheck` with the final state (the `use` resource is the offering, and the detector only keys the cache), and change "DECISIONS AP-1..AP-11" to AP-12.

Acceptance: `git grep -n "matches-action\|refused-at-use\|subjectSideOnly"` finds hits only in AP-12, the new release note and the outdated pointer. Every relative link that was added resolves.
