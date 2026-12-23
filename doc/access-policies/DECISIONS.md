# Decision records

Short records of the decisions behind the design: context, decision, consequences, alternatives.

| # | Decision | Status |
|---|---|---|
| [AP-1](#ap-1--delegate-evaluation-never-implement-a-policy-engine-here) | Delegate evaluation; never implement a policy engine here | Accepted |
| [AP-2](#ap-2--read-the-policies-the-entities-already-carry) | Read the policies the entities already carry | Partly superseded by AP-11 |
| [AP-3](#ap-3--enforce-at-the-storage-port) | Enforce at the storage port | Accepted (write cost amended by AP-8) |
| [AP-3a](#ap-3a--rejected-enforce-in-a-gateway-plugin) | *Enforce in a gateway plugin* | **Rejected** |
| [AP-4](#ap-4--validate-the-token-here-and-require-callers-to-forward-it) | Validate the token here; require callers to forward it | Accepted |
| [AP-5](#ap-5--a-denied-read-answers-404-a-denied-order-answers-403) | A denied read answers 404, a denied order 403 | Accepted |
| [AP-6](#ap-6--optional-default-allow-and-every-decision-the-paps) | Optional, default allow, and every decision the PAP's | Accepted (amended: no local bypass) |
| [AP-7](#ap-7--validate-tokens-with-nimbus-jose-jwt-not-micronaut-security) | Validate tokens with `nimbus-jose-jwt`, not `micronaut-security` | Accepted |
| [AP-8](#ap-8--a-write-is-gated-by-the-read-before-it) | A write is gated by the read before it | Accepted |
| [AP-9](#ap-9--hide-references-the-subject-may-not-read) | Hide references the subject may not read | Accepted |
| [AP-10](#ap-10--carriers-and-resource-views-live-in-the-shared-models-modules) | Carriers and resource views live in the shared-models modules | Accepted (bindings amended by AP-11) |
| [AP-11](#ap-11--one-plain-access-policy-as-a-schema-extension) | One plain access policy as a schema extension | Accepted (`use` resource amended by AP-12) |
| [AP-12](#ap-12--at-use-the-pdp-judges-the-offering-not-the-order) | At `use` the PDP judges the offering, not the order | Accepted |

---

## AP-1 — Delegate evaluation; never implement a policy engine here

**Context.** The feature needs ODRL policies evaluated against a subject's credentials. ODRL is a
large specification, credential formats vary, and the surrounding ecosystem already runs a policy
engine for other purposes.

**Decision.** This project resolves *which* policies govern an entity and *who* is asking, and asks
an external Policy Decision Point over a small HTTP contract
([ARCHITECTURE.md § The PDP contract](./ARCHITECTURE.md#the-pdp-contract)). It never parses a
constraint, never interprets an operator, and never learns a credential format.

**Consequences.**
* The project stays a TMForum implementation. The dependency is an endpoint contract, not a product:
  the reference PDP is the [ODRL-PAP](https://github.com/SEAMWARE/odrl-pap), and anything answering
  the same contract works.
* A policy constrains on whatever the PDP understands. Extending the vocabulary is the PDP's work,
  not a release here.
* One evaluation engine sees this path and the Dataspace Protocol path, so the same policy cannot
  mean two things depending on which door a consumer used.
* Cost: a network call on the read path. Mitigated by deduplicating per `(policy, subject)` and
  caching — see [ARCHITECTURE.md § Pagination](./ARCHITECTURE.md#pagination).
* Cost: the feature is unavailable without a PDP. Correct: without one there is nothing to enforce.

**Alternatives.**
* *Evaluate ODRL in-process.* Rejected: it makes a general TMForum implementation own a policy
  engine, and guarantees it drifts from the one the rest of the ecosystem uses.
* *A pluggable `AccessDecision` SPI with an in-process default.* Still available later; starting
  with one remote implementation avoids designing an abstraction before there is a second case.

---

## AP-2 — Read the policies the entities already carry

> **Partly superseded by [AP-11](#ap-11--one-plain-access-policy-as-a-schema-extension).** The scope names,
> `dspace:scope` as the discriminator, the contract policy and "add no new schema" no longer hold: each entity
> carries one opaque top-level `accessPolicy` asked with action `read` or `use`, the term `accessPolicy` and the
> `authorizationPolicy` characteristic are legacy visibility bindings, and `contractPolicy` is not read. The
> container inheritance below still holds at `read`. The record is kept as written.

**Context.** `ProductOffering.productOfferingTerm` already holds an access policy and a contract
policy, written by providers and already honoured by the Dataspace Protocol side of the surrounding
deployment. Specifications already carry `authorizationPolicy` characteristics. The alternative is a
new, TMForum-specific policy field.

**Decision.** Evaluate the existing fields, using the ecosystem's existing scope names (`catalog`,
`contract.negotiation`) and `dspace:scope` as the discriminator for which permission this project
reads. Add no new schema.

**Consequences.**
* A provider authors one policy and gets both paths. There is no way to write one that is honoured
  over the Dataspace Protocol and forgotten here.
* A permission carrying **no** `dspace:scope` keeps the meaning it has elsewhere — a data-plane
  policy applied after an order completes — and is ignored here. The feature is additive, not a
  migration.
* Catalog and category policies have no characteristic array in TMF620. They ride on the entity
  as a top-level `accessPolicy` extension (`@schemaLocation`), read by a carrier like every other
  policy; no TMF620 change is needed. Nothing is registered at the PDP and nothing is matched by
  target id: the project decided against that, because every policy stays in the TMForum
  entity, and the PDP contract has no lookup by target. Inheritance runs downwards only and is a union: a category inherits from its
  parent categories and every catalog listing it, an offering from its categories and everything
  those inherit. There is no upward rule, so a catalog is visible unless its own policy prevents it.
  A link counts from either side (`category`/`productOffering`, `parentId`/`subCategory`,
  `Catalog.category`), since a child only its container points at must not escape the container's
  policy; the price is that every catalog or category write rebuilds the container index
  ([UC-3](./USE_CASES.md#uc-3--a-private-catalog-for-a-named-partner)). The API adds no ownership
  check on a container-side link, and this project does not authorize writes (the PDP is only
  asked about reads; a `PATCH` or `DELETE` only needs the target to be readable,
  [AP-8](#ap-8--a-write-is-gated-by-the-read-before-it), and a `POST` other than an order or quote
  is not decided, only its references are, [AP-9](#ap-9--hide-references-the-subject-may-not-read)): who
  may write a catalog or category has to be restricted in front of the API.
* The policy is not a field of the domain class: `ProductOfferingTerm` has none, and the pair
  survives only in `Entity.additionalProperties`, read by a carrier.
  The [round-trip tests](./POLICY_ROUND_TRIP.md) show that all
  three carriers keep the policy on every storage (on Scorpio the offering term's single-element
  `permission` comes back compacted to an object, which the resolver still reads). The pair on the
  offering term is an extension, so the term has to name a `@schemaLocation` that admits it, or the
  `POST` answers `400`. The DSP path already uses such a schema, so this adds no new one.
* Cost: this project inherits vocabulary from a specific ecosystem (`dspace:scope`). It is a
  namespace in data the project already stores, not a code dependency.

**Alternatives.**
* *A TMForum-specific policy field.* Rejected: it guarantees the two paths drift and asks providers
  to say the same thing twice.
* *Reuse `authorizationPolicy` with no scope discriminator.* Rejected: an existing data-plane policy
  would silently become a visibility rule on upgrade.
* *Register catalog and category policies at the PDP and match them by `odrl:target` id.* Rejected:
  every policy stays in the TMForum entity, and the PDP is only ever asked `/validate` with
  the policy in the request.
* *Derive a catalog's visibility upwards from its offerings* (`derive-catalog-visibility`).
  Rejected: a catalog is decided by its own policy; the key is removed and fails the boot.

---

## AP-3 — Enforce at the storage port

**Context.** Three seams exist: an `HttpServerFilter` over the serialised response, the controllers,
or the [`EntityReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/EntityReadRepository.java)
storage port.

**Decision.** A `@Primary` decorator of `EntityRepository`, gated by `@Requires`. It injects the active
adapter by the `@StorageAdapter` qualifier and never names an adapter class; the adapters are selected
by `@Requires` alone and carry no `@Primary`, so the decorator is the only primary bean on every backend.

**Consequences.**
* **Pagination stays correct.**
  [`PaginationFilter`](../../common/src/main/java/org/fiware/tmforum/common/filter/PaginationFilter.java)
  derives `X-Total-Count`, the `next` and `last` link relations and the `200`/`206` status from the
  total that `AbstractApiController#list` stashed, which is the broker's count of the *unfiltered*
  set. A decorator returns a `PagedResult` that is already the caller's view, so every one of those
  follows without modification. A response filter would leave them describing a collection the
  caller cannot see, and would have to reach back and rewrite state an earlier stage computed.
* **One seam covers every entity read.** `get`, `findEntities` and `findEntitiesPolymorphic`. No
  controller changes for reads. Reference validation reads through a second port,
  `ReferenceReadRepository`, which this decorator does not see; it is covered by its own decorator
  ([AP-9](#ap-9--hide-references-the-subject-may-not-read)).
* **Page refill is possible at all.** The decorator can ask the delegate for more entities to fill a
  page; a filter over a finished response cannot. As built,
  one list reads at most `max-scan` entities and
  answers `400` rather than a short page, and `total-count: exact` (the default) decides the whole
  match set on every page to report the permitted total; `omit` trades the total for latency, and
  `upstream` leaks the hidden set's size
  ([ARCHITECTURE.md § Scan budget](./ARCHITECTURE.md#scan-budget-and-load-bound-enforce-mode)).
* Cost: the decorator needs the request to find the subject. `ServerRequestContext.currentRequest()`
  is how, and the codebase already relies on it inside the reactive chain in `AbstractApiController`
  and `FieldCleaningSerializer`, so this introduces no new mechanism.
* Cost: the delegate is injected by the `@StorageAdapter` qualifier, and the composition walk must go
  through the delegate rather than the decorator — otherwise the filter censors its own inputs and a restricted
  specification makes its own products unresolvable.
* Cost: the decorator does not gate writes. API writes go through an `EntityEventPublisher` straight
  to the adapter and never reach it; its `createDomainEntity`/`updateDomainEntity`/`deleteDomainEntity`
  exist only for direct port writers, delegate, and then evict the `CompositionCache`/`CursorMemo`
  entries. A `PATCH` or `DELETE` is gated by the controller's read through the port before it
  ([AP-8](#ap-8--a-write-is-gated-by-the-read-before-it)),
  and ordering and quoting have a contract check in their create paths
  ([Writes](./ARCHITECTURE.md#writes-ordering-and-quoting)). Any other `POST` is not decided (only its
  references are, [AP-9](#ap-9--hide-references-the-subject-may-not-read)).

**Alternatives.**
* *The controllers.* Rejected: 44 list endpoints funnel through `AbstractApiController#list`, but
  `get`, `listPolymorphic` and reference validation do not, so enforcement would cover some reads.
* *A response filter.* See [AP-3a](#ap-3a--rejected-enforce-in-a-gateway-plugin); the same
  pagination objection applies to an in-process response filter, only without the routing problems.

---

## AP-3a — *(Rejected)* Enforce in a gateway plugin

**Status: rejected.** Recorded because it is the obvious first answer, and the surrounding
deployment already runs a gateway plugin that does something similar for consent.

**What it proposed.** An external plugin on the API gateway, running in the request and response
phases, filtering the serialised response, with a companion service to resolve the policies and a
NetworkPolicy to stop anything reaching the API directly.

**Why it was attractive.** No change to this project at all; an existing, proven pattern in that
deployment; infrastructure callers exempted simply by not routing them through the plugin.

**Why it was rejected.**
* **It cannot page.** `limit` degrades to "up to limit", `offset` stops indexing anything stable,
  and `X-Total-Count`, `Link` and the `206` status all describe the unfiltered collection. The
  mitigation was an HTTP over-fetch loop — cost paid per request to approximate a property the API
  has for free.
* **It needs a second component** whose only job is to re-fetch, over HTTP and with privileged
  credentials, the policies the API had already read (from `Entity.additionalProperties`, not a typed
  field, [the policy round-trip](./POLICY_ROUND_TRIP.md)).
* **Correctness depends on routing.** Callers not routed through the plugin are silently unenforced,
  and the guarantee is a deployment convention rather than a property of the code. The marketplace
  backend, which is the path most consumers use, calls the service directly.
* It still required callers to forward the user's token, so it avoided none of the hard dependency —
  it only added a second gateway route on top of it.

The consent plugin in that deployment remains correctly placed: the fact it enforces on — who owns
the returned data — genuinely does not exist until the response does. An access policy is carried by
the entity. Different problem, different seam.

---

## AP-4 — Validate the token here, and require callers to forward it

**Context.** This project validates nothing today; the gateway does. But the callers that most need
enforcing — a marketplace UI backend above all — reach the service directly, without a gateway.

**Decision.** The filter validates the bearer token itself against a configured JWKS endpoint, rather
than trusting a header set by an upstream proxy. Callers acting on a user's behalf must forward that
user's token.

**Consequences.**
* Enforcement is a property of this code, not of how a request was routed to it.
* Validation happens twice for requests that did pass through a gateway. Deliberate: the redundancy
  is what removes the routing dependency.
* Where the deployment's verifier embeds the whole verified credential in the token, every claim a
  policy might constrain on is present with no further lookup.
* Cost: a new configuration surface and a new failure mode, both standard.
* Cost: **the feature cannot enforce on a caller that forwards no identity.** The honest response is
  `observe` mode and an audit record, not a pretence of enforcement.
* Cost: a dependency for JWT validation, `nimbus-jose-jwt` per
  [AP-7](#ap-7--validate-tokens-with-nimbus-jose-jwt-not-micronaut-security).

**Alternatives.**
* *Trust a pre-validated header from the gateway.* Rejected: it enforces on exactly the path that is
  already enforced and skips the one that is not.
* *Require every caller through the gateway.* Rejected: it makes infrastructure callers take a
  network detour to be told they are exempt, and reintroduces the routing dependency.

---

## AP-5 — A denied read answers 404, a denied order answers 403

**Context.** Hiding the *existence* of an entity is part of the requirement — a competitor should
not confirm a restricted product exists by probing ids. But a caller refused an order needs to know
why.

**Decision.** A read denied at action `read` answers `404` with the standard error body. An order
or quote denied at action `use` answers `403`, naming the offering and the failing policy's label
(its `odrl:uid`, else its digest, [AP-11](#ap-11--one-plain-access-policy-as-a-schema-extension)).

**Consequences.**
* Probing ids yields nothing, and the answer matches the Dataspace Protocol side, where a filtered
  asset is simply absent from the catalog.
* A caller refused an order or quote learns which policy refused it, so it can find out which
  credential to obtain. Reference validation runs first and hides an offering the caller cannot see
  ([AP-9](#ap-9--hide-references-the-subject-may-not-read)), so the `403` is only reachable for an
  offering the caller can see and confirms nothing new.
* The `403` is `TmForumExceptionReason.FORBIDDEN`, added for this check; before it the handler
  rendered `500`. In the check
  ([`ContractPolicyCheck`](../../access-policy/src/main/java/org/fiware/tmforum/accesspolicy/ContractPolicyCheck.java)),
  a `use` rule must decide on the subject alone, and a PDP without a verdict answers `503` under
  `mode: enforce` unless `fail-open` is set (`observe` only logs,
  [Defaults and failure modes](./ARCHITECTURE.md#defaults-and-failure-modes)).
* Cost: an operator debugging a `404` needs the audit log, because the response deliberately does not
  say. That is what [UC-11](./USE_CASES.md#uc-11--a-denied-access-is-auditable) is for. As built,
  the audit is off by default
  (`audit.enabled`), never changes or delays a decision, writes one summary per list unless
  `audit.list-detail` asks for more, and tells a policy denial apart from an unreachable PDP
  ([ARCHITECTURE.md § Audit](./ARCHITECTURE.md#audit)).

**Alternatives.**
* *`403` everywhere.* Simpler and leaks the existence of every restricted entity.
* *`404` everywhere.* Makes a contract-policy denial indistinguishable from a typo.

---

## AP-6 — Optional, default allow, and every decision the PAP's

**Context.** This is a general TMForum implementation; most deployments will never use the feature.
Those that do have existing entities with no policies and infrastructure callers that send no token.

**Decision.** Two independently switchable layers, and no local exemption:

* `access-policy.enabled: false` by default, with every bean `@Requires`-gated — off means the beans
  do not exist, not that they are configured to do nothing. The one exception is
  `DirectProxyAddressListener`: it fixes `proxy-type: direct` for the named http clients of every module
  (`notifications`, `ngsi`, ...), not only `pdp` and `jwks`, so it exists either way.
* `default-decision: allow` — an entity no policy governs behaves as it does today, and a deployment
  with no policies makes zero PDP calls.
* While the feature is enabled, **every access decision is the PAP's**. The API validates the token
  and forwards the entity and the token; it exempts no caller locally, by missing token, role,
  allowlist or ownership.

**Amendment: no local bypass.** The first version of this record had `bypass-unauthenticated: true`
initially (a request with no token was not filtered, so the infrastructure callers kept working with
no change), `bypass-roles` / `bypass-subjects` as the target state, and `owner-exempt` and
`anonymous-decision` beside them. The product owner overruled that, twice. Asked
whether owner exemption and anonymous access become policy-level:

> Yes, all access decisions belong to the ODRL-PAP. The tmforum should only validate the token and
> then enforce the decisions from the ODRL-PAP

Asked whether the API should resolve an Organization's DID for `relatedParty` and whether
`bypass-unauthenticated` stays:

> All access decisions belong to the ODRL-PAP, as long as this feature is activated. The TMForum
> should not extract anything, just forward entities and token to the ODRL-PAP

So all five switches are removed, and setting one fails the boot. Ownership is a rule over the
forwarded entity's `relatedParty`, an anonymous request goes to the PDP like any other, and mapping a
party id to a DID is the PAP's job. `mode: observe` stays: it changes whether a verdict is enforced,
never what the verdict is.

**Consequences.**
* Enabling the feature with no policies changes nothing, which is how features ship.
* The infrastructure callers (`contract-management`, the EDC connector, `consent-facade`) keep
  working **only once they present a token the PAP permits** for the governed entities they read, or
  once the policies permit anonymous reads of them. The feature can no longer be enabled with
  restrictive policies without touching them; until then, order activation and catalog building get
  `404` on a restricted entity.
* `mode: observe` is the step that makes this visible first: it asks the PDP as `enforce` would,
  filters nothing, and logs every would-be drop at `INFO`, so the callers' failing reads show up
  before they fail.
* There is no unauthenticated hole: dropping the `Authorization` header makes a request anonymous,
  not exempt.
* A provider who writes no owner rule locks itself out of its own restricted entity. That is the
  policy's statement, not a defect.
* A deployment wanting a closed catalog sets `default-decision: deny` deliberately, knowing it hides
  everything until policies exist.

**Alternatives.**
* *Deny by default.* Safer in the abstract, wrong for every existing deployment.
* *Bypass unauthenticated callers at first, then by identity.* The original decision; withdrawn by the
  ruling above, because an exemption by missing token, role or allowlist is as much a local decision
  as any other.
* *Exempt the owner locally, before any PDP call.* Withdrawn by the same ruling; it also required the
  API to resolve a party reference to the caller's DID, which is the PAP's job.

---

## AP-7 — Validate tokens with `nimbus-jose-jwt`, not `micronaut-security`

**Context.** [AP-4](#ap-4--validate-the-token-here-and-require-callers-to-forward-it) makes this
project validate the bearer token itself, and left the library open. The `access-policy` module is a
dependency of every service, while [AP-6](#ap-6--optional-default-allow-and-every-decision-the-paps)
requires that a switched-off feature has no beans at all.

**Decision.** The module validates tokens with `com.nimbusds:nimbus-jose-jwt` in a small hand-written
validator: signature against the configured JWKS, then issuer, audience and expiry. Only asymmetric
signatures are accepted (the RSA and EC families: `RS*`, `PS*`, `ES*`); a token signed with `none` or
an HMAC algorithm is invalid. With `access-policy.enabled: true`, `jwt.jwks-uri` (an absolute
`http`/`https` URI) and `jwt.issuer` are mandatory and their absence fails the startup.

**Consequences.**
* Switched off, nothing of it runs: the library is passive, and every bean using it is `@Requires`-gated.
* nimbus has no transitive runtime dependencies, so the 21 services gain one jar and no version
  conflicts.
* Restricting to asymmetric algorithms rules out the `alg: none` and the HMAC-with-public-key
  confusion attacks, and a service never holds a signing secret.
* Cost: the validator, the JWKS fetch and its caching are code of this project, with tests of its own,
  instead of a framework's.

**Alternatives.**
* *`micronaut-security` (with `micronaut-security-jwt`).* Rejected: once on the classpath it installs
  its `SecurityFilter` chain and its own beans, which conflicts with "off means the beans do not exist"
  (AP-6), and the dependency would sit in all 21 services whether the feature is used or not.
* *Trusting the token unvalidated, or a gateway header.* Rejected by AP-4.

---

## AP-8 — A write is gated by the read before it

**Context.** [AP-3](#ap-3--enforce-at-the-storage-port) decorates only reads, so a subject who answers `404` on `GET` could still `DELETE` the entity by id.
The decorator's own write methods are not a usable seam: no API write reaches them.
`DirectEntityEventPublisher` writes through the `@StorageAdapter` bean, and `OutboxEntityEventPublisher`
through `PostgresEntityRepository.deleteWithEvent`/`updateWithEvent`, so a gate there protects
neither backend. `AbstractApiController#patch` already read through the port before writing.

**Decision.** The controller reads the target through the injected, policy-decorated `EntityRepository`
before every `update` and `delete`, and an empty read answers `404` before anything is written.
`delete(String id)` is replaced by `delete(String id, Class<?> entityClass)`, each controller passing the
class its `retrieve`/`patch` uses. The gate *is* that read, so the PDP sees action `read`; there is no
separate `update` or `delete` request.

**Consequences.**
* "Cannot read ⇒ cannot write" holds by construction, and the `404` is the standard not-found body,
  indistinguishable from a missing id ([AP-5](#ap-5--a-denied-read-answers-404-a-denied-order-answers-403)).
* An owner policy written for reads ([UC-7](./USE_CASES.md#uc-7--a-provider-manages-its-own-restricted-entity))
  also lets the owner update and delete, with no write rules to author.
* `mode: observe` lets the write through and logs the would-be denial; the log line carries the HTTP
  method, so a `DELETE` or `PATCH` is told apart from a `GET`.
* The decorator's write methods decide nothing: they delegate to the `@StorageAdapter` bean and then
  evict the `CompositionCache`/`CursorMemo` entries the write invalidates (only direct port writers
  reach them). Its exemption in
  [`ControllerStorageBoundaryTest`](../../all-in-one/src/test/java/org/fiware/tmforum/architecture/ControllerStorageBoundaryTest.java)
  stays. A new rule there allows only `AbstractApiController` and `AbstractSubscriptionApiController` to call
  `EntityEventPublisher.updateWithEvent`/`deleteWithEvent`, so no controller can skip the read.
* Cost, also with the feature off: every `DELETE` makes one extra `get` (cacheable on NGSI-LD), as `PATCH`
  already did. A `DELETE` of a missing id answers `404` before any write.
* Cost, also with the feature off: an entity that cannot be mapped on read (the `get` fails or comes back
  empty) can no longer be deleted through the API, as it already could not be patched. That is a small
  departure from a switched-off feature changing nothing ([AP-6](#ap-6--optional-default-allow-and-every-decision-the-paps)); such
  an entity has to be removed in storage directly.

**Alternatives.**
* *Gate in the decorator's `deleteDomainEntity`/`updateDomainEntity`.* Rejected: the publishers bypass the
  decorator on both backends, so the gate would never run.
* *Send action `update`/`delete` to the PDP* (ARCHITECTURE "[Actions](./ARCHITECTURE.md#the-decision-model)").
  Deferred: it needs a write-aware decorator API, and policies would need write rules authored for them.

---

## AP-9 — Hide references the subject may not read

**Context.** `ReferenceValidationService` reads through
[`ReferenceReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/ReferenceReadRepository.java),
a second port that the [AP-3](#ap-3--enforce-at-the-storage-port) decorator never sees. Referencing a
hidden entity answered success where an unknown id answered `400`, an existence oracle over every
restricted id, and a pinned reference leaked the hidden entity's current version label. There were two options: decorate the
port, or document the oracle as a limitation.

**Decision.** Option 1. `PolicyEnforcingReferenceReadRepository`, a `@Primary` decorator of
`ReferenceReadRepository` injecting the `@StorageAdapter` bean, drops every reference the request's
subject may not read, so a hidden entity resolves exactly like an unknown id. It reuses the gate of
`PolicyEnforcingEntityRepository.get` (same cache, same `observe` mode, no local exemption) and keys it on
the stored type, not on the type the reference claims. Without a request (migration, outbox,
notifications) it passes through.

**Consequences.**
* The oracle and the version label are closed. A reference pinned to a hidden target reads "does
  not exist", like one to a nonexistent entity.
* The `tmforum.references` metric now counts a hidden reference as unresolved.
* Cost: one port call plus, per governed reference, one entity read (and composition reads on a cache
  miss) and one cached decision. Validation is no longer a single query on PostgreSQL. The reference
  lookups of one request may name at most `max-references` ids in total (distinct within each list,
  summed over all of them); the lookup that passes it answers `400` before it reads, so one body cannot
  turn into an unbounded number of reads and PDP calls. The count depends on the request alone and opens
  no oracle. `max-contract-offerings` is checked on the body when the order or quote handler is entered,
  before any reference is read.
* A PDP outage in `enforce` reads as a missing reference (`400`), like `get`'s `404`, and each governed
  reference costs its own failing PDP call. A `503` is not answered, because it would separate an
  existing governed id from an unknown one during the outage. With the default `fail-open: false`, every
  write referencing a governed entity therefore fails with that `400` while the PDP is down; before this
  decision such writes succeeded. The `WARN` log of the failing PDP call names the policy.
* Timing is not hidden. A hidden reference costs an entity read and, on a cache miss, a PDP call, while
  an unknown id costs neither, so latency can still tell them apart. `get`'s `404` has the same channel
  ([AP-5](#ap-5--a-denied-read-answers-404-a-denied-order-answers-403)).
* A `PATCH` that revalidates an order still naming an offering the patcher can no longer see now fails
  with `400`. This holds because `AbstractApiController.patch` runs its check under the request's
  `PropagatedContext`, and the handlers that enter `create`/`patch` after an async step wrap the call
  in `inRequestContext` with the context captured at handler entry. Without a request the decorator
  passes through, so a request-driven lookup that loses the context would reopen the oracle.
* A module without a governed type's carrier cannot decide that type, so it drops such references
  under `enforce` (`400`, as for an unknown id), even permitted ones
  ([AP-10](#ap-10--carriers-and-resource-views-live-in-the-shared-models-modules)). Free-typed refs (`@referredType`)
  make this reachable, so every module whose refs may name a governed type depends on the carrier's
  shared-models module: document-management, service-catalog, service-inventory and
  service-order-management depend on `product-shared-models` for `ProductSpecification`
  (`entitySpecRelationship`). The fail-closed branch stays as a safety net for a future type.
* The contract check's original premise that
  creating an order or quote never evaluates catalog (it read the offering through the delegate, so an
  invisible offering still resolved) is superseded: catalog is evaluated once per (policy, subject)
  during reference validation, and a catalog-hidden offering under a local href answers `400` before
  the contract check.
* Inline offerings (`…[].product.productOffering`) are reference-validated on order and quote writes
  when access policies are enabled, like direct ones. An order or quote naming an unknown inline
  offering used to be created and is now rejected with `400`. This is what keeps a hidden inline
  offering from skipping the contract check.
* **No external-href bypass** (decided by the product owner). In `enforce`, a reference whose id names
  a governed type (`GovernedEntityTypes.ALL` plus `additional-governed-types`) is validated as local
  under any href, a `references.external-hosts` one included (`ReferenceClassifier` through
  `GovernedExternalReferences`). A hidden or unknown id there answers the same `400` and counts
  `local/unresolved`; a visible one resolves, keeps the type and version guard and is contract-checked
  (`403` on a denial). The decision depends on the body alone, so it opens no oracle. The cost: a
  reference to another deployment's entity of a governed type, named by its NGSI-LD id under that
  deployment's href, is no longer accepted unvalidated. `observe` keeps the external classification and
  logs `Observe mode skips the external reference …` at `INFO`.
* A `read` decision that fails in `ContractPolicyCheck` answers `503`, as a failing contract
  decision does, instead of hiding the offering (decided by the product owner). Reference validation
  has usually answered `400` for that offering already; the `503` covers a decision that expired
  between the two.
* The policy resource views live in the shared-models modules, next to their carriers, so every module
  that validates a governed reference can render it
  ([AP-10](#ap-10--carriers-and-resource-views-live-in-the-shared-models-modules)).

**Alternatives.**
* *Option 2: leave the port undecorated and document the oracle.* Rejected: it reduces the `404` of
  [AP-5](#ap-5--a-denied-read-answers-404-a-denied-order-answers-403) to a visibility nicety against
  any caller that can POST a referencing entity.
* *Skip a hidden offering under an external href like an unknown external id.* Rejected by the product
  owner: an order or quote could be written for an offering the caller may neither see nor contract for.
* *Enforce the contract policy on a hidden offering under an external href* (`403`). Rejected: the
  `403` confirms that the offering exists.
* *Reject any governed-type reference under an external href whose id is stored locally.* Rejected:
  that answer differs from an unknown external id's and is itself an oracle.
* *Reject every governed-type reference under an external href, behind a flag.* Not taken: validating
  it as local closes the bypass as well and still accepts a visible one; a flag would reopen it.
* *Skip the offering when the contract check's `read` decision fails, like a denial.* Rejected: it
  writes an order or quote without its contract check whenever the PDP is down.

---

## AP-10 — Carriers and resource views live in the shared-models modules

> **Amended by [AP-11](#ap-11--one-plain-access-policy-as-a-schema-extension).** The placement stands. What
> the carriers read changed: every carrier reads the top-level `accessPolicy` (`PolicyBinding.ACCESS_POLICY`),
> the offering and specification carriers also tag a term's `accessPolicy` and the `authorizationPolicy`
> characteristic `LEGACY_VISIBILITY`, and none reads `contractPolicy`.

**Context.** A [`PolicyCarrier`](../../access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyCarrier.java)
reads the policies off a domain class, and a
[`PolicyResourceView`](../../access-policy/src/main/java/org/fiware/tmforum/accesspolicy/PolicyResourceView.java)
renders it for the PDP, so both need the SPI and the domain class. The SPI is in `access-policy`, below
`common`, and the domain classes are in the shared-models modules or the API modules. Every module that
validates a reference to a governed type has to decide it too
([AP-9](#ap-9--hide-references-the-subject-may-not-read)), not only the module serving it
([open question 2](./ARCHITECTURE.md#open-questions)).

**Decision.** The carriers (`ProductOffering`, `ProductSpecification`, `Catalog` and `Category` in
`product-shared-models`, `ServiceSpecification` in `service-shared-models`) and their resource views
(the `policyview` packages) live in the shared-models modules, next to the domain classes. `Catalog`
moved from `product-catalog` to `product-shared-models` and kept its package `productcatalog.domain`.
`access-policy` sees no domain, `common` or NGSI-LD class, which
[`DomainBoundaryTest`](../../access-policy/src/test/java/org/fiware/tmforum/accesspolicy/architecture/DomainBoundaryTest.java)
asserts. The views moved there from the API modules once reference validation needed them too.

**Consequences.**
* Every module that validates a governed reference depends on the carrier's shared-models module, or
  it cannot decide that type and fails closed: such a reference answers `400` under `enforce`, even a
  permitted one ([AP-9](#ap-9--hide-references-the-subject-may-not-read)). A type without a view is
  denied (`Source.ENTITY_UNRENDERABLE`), and two views of related types fail the boot.
* With the feature on, `PolicyCarriers` loads every carried type in every consumer, so each needs the
  types' full class closure at runtime. The shared-models modules take their siblings only as
  `provided`, so `agreement`, `party-role`, `usage-management`, `document-management` and
  `customer-bill-management` declare `resource-shared-models` (and `customer-bill-management`
  `service-shared-models`). Without them the context fails with `NoClassDefFoundError`, and only when
  the feature is on; `PolicyCarriersStartupTest` in `party-role` and `customer-bill-management` guards
  it.
* Cost: a view renders the entity apart from the serving API's mapper, so the two can drift.
  `ResourceViewEquivalenceTest` (product-catalog) and `ServiceSpecificationViewEquivalenceTest`
  (service-catalog) compare them.

**Alternatives.**
* *Carriers in each API module.* Rejected: a module validating a reference to another module's type
  could not decide it, and the reference port would be an oracle again or deny every such reference.
* *Carriers in `access-policy`.* Rejected: it would depend on the domain classes and drag `common` and
  the mapping library below `common`.

---

## AP-11 — One plain access policy as a schema extension

**Context.** AP-2 read the policies where the Dataspace Protocol side keeps them: an access policy and a
contract policy on an offering term, an `authorizationPolicy` characteristic on a specification, and
`dspace:scope` on each rule to tell this project which rules to evaluate where. That model diverged from
`fdsc-edc`: the connector binds a policy by where it is attached (a term's `accessPolicy` is its EDC access
policy, its `contractPolicy` the EDC contract policy), while this project selected rules by `dspace:scope`, DSP
vocabulary the TMF specs do not define. The DSC's `contract-definition.json` also requires both term keys, so a
provider could not write only one
([what a provider must write](./POLICY_ROUND_TRIP.md#what-a-provider-must-write)). Reading the rules out of a body meant this
project half-parsed ODRL (scope narrowing, uid keying, context and keyword checks), against AP-1. And the
`contractPolicy` belongs to the connector: it governs a DSP negotiation, not a TMF order.

**Decision.** Every governed entity (`ProductOffering`, `ProductSpecification`, `ServiceSpecification`,
`Catalog`, `Category`) carries at most one plain ODRL policy, as a top-level `accessPolicy` schema extension
under a `@schemaLocation` whose schema is, or `allOf`s,
[`tmf-access-policy.json`](../../extension-schemas/tmf-access-policy.json)
(`$id` `https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json`;
draft 2020-12, `accessPolicy` an object, nothing required). The body is opaque: it is forwarded to the PDP
untouched, with the ODRL `action` of the request (`read` = visible, `use` = orderable or quotable) as the
only discriminator.

| Binding | Before (AP-2) | After (AP-11) |
|---|---|---|
| top-level `accessPolicy` on `ProductOffering`, `ProductSpecification`, `ServiceSpecification` | not read | `PolicyBinding.ACCESS_POLICY`: asked at `read` and `use` |
| top-level `accessPolicy` on `Catalog`, `Category` | read, `catalog`-scoped rules | `ACCESS_POLICY`: asked at `read`; not at `use` (containers, below) |
| `productOfferingTerm[].accessPolicy` | read, `catalog`-scoped rules | `LEGACY_VISIBILITY`: asked at `read` only, while `legacy-bindings` is on |
| `productOfferingTerm[].contractPolicy` | read, `contract.negotiation`-scoped rules | not read |
| `authorizationPolicy` characteristic | read, rules scoped `catalog` or `contract.negotiation` | `LEGACY_VISIBILITY`: asked at `read` only, while `legacy-bindings` is on |

The individual choices:

1. **`scope` leaves the PDP request.** `protocol: "tmf"` and `action` carry the purpose. A PAP whose rules
   are keyed on a scope configures `access-policy.pdp.request-scopes` (action -> scope string, empty by
   default); `scope` is sent only for an action that has an entry. Confirmed by the product owner: a PAP
   shared with the connector that keys rules on `scope` must set `request-scopes`.
2. **The binding decides the purpose, never the body.** `CarriedPolicy` carries a `PolicyBinding`. A legacy
   binding is a visibility policy: asked at `read`, skipped at `use`. `access-policy.legacy-bindings` (default
   `true`, deprecated, a `WARN` at startup while it is on) switches legacy bindings off for every action. It is
   applied at resolution, per call, so a cached `CompositionNode` does not depend on it.
3. **`use` asks the entity's own policy and the policies it is composed of, never a container.** At `use` the
   resolution walks the offering's top-level policy and its non-container composition (its
   `ProductSpecification` and that spec's `ServiceSpecification`s), without legacy bindings. Catalogs and
   categories are left out by type, however they are linked (the container index, `offering.category`,
   `Category.parentId`), and the container index is not asked. An unreadable or too-deep category reached over
   `offering.category` is therefore not recorded at `use` either. This removes only the containers' `use`
   evaluation, not their effect on orders: the order and quote paths read the offering through the `read`
   gate first (reference validation, then `ContractPolicyCheck`), and that gate resolves at `read`,
   containers and their failures included. A container whose `read` policy hides the offering, and an
   unreadable or too-deep category (fail-closed, a too-deep one even under `fail-open`), still make the order
   or quote `400` as before. A missing category is a confirmed absence and restricts nothing at either action.
   *(Superseded by AP-12.)* `ContractPolicyCheck` refused, without a PDP call, every policy whose
   `use`-applicable rules might constrain the caller-written order or quote, behind a switch asserting the PDP
   requirement below. Since AP-12 the `use` resource is the offering and nothing is refused up front.
4. **Filter, then collapse.** Both bindings are collected; the binding/action filter runs first, then
   bodies collapse by canonical digest, and different bodies must all permit. A body present under both
   bindings therefore survives at `use` through its `ACCESS_POLICY` entry, whose location and label are kept.
   No precedence is needed: a legacy binding can only narrow access.
5. **Digest keying instead of uid.** A policy is keyed by `CanonicalJson.policyDigest`. `odrl:uid` (or `uid`,
   `@id`) is only a label for the audit and `AccessDecision.policyUid`, else the digest. Two different bodies
   with one uid are two policies, no longer a `CONFLICTING_UID` failure; `DecisionKey` has no uid part. The
   only body-level unreadable reasons left are a null entry and a non-object.
6. **Audit.** `AccessAuditRecord.scope` became `action`, in the list summary and in the logging sink's
   structured fields too: the logged key `scope` with `catalog`/`contract.negotiation` is now the key `action`
   with `read`/`use`.
7. **Schema location.** The project ships `extension-schemas/tmf-access-policy.json`. An entity that needs
   another extension too names its own schema, which must `allOf` this one; the migrator never overwrites a
   foreign `@schemaLocation`.
8. **Visibility follows the whole body.** The old resolver sent a body at `read` only if it had a
   `catalog`-scoped rule, else the default decision applied. Now every body is sent whole at `read`, legacy ones
   included, and the engine does not soften this.
9. **The detector's vocabulary is configuration.** The prefixes, trusted remote `@context`s and subject-side
   operands that `ResourceConstraintDetector` expands with (`access-policy.resource-constraints.*`) default to
   the former constants; the DSP vocabulary appears under `access-policy/src/main` only in those defaults,
   which `DspVocabularyGuardTest` asserts.

`migrate-access-policies` ([data-migrator](../../data-migrator/README.md#migrate-access-policies)) moves a
single legacy body to the top level. `--remove-legacy` removes only the `authorizationPolicy` characteristic,
never a term's `accessPolicy`: `fdsc-edc` still reads that one as the EDC access policy, so the duplication is
deliberate. The characteristic is not free to remove either: the deployment applies it to the purchased service
at order activation, so `--remove-legacy` must not be passed while order activation still reads it. Its
data-plane rules are not access rules, and a plain `--apply`, which copies the body whole, turns them into
access rules of the top-level policy (`previously-ignored-rules` flags such bodies). A body holding data-plane
rules is therefore split by hand before migrating: the provider writes the top-level policy with the access
rules only, and the migrator reports `conflict` and leaves the entity alone. The same hand-written top-level
policy, with a `use` permission, is the way to keep a `governs-orders` entity orderable without editing a body
another component reads ([README § Upgrading](./README.md#upgrading-to-one-plain-access-policy)).

**Consequences.**
* A provider writes one policy per entity, in plain ODRL, and it means the same on every storage. The
  connector keeps its own term policies; this project no longer pretends that one body is evaluated the same
  way on both paths.
* **An orderable offering's own and composed policies must grant `use`.** Under ODRL's default deny, an
  offering whose top-level (or composed spec's) policy has no `use`-applicable permission cannot be ordered or
  quoted. A container's `use` rules no longer gate orders; a container that hides the offering at `read`, and
  an unreadable or too-deep category, still refuse it through the `read` gate.
* **No `contractPolicy` bridge.** From the deploy until the provider writes a top-level policy, an offering
  whose orders were gated only by a term's `contractPolicy` falls back to the default decision at `use`
  (default allow, AP-6). The same holds for `contract.negotiation` rules in an `authorizationPolicy`
  characteristic: it is a legacy binding, skipped at `use`, so it stops gating orders at the deploy. The
  migrator reports such terms as `contract-policy-dropped` and such specifications as `governs-orders`. The
  window is avoidable: the previous release does not read a top-level `accessPolicy` on an offering or
  specification, so the provider writes it, with the `use` permission, before deploying
  ([upgrade procedure](./README.md#upgrading-to-one-plain-access-policy)). Accepted risk: under the default
  `default-decision: allow`, preventing the window rests on the operator. Two safety nets support it: the dry
  run exits with code `3` when it reports `contract-policy-dropped`, `governs-orders` or `unorderable`, so a
  rollout pipeline can stop on it, and `access-policy.default-decision-use: deny` makes an offering without a
  policy unorderable at `use` while leaving `read` at `default-decision`, so the window fails safe instead of
  open.
* **Visibility changes on deploy (choice 8).** A body without a `read`-applicable permission (an EDC-style term
  `accessPolicy` with only `odrl:use`, an `authorizationPolicy` with only `contract.negotiation` rules, a
  top-level policy with only `use` rules) hides its entity under ODRL default deny from the deploy on, before
  any migration. That is certain under exact action matching at the PDP; under ODRL's `includedIn` hierarchy a
  `use` permission also grants `read`, so a `use`-only body stays visible. Conversely, a body the previous
  release failed closed on (an unknown or misplaced `dspace:scope`, a uid collision, an untrusted context) is
  now forwarded whole and may permit, and rules the previous release dropped at `read` (unscoped, or scoped
  other than `catalog`) now reach the PDP. The dry run flags all of these (`hidden-on-deploy`,
  `previously-unreadable`, `previously-ignored-rules`, `previously-not-read`) before the deploy
  ([upgrade procedure](./README.md#upgrading-to-one-plain-access-policy)).
* **PDP requirement.** Every body reaches the PDP whole at `use`, `read` rules included. The PDP must answer a
  request with action `a` from rules whose action is `a` or broader, never from a narrower one. Exact action
  matching and ODRL's `includedIn` hierarchy (`read` is included in `use`, so a `read` rule never answers a
  `use` request) both qualify. A PDP that ignores `action`, or lets a narrower rule answer a broader request,
  cannot express UC-2. This holds for every PDP behind this API, the connector's included. Since AP-12 the `use`
  resource is the offering, so this requirement no longer guards against a caller-shaped resource.
* Every deployment must serve `tmf-access-policy.json` (or a schema that `allOf`s it) at a URL the API
  reaches; an unreachable `@schemaLocation` answers `400`.
* Log consumers must follow the audit rename: queries, dashboards and alerts on `scope` move to `action`.
* Cost: a container can no longer restrict who orders what it lists without also hiding it. That restriction
  belongs on the offering's own policy.

**Alternatives.**
* *A typed `accessPolicy` field in the OpenAPI specs under `api/tm-forum/`.* Rejected: it diverges from TMF,
  and touches the codegen of 21 modules plus all-in-one's 24 executions, for a field the schema extension
  already carries.
* *Keep `dspace:scope` as the discriminator.* Rejected: DSP vocabulary in a TMF API, and it requires reading the
  rules out of the body.
* *A bridge reading `contractPolicy` as a `use` policy.* Rejected: it belongs to the connector's negotiation and
  would keep the two-policy model alive.
* *Soften choice 8 in the engine (send a body at `read` only if it has a `read` rule).* Rejected: that is a
  body-reading switch again. The dry run makes the change visible instead.
* *Ask containers at `use` too.* Rejected: `use` asks only the policies the offering itself agreed to, its own
  and those of what it is composed of. A container's policy usually has only `read` rules, so under the PDP's
  default deny it would refuse every order of every offering it lists.

## AP-12 — At `use` the PDP judges the offering, not the order

**Context.** At `use`, `ContractPolicyCheck` sent the order or quote being written as the PDP resource. Every
field of it is caller-written, so a rule on the resource could be satisfied by the caller: an owner clause
admits whoever names itself `provider` on its own order. To prevent that, the check refused without a PDP call
every policy whose `use`-applicable rules `ResourceConstraintDetector` could not prove subject-side, and a
switch, `access-policy.pdp.matches-action`, decided whether `read` rules counted too. The detector knows the
DSP and `vc` vocabularies, not the PAP's: it reads `ovc:leftOperand: "$.credentialSubject.country"`, a claim
of the caller's credential, as a resource operand. No credential-claim rule could therefore be decided at
`use`, and one such rule vetoed the whole policy, however its other rules read. The migrator's dry run
reported such bodies as `refused-at-use`.

**Decision.** At `use` the PDP resource is the offering that carries the policy, rendered as the `read` gate
renders it (`type` `product-offering`, the offering's `id`, `entity` as `GET` returns it), and the check
refuses nothing up front. A policy composed from the offering's specification is sent with the offering
too. The order or quote stays the *written* resource of the audit record (`writtenType`, `writtenId`) and of
the log lines, but never reaches the PDP.

**Consequences.**
* Credential-claim rules (`ovc:leftOperand`, `dspace:*`, `vc:*` operands) are decided at `use`, by the PDP.
* A rule on an order field (the order's `relatedParty`, its items, its prices) finds no such field on the
  offering and never matches. A provider that needs order contents in the decision has no way to express it;
  nothing could express it safely before either.
* A `tmf:relatedParty` owner clause and an `odrl:target` are judged against the provider's offering, so a
  caller can no longer satisfy them by what it writes. They mean the same at `use` as at `read`.
* `access-policy.pdp.matches-action` has no reader. A deployment that still sets it boots, and
  `AccessPolicyConfigurationGuard` logs a `WARN` that the key is ignored. The action-matching requirement on
  the PDP stays (AP-11), since it is what keeps a `read` rule from granting `use`.
* `ResourceConstraintDetector` stays only for the cache key: it decides whether the resource digest enters a
  `DecisionKey`, at `read` and at `use`. Its `access-policy.resource-constraints.*` vocabulary therefore only
  narrows or widens verdict sharing. `read` and `use` decisions on one offering keep distinct keys, because the
  key includes the action. `migrate-access-policies` still flags `unorderable` bodies, and no longer
  `refused-at-use`.
* An unreadable policy (a null or non-object body, a composed entity that cannot be read) still fails closed
  and refuses the write, and so does an offering that cannot be rendered. Only the subject-side refusal stops
  vetoing.

**Alternatives.**
* *Keep the order, classify operands by the PAP's definition.* Rejected: `ovc:leftOperand` holds a JSON path,
  and telling a claim path from a resource path means mirroring the PAP's operand semantics here (against
  AP-1). Every PAP extension would need a detector change before it could be used at `use`.
* *Keep the order, refuse per rule instead of per policy.* Rejected: dropping rules from a body before
  forwarding it rewrites the provider's policy, so the PDP decides a policy nobody wrote, and the
  resource-side rules still could not be decided.
