# Architecture: per-entity access policies

> **Status: implemented**, except [Rollout](#rollout) phase 6 (predicate push-down, infrastructure callers by
> policy). The code is the reference where this text and it differ. [DECISIONS.md](./DECISIONS.md) records the
> decisions this rests on and the alternatives weighed against them.

- [Goals and non-goals](#goals-and-non-goals)
- [Overview](#overview)
- [Why at the storage port](#why-at-the-storage-port)
- [The decision model](#the-decision-model)
- [Where a provider writes a policy](#where-a-provider-writes-a-policy)
- [How inherited policies are found](#how-inherited-policies-are-found)
- [Components](#components)
- [Identity: who is calling](#identity-who-is-calling)
- [The PDP contract](#the-pdp-contract)
- [Pagination](#pagination)
- [Writes: ordering and quoting](#writes-ordering-and-quoting)
- [Bypass: no caller is exempted locally](#bypass-no-caller-is-exempted-locally)
- [Caching](#caching)
- [Defaults and failure modes](#defaults-and-failure-modes)
- [Audit](#audit)
- [Configuration](#configuration)
- [Testing](#testing)
- [Rollout](#rollout)
- [Open questions](#open-questions)

## Goals and non-goals

**Goals**

* A policy carried by a TMForum entity governs every access to that entity, whoever is calling.
* Two separable layers: **visibility** (may the subject see it at all) and **contractability** (may
  the subject order it).
* Constraints may reference the calling subject's verified credential claims — which is what makes
  "participants established in DE, AT or CH" expressible.
* Pagination stays TMF630-correct: `X-Result-Count`, `X-Total-Count`, the `Link` relations and the
  `206` status describe the collection **as the caller sees it**.
* **Optional and inert when off.** With `access-policy.enabled` unset, no bean is created, no
  behaviour changes, and no call leaves the process.
* **No coupling to one policy engine or identity stack.** The project depends on an endpoint
  contract, not on a product.

**Non-goals**

* A policy language or an evaluation engine. Evaluation is delegated.
* Authentication as a product feature. The filter validates a token because it needs a subject; it
  is not a general security layer for these APIs, and the gateway in front keeps doing its job.
* Entitlement to whatever service a product grants. That is enforced elsewhere, after an order
  completes (plane 1 in [ANALYSIS.md](./ANALYSIS.md#plane-1--the-data-plane-policy-authorizationpolicy)).
* Row-level security on arbitrary entity types. The feature targets the catalog, ordering and quote
  resources; see [The decision model](#the-decision-model).

## Overview

A new `access-policy` module, three beans, all `@Requires(property = "access-policy.enabled", value = "true")`:

| Bean | Kind | Job |
|---|---|---|
| `SubjectResolutionFilter` | `@Filter(MATCH_ALL_PATTERN)` `HttpServerFilter` | validate the bearer token, publish a `Subject` as a request attribute |
| `PolicyEnforcingEntityRepository` | `@Primary` decorator of `EntityRepository` | filter what the storage port returns; refill pages; recompute the total |
| `PolicyDecisionPoint` | `@Client`-backed service | ask the external PDP, cache the answer |

```mermaid
flowchart TD
  req([HTTP request]) --> fff[ForwardedForFilter]
  fff --> srf[SubjectResolutionFilter<br/>token -> Subject, request attribute]
  srf --> ctl["AbstractApiController#list / get"]
  ctl --> dec[PolicyEnforcingEntityRepository]
  dec -->|unfiltered reads:<br/>composition walk| adapter["@StorageAdapter EntityRepository<br/>(NGSI-LD or PostgreSQL)"]
  dec --> adapter
  dec --> pdp[PolicyDecisionPoint]
  pdp -->|POST /validate| ext([external PDP])
  ctl --> pf[PaginationFilter<br/>Link, counts, 206]
  pf --> resp([HTTP response])
```

Nothing in the ~44 controllers changes for reads. The decorator sits under them, returns a
`PagedResult` that is correct for the caller, and `AbstractApiController#list` and `PaginationFilter`
produce correct headers from it exactly as they do today.

## Why at the storage port

Three seams were candidates: an `HttpServerFilter` over the serialised response, the controllers, or
the storage port.

**The response filter cannot work here.** `PaginationFilter` derives `X-Total-Count`, the `next` and
`last` link relations and the `200`/`206` status from the total that
[`AbstractApiController#list`](../../common/src/main/java/org/fiware/tmforum/common/rest/AbstractApiController.java)
stashed, which comes from the broker and counts the **unfiltered** set. Removing items from the body
afterwards leaves every one of those describing a collection the caller is not allowed to see:
wrong counts, `next` links that page through hidden entities, and `206 Partial Content` asserting a
subset of something invisible. The filter would have to reach back and rewrite state an earlier
stage already computed.

**The controllers are the wrong altitude.** Forty-four list endpoints call
`AbstractApiController#list`, but reads also happen through `get`, through `listPolymorphic`, and
inside `ReferenceValidationService`. Enforcing per controller means enforcing in some of those.

**The storage port is the single seam.** Every read goes through
[`EntityReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/EntityReadRepository.java).
A decorator there sees `get`, `findEntities` and `findEntitiesPolymorphic`, can refill a page by
asking the delegate for more, and returns a `PagedResult` whose `items` and `totalCount` are both
the caller's view. Everything above it — the request attributes, the headers, the status — then
follows without modification.

**Reference validation is a second port.** `ReferenceValidationService` reads through
[`ReferenceReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/ReferenceReadRepository.java),
which the entity decorator does not see. `PolicyEnforcingReferenceReadRepository` decorates it: every
reference to a governed entity goes through the same gate as `get`, keyed on the stored type, and one
the subject may not read is dropped, so it resolves like an unknown id, version label included. Without
a request (migration, outbox, notifications) the lookup passes through unfiltered. A controller handler
that enters `create` or `patch` after an async step (a storage read, an attachment upload) must
therefore capture `PropagatedContext.getOrEmpty()` at handler entry and wrap that call in
`AbstractApiController.inRequestContext`. Otherwise its references are validated without a decision.
See [AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read).

It also keeps the feature honest about [C1](./ANALYSIS.md#constraints-that-shape-any-solution): the
decorator is one `@Requires`-gated bean. Off, it does not exist, and the active `@StorageAdapter` bean
is injected directly as it is today.

## The decision model

**Resources.** Which entity types carry governable policies:

| Entity | Module | Governed by |
|---|---|---|
| `ProductOffering` | `product-catalog` | its own `productOfferingTerm` policies, plus those of its `ProductSpecification` and that spec's `ServiceSpecification`s |
| `ProductSpecification`, `ServiceSpecification` | `product-catalog`, `service-catalog` | their own `authorizationPolicy` characteristics |
| `Catalog`, `Category` | `product-catalog` (carriers in `product-shared-models`) | their own top-level `accessPolicy` extension; a category also inherits from its parent categories and every catalog listing it |
| `ProductOrder`, `Quote`, `Agreement`, `Product` | ordering, quote, agreement, inventory | party scoping, not offering policies — see [Open questions](#open-questions) |

Every other entity type is ungoverned: the decorator short-circuits on type before anything else, so
`party-catalog`, `usage-management` and the rest cost nothing.

**Actions.** `read`, `create`, `update`, `delete`, `order`. The first four map from the HTTP method;
`order` is a `ProductOrder` or `Quote` referencing an offering.
For now `update` and `delete` are enforced as the `read` decision at scope `catalog`: the controller
reads the entity through the decorated port before writing it, and a denial answers `404`
([AP-8](./DECISIONS.md#ap-8--a-write-is-gated-by-the-read-before-it)).

**Scopes.** The evaluation point, passed to the PDP so one policy can carry rules for several:

| Scope | Asked when | Denial means |
|---|---|---|
| `catalog` | reading a governed entity | omitted from the list; a direct `GET /{id}` answers `404` |
| `contract.negotiation` | creating or patching a `ProductOrder` or `Quote` | `403`, naming the offering |

These are the scope names the Dataspace Protocol side already uses, deliberately: a policy written
once is evaluated the same way on both paths ([C6](./ANALYSIS.md#constraints-that-shape-any-solution)).
The PDP additionally receives `protocol: "tmf"`, so a policy that genuinely needs to differentiate
can, while one that does not — almost all of them — does not have to.

**Derived visibility**, so a provider does not restate a policy on every related entity, runs
downwards only: an offering inherits the policies of its categories and of every catalog listing one
of them, and a category those of its parents and catalogs. A restricted catalog hides its contents
with no policy on the contents. There is no upward rule: a catalog is visible unless its own policy
(or, without one, `default-decision`) prevents it, so an empty catalog stays visible
([AP-2](./DECISIONS.md#ap-2--read-the-policies-the-entities-already-carry)).

## Where a provider writes a policy

**1 — on the offering**, in `productOfferingTerm`. This already exists and is already honoured by
the Dataspace Protocol side. The term needs a `@schemaLocation` that admits both keys, or the API
rejects it with `400` ([AP-01 finding](./AP-01_FINDINGS.md#what-a-provider-must-write)):

```json
"productOfferingTerm": [ { "name": "edc:contractDefinition",
  "@schemaLocation": "https://raw.githubusercontent.com/wistefan/edc-dsc/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas/contract-definition.json",
  "accessPolicy":   { … },
  "contractPolicy": { … } } ]
```

**2 — on a specification**, as an `authorizationPolicy` characteristic whose permission declares
`dspace:scope: "catalog"`. The scope is the discriminator: a permission *without* one keeps its
existing meaning elsewhere in the ecosystem (a data-plane policy applied after an order completes)
and is ignored here. That is what makes the feature additive rather than a migration.

**3 — on a catalog or category**, as a top-level `accessPolicy` extension. TMF620 gives neither a
characteristic array, so the entity names a `@schemaLocation` that admits `accessPolicy` and the
policy is stored in `Entity.additionalProperties`. No TMF620 change is needed, and nothing is
registered at the PDP: `CatalogPolicyCarrier` and `CategoryPolicyCarrier` read it from the entity
like every other carried policy. A `contractPolicy` there is not read. The policy governs the
catalog or category itself and everything inheriting from it (see the composition below). See
[POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#a-catalog-restricted-to-a-named-partner).

**4 — a deployment default**, for entities no policy resolves for. See
[Defaults](#defaults-and-failure-modes).

Policies **union, never override**: the effective policy set of an offering is the union over the
offering, its specification and that specification's services, its categories, their parent
categories and every catalog listing one of them, keyed by `odrl:uid`. A category's set is its own,
its parents' and its catalogs'; a catalog's is its own. Two different policies claiming one uid is
an error, not a silent pick.

How `PolicyResolver` builds it: each carrier lists the entities its type is composed of through
`PolicyCarrier#composedOf` (`ComposedReference(id, type)`, direct references only, no storage read):
an offering its `productSpecification` and its `category` entries, a category its `parentId`.
The walk reads each governed reference through the `@StorageAdapter` delegate, breadth-first and
skipping ids it already visited, so cycles and diamonds end, and an entity is first reached at its
shortest distance: a longer path to it cannot push it, or what lies above it, past the depth limit. It then runs **one**
`ScopedPolicyResolution.resolve` over the carried policies of every level. That pass collapses equal
uids (compared as canonical JSON) and turns different bodies under one uid into a `CONFLICTING_UID`
unreadable, logged at `ERROR`. A composed entity's locations are prefixed `<entity id>#<location>`,
so the collision names both sources. The root's locations stay unprefixed. A reference deeper than
`MAX_COMPOSITION_DEPTH` (8 along the shortest path; each category parent hop and each container hop
counts) is not read and becomes an unreadable. Bundles (`bundledProductSpecification`, `bundledProductOffering`) are not walked.

See [How inherited policies are found](#how-inherited-policies-are-found).

## How inherited policies are found

**Links held by the container.** TMF620 lets a provider build the tree from either side, and a
child only its container points at must not escape the container's policy. So a link counts from
either side: `ProductOffering.category` or `Category.productOffering`, `Category.parentId` or the
parent's `Category.subCategory`, and `Catalog.category`. A container carrier declares the types it
lists (`PolicyCarrier#containedTypes`, static: a category lists offerings and categories, a catalog
categories) and reports the links its entity holds (`PolicyCarrier#containedLinks`, from the entity
only). `PolicyCarriers` derives `containerTypes()`, `isContained(type)` and `isContainerId(id)` from
them. For every visited governed node whose type is contained, the root included, the walk looks its
id up in the **container index** and visits each container found like a composed node: prefixed
locations, cached under its own id, one depth level deeper, its own containers looked up in turn.
The `visited` set dedups a container reached both forwards and through the index. A type no carrier
contains (e.g. `ProductSpecification`) never loads the index, and one walk fetches it at most once.

The index (`ContainerIndex(stamp, containersByChild)`, contained id → containers listing it) is
built by scanning every container type **without a filter**. The obvious reverse query
(`Category` by `productOffering.id=<id>`) does not work on Orion-LD 1.9.0: a list of two or more
elements never matches (`KnownDeviation.MULTI_ELEMENT_LIST_NEVER_MATCHES`), so a category listing two
offerings would answer `[]` and they would escape its catalog's policy. The scan pages through
`findEntities` with no query and no sort (both brokers ignore `orderBy`) and only collects container
ids, since Orion-LD also leaves such lists out of a query's entities
(`KnownDeviation.MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY`). Each container is then read by id, 16 at a
time; its `containedLinks` go into the index and its node is seeded into the cache before the index
is stored, so the walk does not read it again. A read that fails fails the load, a container deleted
since the scan adds no link.

* **Limit.** More than `max-container-scan` containers fail the load. The scan first fetches the
  first page of each container type and fails as soon as the sum of their `totalCount`s exceeds the
  limit, so an over-limit deployment costs at most one call per container type.
* **Completeness.** Unsorted offset paging can skip an entity between pages, and a skipped container
  would let its children escape. Every page of a type must report the first page's non-null
  `totalCount`, and paging stops once that many distinct ids were read (a count of 0 after the first
  page), so no empty trailing page is requested. A short page before the count, more distinct ids
  than it, a changed count (a container created or deleted mid-scan) or a null count fails the load;
  the `ERROR` log names the type and both numbers, and for a null count `general.countHeader`.
* **A failed load** caches nothing; every node that needed the index records an `UnreadablePolicy`,
  so contained entities are denied, also under `fail-open: true`, since container writers can cause
  it. A load fails, too, once it runs longer than `access-policy.index-load-timeout` (60 s). The failure is remembered
  process-locally for `INDEX_FAILURE_RETRY_INTERVAL` (5 s), doubled with each further failure in a
  row up to `INDEX_FAILURE_MAX_RETRY_INTERVAL` (60 s), so a broker too slow for the scan is not
  rescanned every 5 s: within it no load starts (an index another process stored is still served). A
  container-type write or a successful store clears it.
* **One scan at a time.** Concurrent misses share one load, so a process runs at most one scan. A
  catalog or category write during a scan cancels it once the old index is evicted, since its result
  could not be stored; its callers then join one new scan, and only a second superseded scan fails
  them. Each further write during that scan cancels it again, so a steady stream of container writes
  replaces scans rather than stacking them.

**Listed roots.** The same Orion-LD deviation strips the root of a list decision: an offering whose
own `category` holds two ids reaches the decorator without them and would escape its categories in
lists while being `404` by id. List decisions therefore go through `PolicyResolver.resolveListed`,
which follows the listed entity's references and those of the root's stored node, read through
`CompositionCache.node` like a composed node (cached under the root's id, evicted by its writes). A
failing read is an unreadable at `<id>#storedComposition`; a root deleted since the list keeps its
listed references. The stored node's policies count as the root's own, next to the listed entity's,
so a policy in a dropped property list (two `productOfferingTerm`s) is not lost either; equal copies
collapse. The PDP `resource` still comes from the listed entity. A storage whose
`listsCompleteEntities()` is true (PostgreSQL) skips the read. A `get` uses `resolve`, since its
entity was read by id.

**Who may write a container.** A link held by the container needs no consent from the entity it
names: `ReferenceValidationService` only checks that the target exists, and the API adds no
ownership check. Who may write a catalog or category, and so list another party's entities, is not
decided by this project: the access-policy layer only decides reads, and the PDP is never asked about
a write. Restrict catalog and category writes in front of the API (gateway, identity layer). This
was decided for [AP-14](./TICKETS.md#ap-14--catalog-and-category-policies). What such a write can do
follows from the evaluation: through its `accessPolicy` a container decides over every offering and
category it lists. A denying policy hides them. A reused `odrl:uid` with another body
(`CONFLICTING_UID`) makes them unreadable, which hides them. A container can narrow the default
decision but never widen it: when every policy that applies to an entity came over a link a
container holds (`ResolvedPolicies.containerHeldOnly`), `default-decision: deny` still denies it
without asking the PDP, so a permitting container policy cannot expose an offering that carries no
policy of its own. A link the entity holds itself (an offering's `category`, a category's
`parentId`, any `composedOf` link of its own) counts as its consent, and the policies reached
through it replace the default as before. Every catalog or category
write also makes every process rebuild the index, and more than `max-container-scan` containers, or
container writes faster than a scan, make the index unreadable, which denies every contained entity.
A failed or timed-out index load increments the counter
`tmforum.access-policy.container-index.failures` (tag `cause`: `failed` or `timeout`) when a
Micrometer registry is present, so an operator can alert on it.
Because container writers can cause them, these unreadables are fail-closed: a failed or over-limit
index, a uid collision that involves an inherited copy, and a depth overrun through a container deny
even under `fail-open: true` (`UnreadablePolicy.failClosed`), so `fail-open` never lets a container
write lift a restriction. Every deployment should therefore restrict catalog and category writes at
the gateway.


## Components

### `access-policy` module

A new Maven module beside `storage-api`, depended on by `common`. It must not depend on `common`
(the dependency runs the other way) and must not know about any module's domain classes — it works
against an interface the governed types implement, or against a small SPI that maps a domain object
to "the policies it carries". Keeping it that way is what prevents the feature leaking into the 21
API modules.

```
access-policy/src/main/java/org/fiware/tmforum/accesspolicy/
  AccessPolicyProperties.java          @ConfigurationProperties("access-policy")
  Subject.java                         record Subject(String identity, Map<String,Object> claims, Instant expiresAt,
                                              String credentialFingerprint, String token); ANONYMOUS
  SubjectResolutionFilter.java         @Filter(MATCH_ALL_PATTERN), HttpServerFilter, Ordered
  PolicyCarrier.java                   SPI: carriedType(), entityTypes() (the NGSI-LD type segments of its ids;
                                              eviction ignores any other id), id(entity), hasOwnType(entity, id),
                                              carriedPolicies(entity); default composedOf(entity), containedTypes(),
                                              containedLinks(entity), resolve(entity, scope)
  PolicyCarriers.java                  registry of the carrier beans; isGoverned(type) short-circuits ungoverned
                                              types, resolve(entity, scope) never throws
  PolicyScope.java                     enum CATALOG | CONTRACT_NEGOTIATION, the dspace:scope values evaluated here
  CarriedPolicy.java                   record CarriedPolicy(String location, Object value): one raw policy
  ResolvedPolicies.java                record ResolvedPolicies(Map<uid, policy> policies, List<UnreadablePolicy>
                                              unreadable, boolean containerHeldOnly); NONE; isEmpty() only when both are
                                              empty; containerHeldOnly: no policy came over a link the entity holds
  UnreadablePolicy.java                record UnreadablePolicy(String location, String policyUid, String reason,
                                              boolean failClosed); decision(failOpen), which failClosed
                                              (container-derived unreadables) ignores
  ScopedPolicyResolution.java          validation, uid de-duplication and narrowing to the rules at one scope
  PolicyResolver.java                  composition walk, container index scan, resolveListed, over the *delegate* port
  ComposedReference.java               record ComposedReference(String id, Class<?> type): one composedOf entry
  ContainerIndex.java                  record ContainerIndex(String stamp, Map<contained id, containers>)
  CompositionCache.java                cache `policy-compositions`: one walked node per composed entity id, plus the
                                              container index and its stamp; single-flight, generation guard
  PolicyResourceView.java              SPI: viewedType() + view(entity), the TMF object GET returns; implemented in
                                              the shared-models module holding the type's carrier
  PolicyResourceViews.java             registry of the view beans, same subclass lookup as PolicyCarriers
  PolicyResourceRenderer.java          view + the HTTP codec's JsonMapper -> Map, outside the request's `fields`
  PolicyDecisionPoint.java             @Client-backed, reactive, @Cacheable
  ValidationRequest.java               the PDP wire model
  AccessDecision.java                  record AccessDecision(boolean permitted, String reason, String policyUid,
                                              Source source); Source POLICY | PDP_FAILURE | UNREADABLE_POLICY |
                                              ENTITY_UNRENDERABLE | DEFAULT
  PolicyEnforcingEntityRepository.java @Primary decorator of EntityRepository
  PageRefill.java                      page refill within max-scan, total-count; resumes from a memoised boundary
  CursorMemo.java                      cache `cursor-memo`: where filtered offset F begins in storage, per subject
                                              and query; generation + shared stamp, see Pagination (AP-19)
  QueryKeyEncoding.java                injective JSON encoding of an EntityQuery for the memo key
  PolicyEnforcingReferenceReadRepository.java
                                       @Primary decorator of ReferenceReadRepository: drops references the
                                              subject may not read, through the `get` gate (AP-9)
  GovernedEntityTypes.java             literal set of every governed NGSI-LD type, so a module without a carrier
                                              still knows a type is governed and drops references to it
  GovernedEntityTypesGuard.java        fails the boot when a registered carrier names a type missing from
                                              GovernedEntityTypes.ALL and additional-governed-types
  GovernedExternalReferences.java      in enforce, has a governed-type reference under an external href
                                              validated as local (AP-9)
  AccessAuditPublisher.java            one record per decision, best-effort: bounded queue, one worker, never blocks
  AccessAuditRecord.java               sealed: Decision (one decision) | ListSummary (one list); no token, no claims
  AccessAuditReason.java               POLICY | PDP_UNAVAILABLE | POLICY_UNREADABLE | ENTITY_UNRENDERABLE |
                                              DEFAULT_DECISION, 1:1 from AccessDecision.Source
  AccessAuditSink.java                 SPI: write(record), called on the publisher's worker
  LoggingAccessAuditSink.java          default sink: INFO on org.fiware.tmforum.accesspolicy.audit, audit.* key-values
  ListAudit.java                       one list's summary counters and its list-detail records; DISABLED is a no-op
  AccessAuditRequestId.java            X-Request-ID, else traceparent trace id, else UUID; once per request
```

Adding a governed type takes three changes: in its shared-models module, the `PolicyCarrier` and a
`PolicyResourceView` next to it (`PolicyViewCoverageTest` fails the build otherwise); in `access-policy`,
an entry for its NGSI-LD type in `GovernedEntityTypes.ALL` (`GovernedEntityTypesGuard` fails the boot of
an enabled deployment otherwise, and `GovernedEntityTypesContextTest` in `all-in-one` fails the build).
A third-party carrier lists its types in `additional-governed-types` instead.

### `PolicyEnforcingEntityRepository`

```java
@Primary
@Singleton
@Requires(property = "access-policy.enabled", value = "true")
public class PolicyEnforcingEntityRepository implements EntityRepository {

    private final EntityRepository delegate;

    // the qualifier selects the adapter: never inject an unqualified EntityRepository here
    public PolicyEnforcingEntityRepository(@StorageAdapter EntityRepository delegate, …) { … }
}
```

The delegate is injected by the `@StorageAdapter` qualifier. Injecting the bare interface would
bind the decorator to itself, and — more subtly — the **composition walk must use the delegate
directly**: resolving the `ProductSpecification` behind an offering is an internal read, and routing
it through the decorator would make the filter censor its own inputs and hide an offering because
its specification is restricted from the caller.

The subject is read when `get` is called, on the request thread, through
`ServerRequestContext.currentRequest()` and `SubjectResolutionFilter.subjectOf(request)`. A request
without a subject attribute is evaluated as `Subject.ANONYMOUS` and goes to the PDP like any other.
With no current request at all (data-migrator, notification handling, the outbox) the read is the
server reading its own store, not a caller's access, and passes through unfiltered; it is the only
read that does ([Bypass](#bypass-no-caller-is-exempted-locally)). Every other governed `get` ends in
one `AccessDecision`. A denial is an empty `Mono`, so the controller answers the same `404` as for a
genuine miss; in `mode: observe` it is logged instead.

The decorator decides no write. API writes go through an `EntityEventPublisher` straight to the adapter
and never reach it; its `createDomainEntity`/`updateDomainEntity`/`deleteDomainEntity` serve direct port
writers only, delegate, and then evict the `CompositionCache`/`CursorMemo` entries the write invalidates.
`update` and `delete` are gated by the controller's `get` before the write
([AP-8](./DECISIONS.md#ap-8--a-write-is-gated-by-the-read-before-it)), and ordering is handled
separately ([Writes](#writes-ordering-and-quoting)).

### `SubjectResolutionFilter`

Modelled on [`ForwardedForFilter`](../../common/src/main/java/org/fiware/tmforum/common/filter/ForwardedForFilter.java):
an `HttpServerFilter` that computes per-request information and publishes it as a request attribute
for later stages. It must run before anything that reads the subject, and
`ServerRequestContext.currentRequest()` is how the decorator reaches it — the same mechanism
`AbstractApiController` and `FieldCleaningSerializer` already rely on, so no new propagation
machinery is introduced.

## Identity: who is calling

This project validates no tokens today. The filter has to bring that capability with it, and it
cannot be delegated to the gateway, because the callers that most need enforcing never pass through
one ([C3](./ANALYSIS.md#constraints-that-shape-any-solution)).

**Validation.** Signature, issuer, audience and expiry against a configured JWKS endpoint, with the
key set cached and refreshed, with a direct `nimbus-jose-jwt` dependency and a hand-written validator
([AP-7](./DECISIONS.md#ap-7--validate-tokens-with-nimbus-jose-jwt-not-micronaut-security)). Only
asymmetric signatures (RSA and EC families) are accepted. While enabled, `jwt.jwks-uri` and
`jwt.issuer` are mandatory.

**Claims.** The subject's identity is a configured claim (default: the credential issuer). Where the
deployment's verifier embeds the whole verified credential in the token — which the DSC reference
deployment does — every claim a policy might constrain on is present with no further lookup.

**Callers must forward the user's token.** A caller acting on a user's behalf that sends none is
anonymous to this filter. That is a real prerequisite on the ecosystem, not a detail:

| Caller | Today | Needed |
|---|---|---|
| API consumer through a gateway | forwards its own token | nothing |
| **Marketplace UI backend** | holds the user's session, sends no token onward | **must forward the user's access token** — an upstream change in that component |
| contract-management, EDC connector, consent-facade | no token | **a token the PAP permits**, or policies permitting anonymous reads of what they need; see [Bypass](#bypass-no-caller-is-exempted-locally) |

Until a UI backend forwards the token, its calls are anonymous and `observe` mode plus the audit log
is the honest answer — the gap is measured rather than pretended away.

## The PDP contract

A single reactive call, modelled on the request the Dataspace Protocol side already sends so that
one policy means one thing:

```
POST {access-policy.pdp.url}/validate
{
  "policy":    { "…the policy the entity carries, expanded JSON-LD…" },
  "jsonInput": {
    "payload": { "scope": "catalog", "protocol": "tmf", "action": "read",
                 "resource": { "type": "product-offering", "id": "urn:ngsi-ld:product-offering:42",
                               "entity": { "…the TMF resource, exactly as GET returns it…" } } },
    "subject": { "identity": "did:web:consumer.example",
                 "token": "eyJ…the validated bearer token, as presented…",
                 "claims": { "vc": [ { "…" } ] } }
  }
}
→ 200 { "permitted": true | false, "reason": "…" }
```

The project depends on this shape, not on the implementation behind it. The reference PDP is the
[ODRL-PAP](https://github.com/SEAMWARE/odrl-pap); any service answering the same contract works.
[POLICY_EXAMPLES.md § What the PDP receives](./POLICY_EXAMPLES.md#what-the-pdp-receives) shows a
full request copied from the test fixtures.

**The API forwards, the PAP decides.** While access policies are enabled, every access decision is
the PAP's (wistefan on PR #20, quoted in
[AP-6](./DECISIONS.md#ap-6--optional-default-allow-and-every-decision-the-paps)). The API validates
the token and forwards two things, extracting nothing from either:

* **`resource.entity`** is the governed entity whole, in its TMF representation: field for field the
  body `GET /<resource>/{id}` returns without `fields` (TMF names such as `@referredType` and
  `@schemaLocation`, extension fields as top-level keys). The shared-models module holding the type's
  carrier renders it through a `PolicyResourceView`, so every module that carries the type can decide it.
  The view returns the VO the serving controller's `retrieve` returns (an equivalence test in the serving
  module keeps the two equal), and the
  HTTP codec's `JsonMapper` turns that into the map. The render runs outside the request context, so
  the caller's `?fields=` never cuts what the policy sees (the response itself is still cut). The API
  picks, drops and resolves no field: `relatedParty`, the catalog and the categories are read by the
  PAP from this entity. A governed type with no view, or a view or mapper that throws, is a code
  defect: the read is denied with `Source.ENTITY_UNRENDERABLE` and no PDP call
  ([Defaults and failure modes](#defaults-and-failure-modes)). The entity is rendered once per `get`,
  and only when it carries a policy.
  `resource.type` is the NGSI-LD type segment of the id (`product-offering`, `catalog`, …).
  At `contract.negotiation` the resource is not the offering but the order or quote being written
  ([Writes: ordering and quoting](#writes-ordering-and-quoting)).
* **`subject.token`** is the bearer token as presented, and only once it passed validation
  (signature, issuer, audience, expiry against the JWKS). A request without a token, or with a
  rejected one, carries no token and no identity and goes to the PDP as anonymous; a rejected token is
  never forwarded. The token never enters a log line, `Subject.toString()` or the cache key.
  `subject.identity` and `claims.vc` come from the same validated token and stay on the wire, since
  the reference PDP reads them.

**External requirement.** A party reference in the entity is an id, e.g.
`urn:ngsi-ld:organization:<uuid>`, not a DID. `tmf:relatedParty` holds only when a matching entry's
id resolves to the subject's identity ([POLICY_EXAMPLES.md § Vocabulary](./POLICY_EXAMPLES.md#vocabulary)),
so the PAP resolves that id to the party's DID. This project does not, and must not: resolving it here
would be the API deciding which party an entity belongs to.

**Composed policies are forwarded the same way.** A policy inherited through the composition walk
goes to the PDP with the entity being read (the offering, or the category when a category is read),
not the specification, category or catalog that carries it. The API finds the categories and
catalogs and sends their policies; the request carries no `resource.catalog`.
If it needs a party of the composed entity, such as admitting a specification's owner to its
offerings, the PAP resolves it.

**Deduplication is what makes this affordable.** A catalog of N offerings typically carries K
distinct policy uids with K far below N — a provider writes a handful of policies and reuses them.
For a policy constraining only on the subject, the answer depends on `(policy uid, subject)` alone,
so the decorator issues at most one `/validate` per distinct uid per subject, cached across
requests. A policy that *does* constrain on resource facts opts out of the sharing: when the
decorator cannot prove a policy subject-only (it is fail-safe, whatever it cannot prove counts), the
key also covers `type`, `id` and a digest of the canonical entity.

## Pagination

The hard part, and the reason for the storage-port seam.

`findEntities(offset, limit, …)` returns a materialised `PagedResult`, not a cursor, and
`PagedResult.totalCount` is the broker's count of the **unfiltered** match set — only populated when
`general.countHeader` is configured for the active broker profile and the broker sent it.

**Page filling.** The client's `offset` and `limit` index the *permitted* subsequence. The decorator
fetches a window from the delegate, decides each entity, and repeats with an advancing storage
offset until it has skipped `offset` permitted entities and collected `limit` of them, or the
delegate returns a short page (the match set is exhausted). It then returns
`new PagedResult<>(items, offset, limit, total)` with the client's own offset and limit — so
`AbstractApiController#list` sets the request attributes, and `PaginationFilter` builds `Link` and
`X-Result-Count`, exactly as today.

Cost control, in the order it should be built:

1. **Window size.** Fetch `limit × overfetch-factor` per delegate call rather than `limit`, so a
   sparsely-permitted collection costs round trips proportional to the hidden fraction, not to the
   number of items. Each window is sized from the work still remaining (offset still to skip plus items
   still to collect) × `overfetch-factor`, capped by `max-window` (the backend's page cap) but never below
   the client's `limit`, unless the scan budget left is smaller.
2. **Cursor memo** ([AP-19](./TICKETS.md#ap-19--the-cursor-memo), `CursorMemo`, cache `cursor-memo`).
   After an enforced refill serves a full page, it records where the next filtered offset begins in
   storage, so the next sequential page (offset O → O + limit, what every UI does) resumes there for
   about one window instead of rescanning from 0. A deep random `offset` without an entry takes the
   rescan from 0 and stays bounded by `max-scan`. Details below.
3. **Predicate push-down.** When every governing policy for a type reduces to an attribute predicate
   (`relatedParty`, `category`, `lifecycleStatus`), translate it into the NGSI-LD query instead of
   deciding per entity, and let the broker do offset, limit and count. `QueryParser` / `QueryParams`
   already build that syntax. This is exact and O(1) and is the proper endgame for large catalogs;
   it is a later phase because it only covers policies of a particular shape.

### Cursor memo

Only enforced lists with a `limit` use it, and only while `cursor-memo.enabled` is `true` (read per
call). `observe` mode and unpaged lists never do.

**Entry.** `CursorMemo.Entry(storageOffset, boundaryId, instance, generation, stamp, prefixSince, validUntil)`
is stored under `(memo key, filtered offset F)`:

* `storageOffset` S is the storage index right after the F-th admitted entity, the last item of the page
  just served, so filtered offset F begins at S. `boundaryId` is that entity's id, at storage index S-1.
* `instance` is the recording `CursorMemo`'s id, a UUID drawn once per process. `generation` is that
  instance's local write counter and `stamp` the shared write stamp, both read when the producing scan
  **starts**, so a write during the scan makes the entry stale at once.
* `prefixSince` is the start of the **walk origin**, the scan from storage offset 0 that first decided
  the prefix [0, S). A scan from 0 records its own start; a resumed scan carries over the `prefixSince`
  of the entry it resumed from. `validUntil` is `min(prefixSince + cursor-memo.ttl, prefixSince +
  decision-ttl, token exp)`.

No entry is ever stored for F = 0, since offset 0 always scans from 0.

**Key.** A hex SHA-256 (`CanonicalJson.digest`) over the subject's identity and credential fingerprint
(as in the decision key, so anonymous callers share one key), the list kind (`findEntities` or
`findEntitiesPolymorphic`), the resource types, `ids`, `types`, the `EntityQuery` (filter **and** sort,
encoded injectively by `QueryKeyEncoding`), the `catalog` scope and the `read` action; the cache key is
the digest of that and F. No identity or filter reaches the cache's key space. `STAMP_KEY` holds the
shared stamp.

**Resume and verification.** Only exact hits are used: offset O is looked up as `(memo key, O)`. On a
hit the refill fetches its first window from S-1, so the boundary is one read of the window and of the
budget, and before anything else is decided it checks that the first item still has `boundaryId` and
is still admitted (normally a decision-cache hit). If either check fails, the entry is removed and the
list rescans from storage offset 0 with the normal budget, logging one `DEBUG` line; nothing of the
discarded window was decided or audited. Otherwise the boundary is neither counted nor served, and the
scan collects `limit` entities from S with `max-scan` reads left past the boundary. A served full page
records an entry for `O + limit`; a short page (end of the collection), a boundary without a usable
governed id, or a scan that saw a `PDP_FAILURE` decision records nothing.

**Correctness model.** A memoised page must equal the page a rescan from storage offset 0 would return
on the current storage contents, using the decisions the decision cache would serve. The memo does not
observe the prefix [0, S); instead every change that can move the prefix's admitted count is detected:

| Change upstream of the boundary | Detected by |
|---|---|
| insert or delete that shifts storage positions | the entity at S-1 no longer has `boundaryId` |
| the boundary entity itself became denied | the boundary is re-decided on resume |
| a create, update or delete of a governed entity through this process (its own policy, or a catalog, category or specification policy it inherits; `additional-governed-types` count as governed) | for an entry this instance recorded, `generation` differs from the local counter; for any entry, `stamp` differs once the stamp `put` lands |
| the same write through another process sharing the Redis cache | `stamp` differs |
| decision changes the decorator cannot see (PDP-side logic, time-dependent ODRL constraints, a write in a process with its own in-memory cache) | bounded by `validUntil`, at most `min(ttl, decision-ttl)` after the walk origin `prefixSince`; residual, see below |
| writes that bypass the API (another NGSI-LD client writing to the broker, a manual SQL change) | a positional shift by the boundary check; a policy change in the prefix without a net shift only by `validUntil`; residual |
| a transient decision in the producing scan (a `PDP_FAILURE` admitted under `fail-open`) | not possible: such a scan records nothing, for the reason `DecisionCache` does not cache it |

A failing cache read or write counts as a miss and never fails the list. Offset pagination is not
snapshot-stable, with or without the memo: a client paging during writes can see duplicates or skips
either way.

**Stamp rule.** A governed write (`entityChanged`, reached from both write paths like `CompositionCache`)
increments the local generation and then puts a fresh UUID under `STAMP_KEY`. An entry is usable when
`now < validUntil`, when its `generation` equals the local counter **if** its `instance` is this one, and
when the current stamp is absent or equal to its `stamp`. An entry of another instance (a replica on the
same Redis) is never compared by generation, as the counters are unrelated: replicas use each other's
entries on the stamp alone, and a replica never evicts an entry another one still serves. The local
generation covers the window between a write and its stamp `put`, and a `put` that fails. "Absent" is
safe because the stamp is written with the cache's `expire-after-write` (`cursor-memo.ttl`), so it
outlives every entry recorded before the write.

Generation and stamp are global, not per entry: **any governed write anywhere in the cluster makes every
entry of every subject stale.** Per-type or per-entry write evidence would need the inheritance graph of
the policy carriers and is not built.

**Chaining and lifetime.** A deep sequential walk is a chain of entries, each recorded by a scan that
resumed from the previous one. Stamp and generation chain by themselves (a hit requires them unchanged,
and the resumed scan records the values it started with). Time chains through `prefixSince`, so every
entry of a chain expires `min(ttl, decision-ttl)` after the walk origin, however many pages were chained
since. Memoised pages past the `max-scan` reach must therefore all be served within `min(ttl,
decision-ttl)` (default 60 s) of the last scan from offset 0. A scripted walk finishes well within that;
a human clicking through more than `max-scan` entities may not. Raising the lifetime means raising
`decision-ttl` too, which accepts staler decisions everywhere; a `cursor-memo.ttl` above `decision-ttl`
has no effect.

**Residuals.**

* The admit path sees only the `AccessDecision`, not when a cached decision was made, so the origin scan
  may use a decision cached almost `decision-ttl` before it started. A memoised prefix can therefore rest
  on a verdict up to about **2 × `decision-ttl`** old, against `decision-ttl` for a rescan.
* Redis evicting the stamp under `maxmemory`, or the stamp `put` of a write failing (swallowed like any
  cache error), leaves other instances' entries undetected until their `validUntil`; the writing instance
  is still covered by its generation.
* A separate process with its own in-memory cache, and writes that bypass the API, are seen only through
  a positional shift at the boundary, and are otherwise bounded by `min(ttl, decision-ttl)` from the walk
  origin.

### Scan budget and load bound (enforce mode)

One list request reads at most `max-scan` entities from storage past its start (past the memoised
boundary on a resumed page; a stale resume adds one window, see below), whatever the client's `limit`. If
that budget runs out before the page is full and the match set continues, the
request answers `400` with an `ErrorDetails` body asking the caller to narrow the filter or use a
smaller offset, and a `WARN` log names the path, offset, limit and budget. A short page is never
returned, because with no total a client would read it as the last page. If the match set ends
exactly at the budget, a one-entity probe detects this and the page is served with `200`.

A `limit` above `max-scan` on a longer match set is unreachable, even when every entity is permitted. A
page that starts past about `max-scan` storage entities is reachable only through the cursor memo: by
sequential paging from offset 0 while no governed entity is written, with every memoised page served
within `min(ttl, decision-ttl)` of the last scan from offset 0. A random deep `offset` without an entry
still answers `400`. **Any governed write anywhere in the cluster** makes every entry stale, so the next
deep sequential page falls back to the `max-scan` bound and answers `400` until the client restarts from
offset 0, which rebuilds the entries; on an active catalog that is the common case. Running out of the
entry lifetime has the same effect: a scripted walk meets it, a slow human walk may not. A resumed scan
gets `max-scan` reads past the boundary; the boundary counts against the budget and is part of the first
window, which is capped at `max(max-window, limit)`. A stale resume costs that one window before the rescan
from 0, so one request reads at most `max(max-window, limit) + max-scan` entities plus the probe (with
`limit <= max-window`, the normal case, `max-window + max-scan`). The `WARN` log of a `400`
always names `max-scan` as the budget, never the absolute storage index a resumed scan stops at.

Whether a request fails tells whether its match set, hidden entities included, exceeds `max-scan`: the
whole match set on a scan from 0, the matches after the last memoised boundary on a resumed one. On a collection larger than `max-scan` this count oracle needs no write access:
a read-only caller can sweep a range filter (`.gt`/`.lt`) until the answer flips and so learn how many
hidden entities match, and whether one with a given attribute exists. A lower `max-scan` makes it
cheaper to probe. The `400` body does not name the budget; only the `WARN` log does. Under
`total-count: exact` a second channel tells the same thing more cheaply: whether `X-Total-Count` is present
depends only on whether the storage's unfiltered count for the caller's filter exceeds `max-scan`, which is
known before anything is decided. A probe needs no PDP call and never answers `400`. Because the caller
chooses the filter, and filters can be OR-combined (`,` on values, `;` on keys), use regular expressions and
ranges, this is an existence and attribute oracle, not only a count: a caller bisects a range filter until it
matches exactly `max-scan` entities, then adds `OR <predicate>`, and the header disappears exactly when a
hidden entity matching the predicate exists. Regex prefixes recover a hidden value one character at a time.
`total-count: omit` closes this channel. A degraded list logs one `DEBUG` line with path, offset, limit and
budget, and one `INFO` line in the rarer case where the collection grew past the budget while it was counted.
The line names the remedy (raise `max-scan`, or switch to `omit`) but not the filter, so it cannot tell a probe
from ordinary paging through a collection larger than `max-scan`, where every page degrades. It is not a
detection mechanism. Both channels are an accepted risk until
[AP-20](./TICKETS.md#ap-20--predicate-push-down). The cursor memo ([AP-19](./TICKETS.md#ap-19--the-cursor-memo))
closes neither: the `400` channel moves from "the whole match set exceeds `max-scan`" to "the matches after
the last memoised boundary exceed `max-scan`", and the `exact` header rule (storage total above `max-scan`)
is unchanged, on a resumed page too. The memo's storage offsets are never exposed to the client. In `observe` mode lists are not refilled: one
storage call, as with the feature off.

A PDP call that returns no verdict (timeout, error, unparsable answer) ends an enforced list at once
with `503` and `Retry-After`, unless `fail-open` is set. Such failures are never cached, so scanning on
would cost one failing PDP call per entity and end in a misleading `400`.

`max-scan` also bounds the renders and PDP calls of one request, and, on an NGSI-LD broker, the stored-node
reads of `resolveListed` (one broker `get` per listed governed entity not yet in `policy-compositions`, so
up to `max-scan` per list after every cache expiry). Any caller,
anonymous included, can make a list spend it before the `400`. At most `max-concurrent-lists` decided
lists run at once across all requests, and at most `max-concurrent-lists-per-subject` per identity
(anonymous callers per client address), so one caller cannot take every slot. One more answers `503` with
`Retry-After` at once instead of queueing on the workers that `get` decisions share. That caps the work
per identity but not the number of identities, so a rate limit in front of the list endpoints is
**required**, not optional, when access-policy is enabled. Micronaut's `HttpClientAddressResolver`
gives the client address: the header named by `micronaut.server.client-address-header`, else
`Forwarded`/`X-Forwarded-For`, else the socket. That address is only as trustworthy as the proxy in front:
it must overwrite those headers, or one anonymous caller can spread its lists over invented addresses,
up to `max-concurrent-lists`. Behind a proxy that sets none of those headers, every anonymous caller
shares the proxy's address, back to one bucket. The client's `type` filter may only
narrow an endpoint's types (`400` otherwise), so a governed type cannot be listed, ungoverned,
through another endpoint. That check is in the controller and applies with the feature off too, but
`QueryParser` currently reads `type` as an extension-attribute filter, so it is never reached.

In `observe`, a list makes the single storage call it makes with the feature off and returns that page
unchanged, total included. It decides at most `max-scan` items of that page, and only if a slot under
`max-concurrent-lists` and `max-concurrent-lists-per-subject` is free. Otherwise it decides none or part of
the page and logs one `WARN` with the count left undecided. `observe` never answers `400` or `503`.

**`X-Total-Count`.** An exact total means deciding the whole match set, not one page.

| `access-policy.total-count` | Behaviour |
|---|---|
| `exact` (default) | scan and decide the match set, bounded by `max-scan`; `PagedResult.totalCount` becomes the permitted count, so `X-Total-Count`, `last` and the `206` status are all correct. When the storage reports a total above `max-scan`, or the collection outgrows the budget while it is counted, degrade to `omit`; whether the header is present therefore tells whether the caller's filter matches more than `max-scan` entities, hidden ones included, which works as an existence oracle (see *Scan budget* above). When the storage reports no total, the total stays `null` |
| `omit` | pass `null` as the total. `PaginationFilter` then omits `X-Total-Count` and `last`, keeps the status at `200`, and infers `next` from `returnedCount == limit` — which stays correct precisely because pages are refilled |
| `upstream` | pass the storage's unfiltered total through. **Leaks the size of the hidden set** and produces links into it; offered only for a client that cannot cope without a total |

`exact` is defensible because of deduplication: scanning the default `max-scan` of 2 000 offerings that
share six policies costs six PDP calls and 2 000 cached in-memory evaluations, not 2 000 round trips.
Raising `max-scan` raises that cost linearly. When an NGSI-LD broker
reports no total at all (`general.countHeader` unset), there is nothing to correct and the result stays `null`, with no extra scan.
The counting scan shares the page's `max-scan` budget and never answers `400`: that stays reserved for a
page that cannot be filled. Other errors are not swallowed: a PDP outage while counting fails the request with
`503` (unless `fail-open` is set), as it would while filling the page, even though the page was already full. A page at or past the permitted count answers `206` with `X-Total-Count` set to
the permitted count, as an ungoverned list past its end does, so the status does not reveal the filtering.
An unpaged list (no `limit`) has no client page: it reports the storage's total under `upstream`, and
`null` otherwise. `observe` returns the storage's page and total unchanged in every mode.

## Writes: ordering and quoting

The read path needs no controller change. The write path does, and that asymmetry is worth stating.

`POST` and `PATCH` of `/productOrder` and `/quote` reference an offering by id. The check belongs
where the reference is already resolved — the create and patch paths of `product-ordering-management`
and `quote`, which run referential integrity through `ReferenceValidationService`. The module loads
the referenced offering through the `catalog` gate, evaluates its contract policy at
`contract.negotiation`, and fails the write with `403` before anything is written. No order in an
intermediate state is left behind. Reference validation runs first and drops an offering the caller
may not read ([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)), so a
catalog-hidden offering answers `400` before the contract check, under any href, and catalog is
evaluated once per (policy, subject) on the way. The check skips an offering its gated read does not
return, like an unknown one, but a `catalog` decision that gets no verdict answers `503`: skipping it
would write the order unchecked while the PDP is down. More than `max-contract-offerings` distinct
offerings in the body answer `400` when the handler is entered, before any reference is read.

Only `product-ordering-management` and `quote` run the check; no other API module is involved. The
decision loop is `ContractPolicyCheck` in `access-policy`, which both controllers call after
`getCheckingMono` and outside its `onErrorMap`. `ContractPolicyDeniedExceptionHandler` in `common`
turns a denial into the `403`. The check reads the subject on the request thread; should it ever run
without a request, it decides as the anonymous subject, so a lost request context never permits more.

* **What the PDP receives.** The policy comes from the offering, the resource does not. At
  `contract.negotiation` with action `use`, `resource` is the order or quote being written:
  `type` `product-order` or `quote`, `id` the id the create assigned or the patched id, and `entity`
  that order or quote in its TMF format. On `POST` it is the order as `POST` answers it; on `PATCH`
  it is the patch body, not the merged result. At `catalog`, `resource` is the governed entity itself
  ([The PDP contract](#the-pdp-contract)). An order referencing several offerings sends each
  offering's policies with the same whole order, and nothing tells the policy which item it came
  from.
* **The resource is caller-supplied.** Every field of that `entity` comes from the request body:
  `relatedParty`, the items, the prices. Reference validation only checks that a referenced entity
  exists, not that the caller may name it. A `contract.negotiation` policy must therefore decide on
  the subject alone (`vc:*`, `dspace:membershipType`): a caller can name itself `provider` on its
  own order, so the owner exemption of `catalog` policies does not carry over. The check enforces
  this. A contract policy that is not provably subject-only (one with `odrl:target`, a `tmf:*` or
  other resource operand, an unknown operand or an untrusted remote context, the same test that
  decides whether a verdict is cached per subject) is denied without a PDP call, also under
  `fail-open: true`, as `UNREADABLE_POLICY`; a `WARN` names its uid and offering.
* **Both offering paths count.** An item references its offering either directly
  (`productOrderItem[].productOffering`, `quoteItem[].productOffering`) or inline on the product
  (`…[].product.productOffering`). Nested `productOrderItem`s and `quoteItem`s are walked. With the
  feature on, inline offerings are reference-validated like direct ones
  (`OfferingReferences.offeringsToValidate`), so an unknown offering on either path, or one the caller
  may not read, is the `400` of reference validation, answered before any contract-policy PDP call. A
  patch validates the inline offerings of the items it sends; one that repoints the order or quote
  without sending items validates every stored offering. An inline id that is not an absolute URI, or
  that names a stored entity of another type, is the same `400`. Only an id accepted as external
  (in `enforce` never a `product-offering` id) reaches the contract check without being stored, and
  an id there that is not a `product-offering` URN is skipped without a storage read. More than
  `max-contract-offerings` distinct offerings answer `400` before any contract-policy read. Reference
  validation runs first: fabricated ids cost its one bulk lookup, and each stored governed offering
  one gated read.
  An item that reaches an offering only through another reference (`itemPrice[].productOfferingPrice`,
  `quoteItem`, `productOfferingQualificationItem`, `product.productSpecification`, an existing
  `product.id`) and names no `productOffering` is not checked.
* **Status mapping.** A policy denial, a fail-closed unreadable policy, the default deny of an
  offering without contract policies (only under `default-decision: deny`) and an order or quote
  that cannot be rendered answer `403`. The message names the offering and tells the consumer what
  to do next:
  * a denying policy: `<offering> may not be contracted: contract policy <uid> denies it. Present a
    credential that this policy accepts, or ask the offering's provider which one it requires.`
  * a policy the server refuses to evaluate (not subject-only, or unreadable):
    `<offering> may not be contracted: its contract policy <uid> cannot be evaluated. Contact the
    offering's provider.` No credential satisfies it; only the provider can fix the policy. A policy
    without a readable uid: `<offering> may not be contracted: one of its policies cannot be
    evaluated. Contact the offering's provider.`
  * an order or quote that cannot be rendered, a code defect logged at WARN: `<offering> may not be
    contracted: the order or quote could not be checked against its contract policy. Contact the
    operator of this API.`
  * the default deny: `<offering> may not be contracted: no contract policy permits it. Contact the
    offering's provider.` No caller can contract it until its provider adds a contract policy.

  The message never carries claims, the token, the PDP reason or the rendered order. A PDP without
  verdict in `enforce`, unless `fail-open`, is `503`.
  `mode: observe` logs the would-be denial at INFO (`Observe mode admits a write enforce would
  refuse: …`) and permits.
* **PATCH decides the offerings it adds.** A TMF patch resends the whole item list, so the check
  compares it with the stored order or quote and decides only the offerings that are not on it yet,
  after reference validation and after the `404` of an unknown order or quote. An offering already
  on the order was decided when it was added; deciding it again for whoever patches would lock e.g.
  the provider out of answering a quote. A patch without new offerings asks the PDP nothing, unless
  it changes `relatedParty`: a patch whose `relatedParty` differs from the stored one (by party id
  and role) repoints the order or quote, so every offering it ends up with is decided for the patching
  subject. Other fields (`state`, `billingAccount`, …) are not contract-relevant; who may patch an
  order at all is write authorization, which this check does not provide. An offering added while
  the feature was off is not decided by a later patch, unless that patch changes `relatedParty`.
  The other way round, a provider's patch that changes `relatedParty` (for example adding itself as
  `seller`) or adds an item naming an offering is decided for the provider, and a provider its own
  contract policy does not permit gets `403`.
* **The decision is for the caller, not for the named customer.** The PDP decides for the bearer
  token's subject, as on the DSP path, where the consumer negotiates for itself. The `relatedParty`
  of the order or quote is caller-written and is not compared with the subject, so a permitted
  subject can place an order naming another party as customer. Binding the two (for example
  requiring the customer party to resolve to `subject.identity()`) needs a party-to-identity
  mapping this project does not have; until then, a provider whose fulfilment acts on the customer
  party must not treat that party as contract-checked.
* **No existence oracle.** The `403` names the offering and the uid of its contract policy, but it is
  only reachable for an offering the caller can see at `catalog`: reference validation and the check's
  own read both hide any other ([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)).
* **No bypass under an external href.** In `enforce`, a reference whose id names a governed type is
  validated as local under any href, a `references.external-hosts` one included, so an offering the
  caller cannot see at `catalog` answers the same `400` as an unknown id, and a visible one is
  contract-checked ([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)). The cost:
  another deployment's offering, named by its NGSI-LD id under that deployment's href, must exist
  locally and be readable.
* **No bypass during a PDP outage.** The check's own `catalog` decision does not hide an offering when
  it fails: the write answers `503` and nothing is written. Reference validation has usually answered
  `400` already; the `503` covers a decision that expires in between.

## Bypass: no caller is exempted locally

While access policies are enabled, every governed read made for an HTTP caller goes to the PDP. The
API validates the token and forwards entity and token ([The PDP contract](#the-pdp-contract)); it
exempts no caller by missing token, role, allowlist or ownership. That is wistefan's ruling on PR #20
([AP-6](./DECISIONS.md#ap-6--optional-default-allow-and-every-decision-the-paps)): "All access
decisions belong to the ODRL-PAP, as long as this feature is activated."

The local switches an earlier draft had — `owner-exempt`, `anonymous-decision`,
`bypass-unauthenticated`, `bypass-roles` and `bypass-subjects` — were removed by
[AP-09](./TICKETS.md#ap-09--bypass-owner-exemption-and-observe-mode). Setting any of them fails the
boot with a message saying the PDP now decides it.

**Tokens.** A request with no bearer token, or with one that fails validation, goes to the PDP as
anonymous: no identity, no claims, no token. A rejected token is never forwarded. Whether an anonymous
read of an entity is permitted is written in that entity's policy, like everything else.

**Infrastructure callers.** `contract-management`, the EDC connector and `consent-facade` call
without a token today ([C2](./ANALYSIS.md#constraints-that-shape-any-solution)). Once the feature is
enabled their reads of a governed entity go to the PDP as anonymous, and a restricted entity answers
them `404` — order activation and catalog building then fail. **Before enabling**, each of them must
present a token the PAP permits for the governed entities it reads, or the policies must permit
anonymous reads of them. This is a requirement on the deployment, not something this project can
switch off.

**Reads outside a request.** A `get` with no current HTTP request — the migrators, TMF event
notifications, the outbox — is the server reading its own store, not a caller's access. It passes
through unfiltered, as in [AP-08](./TICKETS.md#ap-08--the-decorator-get-only). It is the one
pass-through left. A request the `SubjectResolutionFilter` did not run for is a caller, and goes to the
PDP as anonymous.

**Owner exemption is written in the policy.** A provider who should keep seeing a restricted entity
is permitted by a rule over the forwarded entity's `relatedParty`, e.g. an `odrl:or` of the business
constraint and `tmf:relatedParty` `odrl:eq` `provider`
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#the-owner-keeps-reading-its-own-entity)). The owner's
read costs a PDP call like any other. A policy without such a rule locks the owner out, including out
of fixing it through the API.

**Migration.** Enable with `mode: observe`; the PDP is asked exactly as in `enforce` for reads by id; a
list logs only the drops on the page it returns, so a `WARN` about undecided items means its log is
incomplete. Nothing is
dropped, and every would-be drop is logged once at `INFO` (resource type and id, subject identity or
`anonymous`, decision source, policy uid, reason; never claims, token or entity body). Read the lines
for the infrastructure callers, give them tokens and write the policies that permit them, then switch
to `enforce`. Each step is independently verifiable.

## Caching

| Cache | Key | Invalidation |
|---|---|---|
| decision | policy uid + subject identity + credential fingerprint (+ `type`, `id` and an entity digest, only for resource-constrained policies) | `min(token exp, decision-ttl)` |
| composition walk | composed entity id (one node per entry), plus `CONTAINER_INDEX_KEY` and `CONTAINER_INDEX_STAMP_KEY` | TTL `decision-ttl`; a catalog or category write drops its own node, the container index and its stamp; any other governed write drops its own id only. Evicted at once after a create, update or delete commits, by the API write path (both `EntityEventPublisher`s notify every `EntityChangeListener`, and `CompositionCache` is one) and by a direct `EntityRepository` write through the decorator. That reaches only this process's cache, so it is immediate in `all-in-one` or with one Redis shared by the modules; in the split deployment a `ServiceSpecification` written through `service-catalog` stays stale in product-catalog for up to the TTL. A load overlapping a write this process commits is marked stale and not stored (see "Stale stores"); a load overlapping a write committed in another process (shared Redis, split deployment) can still store the old node after that process's eviction, and that node lives until the TTL |
| cursor memo (`cursor-memo`) | subject identity + credential fingerprint + query digest (list kind, types, `ids`, filter and sort) + filtered offset; one `STAMP_KEY` | `validUntil` = `min(cursor-memo.ttl, decision-ttl)` after the walk origin `prefixSince`, capped at token `exp`; the recording instance's local generation for its own entries; the shared stamp, renewed by any governed write; the boundary check on resume. In-memory `maximumSize: 10000`; `expire-after-write: cursor-memo.ttl` in both profiles. See *Cursor memo* under [Pagination](#pagination) |
| JWKS | issuer | standard refresh |

Micronaut `@Cacheable` over the already-wired in-memory or Redis backend. The credential fingerprint
in the decision key matters: a subject presenting a different credential set is a different subject
for policy purposes, and keying on identity alone would let a weak presentation inherit a strong
one's decision.

**`CompositionCache`** keeps the nodes and the index in `policy-compositions`:

* The index sits under one key, `CONTAINER_INDEX_KEY`, next to a tiny `CONTAINER_INDEX_STAMP_KEY`
  holding its `stamp` (a UUID drawn per load). A process keeps a local copy of the index and reads
  only the stamp per decision; a matching stamp serves the local copy, anything else (no copy, other
  stamp, no stamp after another process's container write) reads or loads the index entry. A store
  writes the index, then the stamp. Concurrent rebuilds can interleave the two `put`s, so a reader
  that finds an index whose `stamp` differs from the stamp entry (or no stamp) rewrites the stamp.
* **Single-flight.** One in-flight read per key (the index key or a node id). The in-flight map is
  consulted before the cache, and an entry is removed only after its store has finished or been
  skipped, so no interleaving starts a second load while the first result is on its way into the
  cache. A failure or empty result reaches the callers already waiting and is not stored; a caller
  that cancels does not cancel the load for the others.
* **Eviction.** `evict(id)` is reached from both write paths: `entityChanged` (the API writes; both
  `EntityEventPublisher`s notify every `EntityChangeListener` after a create, update or delete) and
  the decorator's `create`/`update`/`deleteDomainEntity` (direct writers). A catalog or category id
  drops `<id>`, the index, its stamp and the local copy: such a write changes the containers of
  entities it does not name, but only the index holds containment, since a node holds its own
  entity's policies and forward links only. Any other governed id evicts `<id>` only; an id of an
  ungoverned type nothing, since no node of it is cached.
* **Stale stores.** A catalog or category evict bumps a global generation and marks every in-flight
  load stale; any other governed evict marks only that id's in-flight load. A load stores only if
  it is not stale and the generation is unchanged, and checks again after the `put` (invalidating
  the key if either moved). Its result still reaches the callers waiting on it. An offering or order
  write therefore never discards an index scan. The guard covers this process's writes; a write in
  another process can still be overtaken by an in-flight store here until the TTL.

**Cost.** A cold index costs `max(1, ceil(catalogs / max-window)) + max(1, ceil(categories / max-window))`
`findEntities` calls per process and TTL, whatever the page size, the decision concurrency (concurrent
misses share one load) or the write traffic on other types. A rebuild also reads every container
once by id (`catalogs + categories` `get`s, at most `max-container-scan`,
`PolicyResolver.CONTAINER_READ_CONCURRENCY` in flight) and writes as many node entries; the walk then
reads no container itself. Seeding puts every container's node into the cache, so its `maximumSize`
(10000 in the in-memory profiles, twice the default `max-container-scan`) should stay well above the
container count. At the default limit of 5000 and 16 `get`s in flight, a rebuild is about 313 rounds,
which fits the default `index-load-timeout` (60 s) while a `get` takes under about 190 ms; raise the
timeout with the limit or on a slower broker. A list decision on an NGSI-LD broker also
reads its root's stored node, one `get` per listed governed entity not yet cached (a catalog or
category root waits for the index instead, which seeded its node), and counts that node's policies as
the root's own. Only Orion-LD needs that read (`MULTI_ELEMENT_LIST_DROPPED_FROM_QUERY`), but Scorpio
pays it too: one NGSI-LD adapter serves both brokers and cannot tell which one answers, and guessing
wrong would fail open. PostgreSQL skips it, because its adapter lists complete entities
(`EntityReadRepository.listsCompleteEntities()`). With `total-count: exact` a cold list can read up to
`max-scan` such nodes. A catalog or category write
keeps them, since it drops only the index and the written container's node. Counted in
`ContainerQueryCountTest` for a page of 100 offerings in 3 categories of 1 catalog, with the storage
answering asynchronously: cold, 2 index `findEntities`, 4 container `get`s and 100 root `get`s on top
of the page itself, and one read of `CONTAINER_INDEX_KEY`; warm, 0 storage calls, one stamp read per
decision and no index read; after a category update through the decorator, 2 + 4 once, and no root
`get`.
While the index cannot load, a process makes at most one attempt per retry interval (5 s, doubling
with each further failure up to 60 s).
A deployment with many containers and frequent container writes can lower `max-container-scan` to
stop constant rebuilds: past the limit every contained offering and category is denied, also under
`fail-open: true` (see [Defaults and failure modes](#defaults-and-failure-modes)).
## Defaults and failure modes

| Setting | Default | Why |
|---|---|---|
| `enabled` | `false` | the feature is opt-in and its beans do not exist when off |
| `default-decision` | `allow` | an entity no policy governs behaves as it does today; a deployment with no policies makes zero PDP calls |
| `fail-open` | `false` | an unreachable PDP or an unreadable policy denies. An enforced list ends at the first PDP call that gets no verdict and answers `503` with `Retry-After`. A `POST` or `PATCH` of `/productOrder` or `/quote` whose contract check gets no verdict answers `503` the same way, and writes nothing. An entity with an unreadable policy is left out of its page, never served unfiltered, and the list answers `400` once it has read `max-scan` entities without filling the page. With `true`, a PDP call without a verdict and an unreadable policy permit, on reads, lists and order or quote writes alike, with two exceptions. The unreadables a catalog or category write can cause still deny (see the failure-mode table). A contract policy that is not subject-only always refuses the order or quote ([Writes: ordering and quoting](#writes-ordering-and-quoting)) |
| `max-scan` | `2000` | bounds the storage entities one list request reads, and so its renders and PDP calls, including the count `total-count: exact` computes on every page, and on an NGSI-LD broker the uncached stored-node reads (one `get` each) of a list. A page that cannot be filled within it answers `400` instead of a short page. Sequential paging resumes through the cursor memo with a fresh `max-scan` past its boundary, but a random deep `offset`, the first deep page after any governed write in the cluster, and a deep page after the entry lifetime are bounded by it, so raise it if clients page deep into large governed collections |
| `max-concurrent-lists` | `32` | bounds the decided lists in flight across all requests, so list work is at most about this × `max-scan`. One more answers `503` instead of queueing in `enforce`; `observe` returns its page undecided |
| `max-concurrent-lists-per-subject` | `4` | bounds the decided lists in flight per identity, anonymous callers per client address, so one caller cannot take every slot of `max-concurrent-lists` |
| `overfetch-factor` | `4` | each storage window is the remaining work × this, so a collection where most entities are hidden needs fewer round trips; higher values read more entities per request (still bounded by `max-scan`) |
| `max-window` | `1000` | the largest page one storage call asks for. Orion-LD and Scorpio reject a `limit` above 1000, so keep it at or below that on a broker; PostgreSQL has no cap and can take more. Never applied below the client's `limit` |
| `mode` | `enforce` | `observe` asks the PDP as `enforce` does for reads by id and for the contract check of an order or quote. For a list it asks only over the one page it returns (see [Scan budget and load bound](#scan-budget-and-load-bound-enforce-mode)). It logs each would-be drop or refused write at `INFO`, and filters and refuses nothing. Use it to measure a policy's impact before it bites |
| `max-container-scan` | `5000` | the most catalogs and categories the container index may scan. More fail the index load, and every offering and category in a container is then denied (`404`), also under `fail-open: true`; the `ERROR` log names this property. Lower it where many containers meet frequent container writes. Raising it? Raise `micronaut.caches.policy-compositions.maximumSize` (in-memory profiles) above the number of catalogs plus categories, with room for the other governed entities, and `index-load-timeout` with it |
| `max-references` | `1000` | the most ids the reference lookups of one request may name, summed over its reference lists (distinct within each); each governed one costs a storage read and possibly a PDP call. The lookup that passes it answers `400` before it reads, in `observe` too, so the answer depends on the request alone. Lookups outside a request are not limited. Must be positive |
| `additional-governed-types` | empty | NGSI-LD types a third-party `PolicyCarrier` governs besides `GovernedEntityTypes.ALL`. Every module of the deployment must list them, so a module without that carrier still drops references to them, and in `enforce` such a reference is validated as local under any href. An enabled deployment whose carriers govern a type in neither list fails the boot |
| `max-contract-offerings` | `100` | the most distinct product offerings one `POST` or `PATCH` of `/productOrder` or `/quote` may reference; each costs a storage read and possibly a PDP call. More answer `400` before anything is read, in `observe` too. Must be positive |
| `index-load-timeout` | `60s` | how long one container index load may take, its scan and one `get` per container included. A slower load fails like a failed scan, so every offering and category in a container is denied (also under `fail-open: true`) until a load succeeds; the `ERROR` log names this property. The default fits 5000 containers at about 190 ms per `get` (`CONTAINER_READ_CONCURRENCY`, 16, in flight); raise it with `max-container-scan` or on a slow broker. Must be positive |
| `total-count` | `exact` | What an enforced list of a governed type reports as its total. `exact`: the permitted count, so `X-Total-Count`, `last` and `206` are correct. To get it, **every page reads and decides the whole match set, up to `max-scan` entities**, so list latency grows with the collection, not with `limit`, and a PDP outage while counting fails the request with `503` (unless `fail-open` is set) even when the page was already full. It reports no total, as `omit` does, when the storage reports none, reports more than `max-scan`, or the collection grows past `max-scan` while it is counted. `omit`: no `X-Total-Count`, no `last`, always `200`, and each page reads only what it needs. Choose it when list latency matters more than a total. `upstream`: the storage's unfiltered total, which leaks the size of the hidden set, so an enabled deployment logs a `WARN` at startup. A page at or past the total answers `206` under `exact` and `upstream`, and `200` under `omit`. See *`X-Total-Count`* above. |
| `cursor-memo.enabled` | `true` | an enforced, paged list records where the next filtered page begins in storage and resumes there on the next sequential page (see *Cursor memo* under [Pagination](#pagination)). Read per call. `false` rescans every page from storage offset 0, bounded by `max-scan` |
| `cursor-memo.ttl` | `60s` | the longest age of a memoised prefix, measured from the walk origin `prefixSince` (the last scan from offset 0 the entry rests on), **not** the gap between two pages; capped at `decision-ttl`, so a larger value has no effect. Also the `expire-after-write` of the `cursor-memo` cache, so the shared stamp outlives every entry. Must be positive |

With `enabled: true` on an NGSI-LD broker, `general.countHeader` must be set, and the broker must
send that header: the container index checks every scan against the reported `totalCount`, and
without it the index never loads, so every offering and category in a container would answer `404`
(also under `fail-open: true`).
`AccessPolicyCountHeaderGuard` (in `common`) fails the startup when the property is unset or blank.
A broker that ignores the header is caught at read time by the index's null-count check. The
PostgreSQL adapter always reports a total and needs nothing.

A denied read answers **`404`**, never `403`: the existence of a restricted entity is itself
information ([C7](./ANALYSIS.md#constraints-that-shape-any-solution)). A denied **order** or
**quote** answers `403` and names the offering and, when one denied, the contract policy uid, so the
caller can tell which credential it lacks. Reference validation hides an offering the caller cannot
see, so the `403` is only answered for a visible one and confirms nothing a `GET` would not
([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)).

A fail-closed denial must be distinguishable in the audit record from a policy denial. An operator
hunting for the policy that hid an entity, when the real cause was an unreachable PDP, is a bad
afternoon.

Failure modes that are not settings:

| Case | Decision | Source |
|---|---|---|
| the PDP is unreachable, times out or answers garbage | deny, or permit with `fail-open: true`; an enforced list, or an order or quote write, ends at the first such deny with `503` and `Retry-After`, the `WARN` log names the policy and the failure; reference validation reads such a deny as a missing reference (`400`), never `503`, which would tell an existing governed id from an unknown one. With `fail-open: false` every write referencing a governed entity therefore fails while the PDP is down. In the contract check a failing `catalog` decision answers `503` like a failing contract decision, so an offering is never written unchecked ([Writes: ordering and quoting](#writes-ordering-and-quoting)) | `PDP_FAILURE` |
| a carried policy cannot be read | deny, or permit with `fail-open: true` | `UNREADABLE_POLICY` |
| a `contract.negotiation` policy that is not provably subject-only (it reads `odrl:target`, a `tmf:*` operand, an item field, an unknown operand, or names an untrusted remote context), checked on an order or quote write | **deny**, whatever `fail-open` is; the PDP is not called; a `WARN` names the policy uid and the offering | `UNREADABLE_POLICY` |
| a governed entity cannot be rendered for the PDP (no `PolicyResourceView` for its type, or the view or mapper throws) | **deny**, whatever `fail-open` is; the PDP is not called | `ENTITY_UNRENDERABLE` |
| a reference names a governed type whose carrier is not on this module's classpath | the reference is dropped in `enforce`, even when the caller may read the entity, and validation answers `400` as for an unknown id; `observe` admits it and logs it at `INFO`. No module is affected today: every module whose refs may name a governed type depends on that type's shared-models module (document-management, service-catalog, service-inventory and service-order-management on `product-shared-models`, for `entitySpecRelationship`). The branch is a safety net for a type added without that dependency | `ENTITY_UNRENDERABLE` |
| a list page cannot be filled within `max-scan` storage entities (read past the memoised boundary on a resumed page) and the match set continues | `400`, `ErrorDetails` asks the caller to narrow the filter or use a smaller offset or limit and does not name the budget; `WARN` log names path, offset, limit, budget | — |
| more than `max-concurrent-lists`, or `max-concurrent-lists-per-subject` for one identity (or one anonymous client address), decided lists in flight | `503` with `Retry-After`; `WARN` log names the cap to raise | — |
| the catalog/category container index cannot be loaded: more than `max-container-scan` catalogs and categories, a scan whose pages disagree with the broker's total count (also caused by a catalog or category created or deleted during the scan), or a storage error | every offering and category that a catalog or category could list is **denied**, whatever `fail-open` is; catalogs themselves are unaffected. The `ERROR` log starts with *The container index cannot be loaded*, names the cause and what to change. A load running longer than `index-load-timeout` fails too, with an `ERROR` of the same start that names that property. The load is retried after 5 s, doubling with each further failure up to 60 s, or at once after a catalog or category write | `UNREADABLE_POLICY` |
| an offering or category sits more than `MAX_COMPOSITION_DEPTH` (8) hops below a catalog along its shortest path: an offering may sit at most 7 category levels below its catalog (8 links, counting the one to the catalog) | the levels past the limit add an unreadable policy, so the entity is **denied**, whatever `fail-open` is | `UNREADABLE_POLICY` |
| different policies share an `odrl:uid`, and at least one of them is inherited | the entity is **denied**, whatever `fail-open` is. A collision among the entity's own policies is denied, or permitted with `fail-open: true` | `UNREADABLE_POLICY` |

An unrenderable entity is a code defect, and the container-derived unreadables above are open to
anyone who can write a catalog or category, not an operator's policy, so `fail-open` does not apply to
them. An unrenderable entity's own source keeps the audit from reporting a broken policy when the policy is fine.

Composed reads: a composed entity the delegate reports **missing** carries no restriction and adds
nothing (one `WARN` naming the referring id and the reference). One it **cannot read** (a delegate
error) becomes an `UnreadablePolicy` and fails closed through `fail-open`. Failing closed on a miss
would lock everyone, the owner included, out of every specification and offering built on a deleted
`ServiceSpecification`, with no policy anywhere in the chain. Since writes are gated by the same
read, nobody could repair the dangling reference through the API either.

There is no `owner-exempt`, `anonymous-decision`, `bypass-unauthenticated`, `bypass-roles` or
`bypass-subjects` any more (removed by AP-09, see [Bypass](#bypass-no-caller-is-exempted-locally)),
and no `derive-catalog-visibility` (removed by [AP-14](./TICKETS.md#ap-14--catalog-and-category-policies): a catalog's visibility follows its own
`accessPolicy` only). Setting any of them fails the boot.

## Audit

[AP-18](./TICKETS.md#ap-18--the-access-audit-log). With `audit.enabled`, the get gate, the
reference gate and the contract check each publish one `AccessAuditRecord.Decision` per decision,
and a list publishes one `AccessAuditRecord.ListSummary`. In `observe` mode the audit is the entire
output of the feature.

**Emission.** `AccessAuditPublisher` hands each record to the `AccessAuditSink` on one daemon worker
through a bounded queue (`audit.queue-capacity`). `publish` never blocks. A full queue or a shutdown
drops the record, and a sink that throws loses only that record. The decision and the response
never wait on the audit. Dropped and failed records are counted in the Micrometer counter
`tmforum.access-policy.audit.records{outcome=dropped|failed}`, and a warning is logged at most once
per interval. Alert on it when the audit has to be complete.

**What a record says.** It says what was decided, not what happened to the response, so it has no
`mode` field. Each decision point publishes before it enforces, so an enforced `503` or `403` still
leaves its record.

| Field | `Decision` | `ListSummary` |
|---|---|---|
| `timestamp` | when the record was built | when the list ended |
| `permitted`, `reason`, `detail`, `policyUid` | the decision | – |
| `scope` | `catalog` or `contract.negotiation` | `catalog` |
| `resourceType`, `resourceId` | the entity whose policy was evaluated | `resourceTypes` of the list |
| `subject` | the identity, or `anonymous` | same |
| `method`, `path`, `requestId` | the request | same |
| `writtenType`, `writtenId` | the order or quote being written, contract records only | – |
| `decided`, `permitted`, `denied`, `undecided` | – | counts |
| `deniedByReason`, `deniedByPolicy`, `policiesTruncated` | – | denials per reason, per policy uid (at most 10 uids) |
| `outcome` | – | `COMPLETED`, `FAILED` or `CANCELLED` |

`undecided` counts returned items no decision was made for, which only `observe` leaves.

On a contract record, `resourceType`/`resourceId` name the offering whose `contract.negotiation`
rule was evaluated, and `writtenType`/`writtenId` the order or quote. There, `ENTITY_UNRENDERABLE`
means the *written* resource could not be rendered for the PDP, and `detail` says so.

**Reasons.** `AccessAuditReason` maps 1:1 from `AccessDecision.Source`. There is no "bypassed",
because AP-09 removed bypass.

| `AccessDecision.Source` | `reason` | `detail` |
|---|---|---|
| `POLICY` | `POLICY` | omitted: the PDP's reason may echo presented claims |
| `PDP_FAILURE` | `PDP_UNAVAILABLE` | this module's text |
| `UNREADABLE_POLICY` | `POLICY_UNREADABLE` | this module's text |
| `ENTITY_UNRENDERABLE` | `ENTITY_UNRENDERABLE` | this module's text |
| `DEFAULT` | `DEFAULT_DECISION` | omitted |

**Redaction.** A record holds the subject's identity, or `anonymous`, and nothing else of the
subject: never the token, the claims or the credential fingerprint. `path` is the request path
without the query string, because a filter may name what is being probed for.

**Request id.** Resolved once per request and cached as a request attribute, so every record of a
request shares it: a valid `X-Request-ID` (`[A-Za-z0-9._:-]`, at most 128 characters), else the trace
id of a valid W3C `traceparent` (32 lowercase hex characters, not all zeros), else a random UUID. A
header that fails validation is ignored, which prevents log injection.

**List volume.** `audit.list-detail` decides which per-entity records a list writes besides its
summary:
* `summary` (default): none. The summary alone.
* `denied`: one record per denied entity.
* `all`: one record per decided entity.

To find which listed entity was hidden, set `list-detail: denied`. Under `summary`, only the
`observe` `INFO` line names it.

**Observe lines.** An `observe` mode `OBSERVED_DENIAL` or `OBSERVED_CONTRACT_DENIAL` `INFO` line is
suppressed only when a per-entity record is published for the same decision, because only then
would it duplicate the record. The get gate, the reference gate and the contract check always
publish one, so with the audit on their line is dropped. A list under `summary` keeps the line of
each would-be denial.

**`observe` and `enforce`.** The record of a decision on the same entity, scope and subject is the
same in both modes, except for `timestamp` (and a generated request id). The *set* of decisions a
request makes can differ, so compare an `observe` log with a later `enforce` log per entity, not per
request:
* Paged lists. `enforce` refills through `PageRefill` until `limit` permitted items are found.
  `observe` decides only the page the storage returned, because it must not change the body or
  spend refill PDP calls. The summary counts and the number of per-entity list records differ.
  With `offset` 0, every entity `observe` decides is also decided by `enforce`. With a non-zero
  `offset` the two scans cover different storage positions, because `enforce`'s offset counts
  permitted items. A page `enforce` resumes from the cursor memo audits only the entities read after
  the memoised boundary: the boundary's verification and the discarded window of a stale resume are
  not audited. The summary counts of the same page therefore differ between a memo hit and a rescan
  from offset 0, so compare per entity, not per request.
* After a would-be denial. In `enforce`, a denied read ends the request's work on that entity:
  reference validation fails, or the contract check reads nothing. `observe` admits the entity and
  goes on, so it can make further decisions (the contract check, nested references) and publish
  their records.

**Audit off.** While `audit.enabled` is false no record is built, not just none published. Every
decision point checks `AccessAuditPublisher.isEnabled()` before building one, so the request id is
never resolved, and a list uses a no-op `ListAudit` that keeps no counters.

**Log format.** `LoggingAccessAuditSink`, the default sink, logs each record at `INFO` on the logger
`org.fiware.tmforum.accesspolicy.audit`. It uses the SLF4J 2 fluent API: every field is a key-value
pair `audit.<field>`, plus `audit.kind` (`decision` or `list-summary`). The two maps of a
`ListSummary` are the exceptions: `deniedByReason` becomes one key per reason,
`audit.deniedByReason.<REASON>`, and `deniedByPolicy` is one string under `audit.deniedByPolicy`
of space-separated `<uid>=<count>` entries, absent when no policy denied, so policy uids never
become attribute names. It also writes a readable message for the plain console pattern. The OTEL
Java agent exports the key-value pairs as OTLP log attributes when it runs with
`-Dotel.instrumentation.logback-appender.experimental.capture-key-value-pair-attributes=true`. Route
the logger to its own appender, or filter on it, to keep the audit apart from the application log.
A deployment may replace the sink with its own `AccessAuditSink` bean (`@Replaces(LoggingAccessAuditSink.class)`).

## Configuration

`@ConfigurationProperties("access-policy")`, in the style of
[`GeneralProperties`](../../common/src/main/java/org/fiware/tmforum/common/configuration/GeneralProperties.java):

```yaml
access-policy:
  # the whole feature; with this unset no bean below exists
  enabled: false
  mode: enforce                 # enforce | observe
  default-decision: allow       # allow | deny
  total-count: exact            # exact | omit | upstream
  max-scan: 2000                # storage entities one list request may read past its start (or memoised boundary); a page needing more answers 400
  overfetch-factor: 4           # window = remaining work × this, so sparse collections need fewer round trips
  max-window: 1000              # largest storage page; Orion-LD and Scorpio reject a limit above 1000, PostgreSQL has no cap
  max-container-scan: 5000      # catalogs + categories the container index may scan; more denies contained entities
  index-load-timeout: 60s       # one container index load; raise it with max-container-scan
  max-contract-offerings: 100   # distinct offerings one order or quote write may reference; more answer 400
  max-references: 1000          # ids the reference lookups of one request may name in total; more answer 400
  additional-governed-types: [] # NGSI-LD types a third-party PolicyCarrier governs; list them in every module
  max-concurrent-lists: 32      # decided lists in flight process-wide; one more answers 503
  max-concurrent-lists-per-subject: 4  # decided lists in flight per identity, anonymous counting as one
  decision-ttl: 60s             # a unit is mandatory, a unit-less value is silently dropped
  cursor-memo:
    enabled: true               # read per call; resume sequential pages from a memoised storage offset
    ttl: 60s                    # age bound of a memoised prefix from its last scan from offset 0, capped at decision-ttl
  fail-open: false
  pdp:
    url: http://odrl-pap:8080
    path: /validate
    timeout: 2s
    # instead of url, a micronaut.http.services.pdp.url(s) service may be set (path is then relative to it); exactly one
    # such a service url carries no path; a base path goes into micronaut.http.services.pdp.path
  jwt:
    jwks-uri: http://verifier:3000/.well-known/jwks
    issuer: https://verifier.example.org
    audience:
    identity-claim: verifiableCredential.issuer
  audit:
    enabled: false              # read per call; while false no record is built
    list-detail: summary        # summary | denied | all: per-entity records a list writes besides its one summary
    queue-capacity: 10000       # records waiting for the sink; one more is dropped and counted, read at startup
```

Governed types are intentionally not configurable: which entity carries which policy is a property
of the TMForum model, not of a deployment.

## Testing

Following the project's conventions ([AGENTS.md](../../AGENTS.md)):

* **Unit tests** (`*Test.java`, JUnit 5 + Mockito) for `PolicyResolver` (composition, uid collisions,
  depth limits, the container index) and for the page-refill arithmetic, which is where the bugs will
  be. Parameterized where the cases differ only in data — most of them do.
* **Contract tests** for the decorator against the existing
  `AbstractEntityRepositoryContractTest` fixtures, asserting that with the feature off it is
  transparent and with it on it still satisfies every rule the port's contract states — in
  particular "always emits a page".
* **Integration tests** (`*IT.java` extending `AbstractApiIT`) per use case in
  [USE_CASES.md](./USE_CASES.md), with a stub PDP. [UC-12](./USE_CASES.md#uc-12--paging-a-filtered-collection)
  is the one that must not be skipped: it is the property the whole design exists to preserve, and
  it asserts the `Link` relations and the `206`/`200` status, not only the body.
* Both broker profiles, since `totalCount` availability differs between them.

## Rollout

| Phase | Content |
|---|---|
| 0 | the PDP learns the instance-level vocabulary and the two scopes (external, see [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#vocabulary)) |
| 1 | `access-policy` module: properties, `Subject`, `SubjectResolutionFilter`, PDP client. No enforcement; the subject is merely resolvable |
| 2 | decorator: `get` only. `404` on deny; entity and token forwarded, owner exemption by policy, no local bypass; `observe` (would-be drops logged at `INFO`). [UC-1](./USE_CASES.md#uc-1--an-entity-restricted-by-a-subject-attribute) partially, [UC-7](./USE_CASES.md#uc-7--a-provider-manages-its-own-restricted-entity), [UC-8](./USE_CASES.md#uc-8--an-entity-without-a-policy-stays-public) |
| 3 | decorator: `findEntities` / `findEntitiesPolymorphic` with refill and `total-count`. [UC-3](./USE_CASES.md#uc-3--a-private-catalog-for-a-named-partner), [UC-6](./USE_CASES.md#uc-6--a-restriction-inherited-from-a-shared-service-specification), [UC-12](./USE_CASES.md#uc-12--paging-a-filtered-collection) |
| 4 | ordering and quote: contract-policy check on create. [UC-2](./USE_CASES.md#uc-2--visible-but-not-orderable) |
| 5 | audit (`observe` records it too), cursor memo |
| 6 | predicate push-down; infrastructure callers permitted by policy |

## Open questions

1. ~~**JWT validation dependency.**~~ Resolved by
   [AP-7](./DECISIONS.md#ap-7--validate-tokens-with-nimbus-jose-jwt-not-micronaut-security):
   `nimbus-jose-jwt` with a hand-written validator, since `micronaut-security` cannot be inert when off.
2. ~~**How does an entity declare the policies it carries?**~~ Resolved by AP-07. The carriers live
   where the module graph (`access-policy` ← `common` ← `service-shared-models` ←
   `product-shared-models`) lets them see both the SPI and the domain classes, so nothing is dragged
   the wrong way:
   - `common`: `PolicyValues`, the domain-free conversion of a stored value to a JSON map through the
     app's `ObjectMapper`;
   - `service-shared-models`: `CharacteristicPolicyValues` (the shared `authorizationPolicy`
     characteristic walk) and `ServiceSpecificationPolicyCarrier`;
   - `product-shared-models`: `ProductOfferingPolicyCarrier` (the `productOfferingTerm`
     `accessPolicy`/`contractPolicy` pair) and `ProductSpecificationPolicyCarrier`.

   The carriers are the first beans in the shared-models modules. With the feature on,
   `PolicyCarriers` loads every carried type in every consumer, so each consumer needs the carried
   types' full class closure at runtime. The shared-models modules take `resource-shared-models` (and
   `product-shared-models` takes `service-shared-models`) only as `provided`, so `agreement`, `party-role`, `usage-management`, `document-management` and
   `customer-bill-management` therefore declare `resource-shared-models`, and
   `customer-bill-management` also declares `service-shared-models`. Without them the context fails
   with `NoClassDefFoundError`, only when the feature is on. `PolicyCarriersStartupTest` in
   `party-role` and `customer-bill-management` guards this. `CatalogPolicyCarrier` and
   `CategoryPolicyCarrier` live in `product-shared-models` too, and `Catalog` moved there (keeping
   its package `productcatalog.domain`), so every module deciding offerings decides their catalogs.
3. ~~**Catalog and category policies.**~~ Resolved by [AP-14](./TICKETS.md#ap-14--catalog-and-category-policies): the policy rides on the entity as a
   top-level `accessPolicy` extension (`@schemaLocation`), no TMF620 change and no PDP registration
   ([§ 3 — on a catalog or category](#where-a-provider-writes-a-policy),
   [AP-2](./DECISIONS.md#ap-2--read-the-policies-the-entities-already-carry)).
4. **Orders, quotes, agreements and inventory** are listed as "party scoping, not offering policies".
   That rule — a consumer sees their own orders, a provider sees orders against their offerings —
   needs stating precisely enough to implement, and it is not obvious it belongs in this feature.
5. **`total-count: exact` under resource-constrained policies.** Deduplication weakens when a policy
   constrains on the entity id or category, because decisions stop being shareable. `max-scan` bounds
   the damage; whether such policies should instead force `omit` needs a benchmark.
6. **Sorting.** `orderBy` is applied by the broker over the unfiltered set. Filtering afterwards
   preserves relative order, so a sorted filtered page is still correctly sorted — but this should be
   asserted in a test rather than assumed.
7. **Who may list an entity in a container.** *Settled for [AP-14](./TICKETS.md#ap-14--catalog-and-category-policies):* a catalog or
   category passes its policy to whatever it lists, and the API adds no ownership check
   ([Who may write a container](#how-inherited-policies-are-found)). Who may write a container is not
   defined by this project; restrict it in front of the API.
