# Use cases

What the feature has to do, written so that each case can be read by someone deciding whether it
solves their problem, and by someone deciding whether the implementation is finished.

Each case names the integration test that proves it. Tests follow the project's conventions: an
`*IT.java` extending `AbstractApiIT`, with a stub Policy Decision Point, parameterized where the
cases differ only in data.

**Actors.** *Provider* publishes the catalog. *Consumer A* qualifies for the policies below
(`country: DE`); *Consumer B* does not (`country: SG`). "Qualifies" always means: the subject
resolved from the caller's token satisfies the policy's constraints.

| # | Use case | Action |
|---|---|---|
| [UC-1](#uc-1--an-entity-restricted-by-a-subject-attribute) | Entity restricted by a subject attribute | `read` + `use` |
| [UC-2](#uc-2--visible-but-not-orderable) | Visible but not orderable | `use` |
| [UC-3](#uc-3--a-private-catalog-for-a-named-partner) | Private catalog for a named partner | `read`, inherited |
| [UC-4](#uc-4--one-policy-one-answer-on-every-path) | One policy, one answer on every path | both |
| [UC-5](#uc-5--a-caller-acting-for-a-user) | A caller acting for a user | `read` |
| [UC-6](#uc-6--a-restriction-inherited-from-a-shared-service-specification) | Restriction inherited from a composed specification | `read` |
| [UC-7](#uc-7--a-provider-manages-its-own-restricted-entity) | The owner is not hidden from itself, by policy | all |
| [UC-8](#uc-8--an-entity-without-a-policy-stays-public) | No policy, no change | all |
| [UC-9](#uc-9--a-policy-change-takes-effect) | Policy change takes effect | `read` |
| [UC-10](#uc-10--infrastructure-callers-read-by-policy) | Infrastructure callers read by policy | all |
| [UC-11](#uc-11--a-denied-access-is-auditable) | Denied access is auditable | all |
| [UC-12](#uc-12--paging-a-filtered-collection) | Paging a filtered collection | `read` |

---

## UC-1 — An entity restricted by a subject attribute

*The case that motivates the feature.*

**Goal.** The provider publishes an offering that should be seen and ordered only by participants
established in DE, AT or CH — a legal constraint, because the service processes data that may not
leave the region.

**Preconditions.** `access-policy.enabled: true`. The offering carries a top-level `accessPolicy` whose
`read` and `use` permissions constrain the subject's `country` to `{DE, AT, CH}`
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#an-entity-restricted-by-a-subject-attribute)). Both
consumers present a token the filter can validate, carrying their `country`.

**Main flow.**
1. Consumer A lists `GET /productOffering`. The decorator resolves the policy from the entity and
   asks the PDP with action `read`. `DE` satisfies the constraint; the offering is in the response.
2. Consumer A creates a `ProductOrder` for it. The same policy is evaluated with action `use` and
   permits. The order is created.

**Alternative flow — a consumer who does not qualify.**
1. Consumer B lists the same collection. The offering is absent, and the page is *full*: asking for
   `limit=20` returns 20 visible offerings while any remain.
2. Consumer B, having learned the id elsewhere, calls `GET /productOffering/{id}`. The answer is
   **`404`**, byte-identical to the response for an id that does not exist.
3. Consumer B posts a `ProductOrder` referencing the id anyway. The answer is **`403`** naming the
   offering; nothing is persisted.

**Acceptance criteria.**
* The qualifying consumer's result is identical to the feature being off.
* The non-qualifying consumer can neither enumerate, read, nor order the offering.
* No credential other than the one actually presented influences the decision.
* The `404` body and headers are indistinguishable from a genuine miss.

**Integration test** — `AccessPolicyProductOfferingIT`:
`list` as A contains the id; `list` as B does not; `get` as B is `404` with the standard error body;
`POST /productOrder` as B is `403` and a subsequent `list` of product orders is empty.

---

## UC-2 — Visible but not orderable

**Goal.** The offering is discoverable — it is part of the public portfolio — but only subjects with
a particular credential may actually order it.

**Preconditions.** The offering's `accessPolicy` has an unconstrained `read` permission and a `use`
permission constrained on a membership claim
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#visible-but-not-orderable)).

**Main flow.**
1. The consumer lists offerings; the offering is present with its full description.
2. `GET /{id}` answers `200`.
3. `POST /productOrder` is refused with `403`, and the problem detail names the offering and the
   failing policy's label (its `odrl:uid`), so the consumer can work out which credential to obtain.

**Acceptance criteria.**
* Visibility and orderability are independently decidable; denying orderability does not deny
  visibility. An offering hidden at `read` cannot be ordered either: reference validation treats it
  as unknown ([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)).
* The decision happens **before** anything is written — no order in an intermediate state remains.

**Integration test** — `AccessPolicyOrderingIT`: `get` is `200`; `POST /productOrder` is `403`; the
product-order collection is unchanged.

---

## UC-3 — A private catalog for a named partner

**Goal.** A "Partner Preview" `Catalog` holding several offerings, visible to one named subject. The
provider wants to write the restriction **once**, on the catalog, not on every offering in it.

**Preconditions.** The policy is carried on the catalog as a top-level `accessPolicy` extension,
with a `@schemaLocation` that admits it
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#a-catalog-restricted-to-a-named-partner)); nothing is
registered at the PDP. The categories and offerings in it carry no policy of their own. An offering
is in the catalog through any link, held by either side: its `category`, or a category's
`productOffering`, with the category listed in the catalog's `category` directly or below a parent
(`parentId` or the parent's `subCategory`).

**Main flow.**
1. The partner lists catalogs; the preview catalog is present, and its categories and offerings are
   listed.
2. Any other consumer lists catalogs; the preview catalog is absent — and **its categories and
   offerings are absent too**, by downward inheritance.
3. That consumer reads a preview category or offering by id: `404`.

**Acceptance criteria.**
* One policy on the catalog governs every category and offering in it, whichever side holds each
  link.
* An offering's own policy, where it has one, is combined with the catalog's, never overridden.
* An empty catalog stays visible: a catalog's visibility is its own policy's, there is no upward
  rule.
* The catalog's policy is not asked at `use`; an offering it hides from a consumer cannot be ordered by
  that consumer, because the order reads the offering at `read` first.

**Integration test** — `AccessPolicyCatalogIT`, on every storage.

---

## UC-4 — One policy, one answer on every path

*The regression guard for the gap the feature exists to close.*

**Goal.** For one offering with one policy, every path of this API answers the same question the
same way: list, read by id, a reference from another entity, and an order or quote, on every storage.

**Preconditions.** An offering with a restrictive top-level `accessPolicy`, and a consumer who does not
qualify.

**Main flow.** The offering is absent from `GET /productOffering`, answers `404` by id, is an unknown
reference (`400`) in a write that names it, and cannot be ordered.

**Acceptance criteria.**
* The provider authored **one** policy for the TMF APIs, not one per path.
* Changing it changes every answer.
* The body reaches the PDP as written; this project rewrites, narrows or re-keys nothing in it.
* The Dataspace Protocol catalog reads the connector's own binding (a term's `accessPolicy`), not this
  one ([DECISIONS.md AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)). A
  provider keeps the two consistent by writing the same rules into both
  ([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#authoring-for-this-project-and-the-connector)).

**Integration test** — `AccessPolicyProductOfferingIT` covers list, read, `PATCH` and `DELETE`;
`AccessPolicyOrderingIT.aDspaceScopeReachesThePdpUnchanged` asserts that the body the stub PDP receives, on a
read and on an order, is the stored one, `dspace:scope` keys included.

---

## UC-5 — A caller acting for a user

**Goal.** A UI backend — a marketplace, a portal — calls these APIs on behalf of a logged-in user,
and the user's policies apply. This is the path most humans actually use.

**Preconditions.** The caller forwards the user's access token on its outbound calls. It reaches
this service directly, without any gateway; the filter enforces regardless of how the request
arrived.

**Main flow.**
1. A user of a qualifying consumer browses the catalogue; the offering is listed and orderable.
2. A user of a non-qualifying consumer browses the same catalogue; the offering is not listed, and a
   direct link to its detail page shows a not-found.
3. A stale cart entry reaching checkout is refused with `403`.

**Acceptance criteria.**
* The UI needs no change: it shows what the API returns, and needs no new route or proxy.
* A caller that forwards **no** token, or a token the filter rejects, is anonymous and goes to the
  PDP like any other caller; no setting exempts it locally. `observe` mode logs at `INFO` what
  *would* have been hidden. Token forwarding is the feature's one hard external dependency, and it is
  measured rather than assumed.

**Integration test** — `AccessPolicySubjectResolutionIT`: the same request with A's token, with B's
token, with a rejected one and with none, in `enforce` and in `observe`; `AccessPolicyAnonymousIT`
for the anonymous verdict.

---

## UC-6 — A restriction inherited from a shared service specification

**Goal.** The restriction lives where the restricted thing lives — on the `ServiceSpecification` —
and every product composed of it inherits it, with no policy authored on the products.

**Preconditions.** A `ServiceSpecification` carries a top-level `accessPolicy` with a `read` permission
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#a-visibility-policy-on-a-service-specification)). Two `ProductSpecification`s reference it; two
offerings reference those; a third offering is built from something else.

**Main flow.** A non-qualifying consumer lists offerings and sees only the third. Adding a fourth
product composed of the restricted service hides it immediately, with nothing authored on it.

**Acceptance criteria.**
* Resolution unions across levels, keys each body by its canonical digest, and is bounded by a depth
  limit. Equal bodies on two levels are asked once; different bodies must all permit, whatever their
  `odrl:uid`.
* A legacy `authorizationPolicy` characteristic is still read at `read` while
  `access-policy.legacy-bindings` is on, and never at `use`.
* The composition walk reads through the **delegate**: a restricted specification does not make
  itself unresolvable to the resolver that is trying to read it.

**Integration test** — `AccessPolicyCompositionIT`, including one PDP call for equal bodies on two paths. The depth
limit is covered by `PolicyResolverTest`: the production carriers cannot build a chain deep enough
to reach it.

---

## UC-7 — A provider manages its own restricted entity

**Goal.** The seller who published a restricted offering keeps seeing and editing it. A naive
implementation hides the offering from its owner, who then cannot fix the policy that hides it.

**Preconditions.** The entity's policy permits the owner: an `odrl:or` of the business constraint
and `tmf:relatedParty` matching the caller
([POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#the-owner-keeps-reading-its-own-entity)). There is no
`owner-exempt` switch: all access decisions belong to the ODRL-PAP.

**Main flow.** The provider lists, reads, updates and retires its own offerings because the policy
permits it — and does **not** see another provider's restricted offerings.

**Acceptance criteria.**
* The API extracts nothing: it forwards the whole entity (its TMF representation, as `GET` returns
  it) and the validated token, and the PDP decides over `relatedParty`. The owner's read costs a PDP
  call like any other.
* Resolving a party reference id (e.g. `urn:ngsi-ld:organization:<uuid>`) to the caller's DID is the
  PAP's job, not the API's.
* A policy without the owner clause locks the owner out — documented as the behaviour, not filed as
  a bug.
* The caller's `fields` never changes what the policy sees.

**Integration test** — `AccessPolicyOwnerExemptionIT`, parameterized over owner and non-owner.

---

## UC-8 — An entity without a policy stays public

**Goal.** Enabling the feature changes nothing until a policy exists.

**Main flow.** With `default-decision: allow`, every consumer sees what they saw before, and **no
PDP call is made** for an entity no policy governs.

**Alternative flow.** With `default-decision: deny`, an entity is invisible until a policy permits
it: a consumer with no qualifying credential gets an empty collection. Since an entity with no
policy has no owner clause either, the provider is hidden from it too until it attaches a policy that
permits itself (UC-7).

**Acceptance criteria.**
* With `access-policy.enabled` unset, the decorator bean does not exist at all — assert on the
  application context, not only on behaviour.
* With it enabled and no policies present, the stub PDP receives zero requests.

**Integration test** — `AccessPolicyDefaultsIT`, parameterized over `default-decision`, plus a
context assertion that no `access-policy` bean is present when the feature is off.

---

## UC-9 — A policy change takes effect

**Goal.** Widening or narrowing a policy on a published entity takes effect without a restart.

**Main flow.** An offering restricted to `DE` is invisible to an `AT` consumer; the provider widens
the policy to `{DE, AT, CH}`; within the decision TTL the `AT` consumer sees it; narrowing it back
hides it again on the same terms.

**Acceptance criteria.**
* The staleness window is bounded by `decision-ttl` and documented.
* Narrowing is as prompt as widening — no cache path makes a revocation slower than a grant.
* Entities already ordered are unaffected: hiding an offering does not revoke what was bought.

**Integration test** — `AccessPolicyCacheIT` with a short `decision-ttl`.

---

## UC-10 — Infrastructure callers read by policy

**Goal.** The components that make the surrounding deployment work — order activation
(`contract-management`), catalog building (the EDC connector), consent projection
(`consent-facade`) — keep reading what they need once access policies are enabled. None of them
sends a token today. Since every access decision belongs to the ODRL-PAP, no
caller is exempted locally: they read because the PAP permits them, and enabling the feature
requires that they present a token it permits (or that the policies permit anonymous reads of what
they need).

**Preconditions.** Access policies enabled. `bypass-unauthenticated`, `bypass-roles` and
`bypass-subjects` no longer exist (removed; setting one fails the boot).

**Main flow.**
1. A request with no `Authorization` header goes to the PDP as anonymous; a restricted entity
   answers `404` unless a policy permits anonymous reads.
2. A request with a token the PAP permits reads the entity; the audit tells it apart from an
   anonymous read by subject.
3. Migration: run in `observe`, read the `INFO` would-be-drop lines for those callers, give them
   tokens and policies, then switch to `enforce`.

**Acceptance criteria.**
* No caller is exempted by configuration; a permitted infrastructure read is a PDP permit.
* The documentation states the deployment obligation plainly: before enabling, the infrastructure
  callers present a token the PAP permits, otherwise order activation and catalog building get
  `404`.
* Reads made outside an HTTP request (migrators, TMF notifications, the outbox) are not caller reads
  and pass through unfiltered.

**Integration test** — `AccessPolicyAnonymousIT` (anonymous verdict, both ways). No test covers a
permitted infrastructure token.

---

## UC-11 — A denied access is auditable

**Goal.** Every decision is explainable afterwards, and `observe` mode makes a policy's impact
measurable before it is enforced.

**Main flow.** A consumer reports a missing offering; the operator finds one audit record per denied
entity carrying the decision, the policy uid, the resource id, the subject and a reason. Before
narrowing a policy, the operator runs in `observe` mode and counts what *would* be denied.

A get, a reference and a contract check always leave a per-entity record. A list leaves one summary,
and a record per denied entity only with `audit.list-detail: denied` (or `all`). Under the default
`summary`, the `observe` `INFO` line still names each would-be denied listed entity. That line is
suppressed only where a per-entity record replaces it.

`observe` and `enforce` record each decision alike, but a request can make a different set of
decisions in each mode: on a paged list, `enforce` refills the page and `observe` decides only the
page the storage returned, and after a would-be denial `observe` goes on to decisions `enforce`
never makes. Compare the two logs per entity, not per request
([Audit](./ARCHITECTURE.md#audit)).

**Acceptance criteria.**
* One record per decision, emitted asynchronously, never changing the decision or the response.
* `observe` produces the same record as `enforce` for the same decision (except `timestamp`) and
  filters nothing.
* The reason distinguishes "denied by policy X" from "denied because the PDP was unreachable".

**Integration test** — `AccessPolicyAuditIT`, asserting record content and that `observe` leaves the
body untouched.

---

## UC-12 — Paging a filtered collection

*The property the whole design exists to preserve.*

**Goal.** Filtering is invisible in the paging contract. A client pages a filtered collection exactly
as it pages an unfiltered one.

**Preconditions.** 100 offerings, 40 of them restricted from this consumer. `total-count: exact`,
and a storage that reports a total: PostgreSQL always does, and on Orion-LD or Scorpio
`general.countHeader` must be set (it is by default).

**Main flow.**
1. `GET …/productOffering?limit=20&offset=0` returns **20** offerings, all permitted.
2. `X-Result-Count: 20`. `X-Total-Count: 60` — the collection *as this consumer sees it*.
3. The `Link` header's `next` and `last` point into the 60, not the 100. The status is
   `206 Partial Content`.
4. `offset=20`, `offset=40` return the next twenty and the last twenty. Pages neither overlap nor
   skip. `offset=60` returns an empty array with `206` and `X-Total-Count: 60`, as an unfiltered list
   past its end does, so the status does not reveal the filtering.
5. The provider, permitted by the policies' owner clause, pages the same collection and sees 100 in
   five pages.

**Alternative flows.**
* **Past the scan bound.** The match set exceeds `max-scan`: `X-Total-Count` and `last` are omitted
  rather than reported unverified, the status stays `200`, and `next` falls back to the
  `returnedCount == limit` heuristic — which is correct precisely because pages are refilled. Paging
  still works for pages that start within `max-scan` storage entities, and past them by sequential
  paging from offset 0: the cursor memo resumes each page where the previous one ended. A deep
  random `offset` answers `400`. After a governed write anywhere in the cluster, or once the walk outlives
  `min(cursor-memo.ttl, decision-ttl)` from its last scan from offset 0, the next deep page answers `400`
  until the client restarts at offset 0; see
  [ARCHITECTURE.md § Cursor memo](./ARCHITECTURE.md#cursor-memo).
* **`total-count: upstream`.** The unfiltered total is passed through. This leaks the size of the
  hidden set and produces links into it; the test asserts that it does, so nobody enables it by
  accident.
* **No broker total.** On a profile where the broker reports none, the result stays `null` as it does
  today, and only the refill behaviour is observable.

**Acceptance criteria.**
* Every full page holds exactly `limit` items while items remain.
* `offset` indexes the *filtered* sequence, so consecutive pages are disjoint and complete.
* `X-Total-Count`, when sent, counts only what the caller may see.
* `Link` relations and the `200`/`206` status are consistent with the filtered total.
* Sorting is preserved: a filtered page of a sorted collection is still correctly sorted.

**Integration test** — `AccessPolicyPaginationIT`, parameterized over `total-count` (including
`exact` with `max-scan` below the collection size) and run on Orion-LD, Scorpio and PostgreSQL. It asserts headers and status, not only the body — a
test that checks the array and not the `Link` header would pass while the feature is broken.
