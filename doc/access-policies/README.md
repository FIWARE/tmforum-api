# Access policies on the TMForum APIs

Design documentation for an **optional** filter in `tmforum-api` that decides, per entity, whether
the calling subject may see or order it — from ODRL policies the entities already carry, with the
decision delegated to an external Policy Decision Point.

> **Status: implemented**, except phase 6 ([AP-20](./TICKETS.md#ap-20--predicate-push-down) predicate push-down,
> [AP-21](./TICKETS.md#ap-21--infrastructure-callers-by-policy) infrastructure callers by policy). The code and its
> Javadoc, mapped by [access-policy/README.md](../../access-policy/README.md), are the reference for what shipped;
> [RELEASE_NOTES_ACCESS_POLICIES.md](../../RELEASE_NOTES_ACCESS_POLICIES.md) is the release note. This folder is the
> analysis, the architecture and the use cases the implementation satisfies.

## Where this comes from

The requirement originates in the [FIWARE Data Space Connector](https://github.com/FIWARE/data-space-connector),
which bundles this project with an identity stack (VCVerifier, Trusted Issuers List) and an ODRL
Policy Administration Point. In that setting a provider publishes a `ProductOffering` and attaches
two ODRL policies to it — an **access policy** (who may see it) and a **contract policy** (who may
contract it). Today those policies are read by exactly one component, the EDC-based connector that
serves the **Dataspace Protocol** catalog. A consumer that instead calls these TMForum APIs, or uses
a marketplace UI built on them, sees and can order everything.

The policies are already in the entities this project serves: `ProductOffering.productOfferingTerm`
carries them. Nothing reads them here. That is the gap.

A worked example of what a provider wants and cannot currently express: *"this offering is visible
and orderable only to participants established in DE, AT or CH."*

## Why it lands in this project

The short version — the long one is [DECISIONS.md AP-3](./DECISIONS.md#ap-3--enforce-at-the-storage-port):

* **The policy is carried by the entity.** The component that just loaded the offering already holds
  its policy. Anything outside has to fetch it again, over HTTP, with privileged credentials. It is
  not a typed field: it survives in `Entity.additionalProperties` and needs a `@schemaLocation`
  ([D4](./TICKETS.md#blocking-design-corrections), [AP-01_FINDINGS](./AP-01_FINDINGS.md)).
* **Paging.** This project implements TMF630 pagination properly — `X-Result-Count`,
  `X-Total-Count`, `Link` with `self`/`first`/`prev`/`next`/`last`, and `206 Partial Content`, all
  derived from `PagedResult` in [`AbstractApiController#list`](../../common/src/main/java/org/fiware/tmforum/common/rest/AbstractApiController.java)
  and [`PaginationFilter`](../../common/src/main/java/org/fiware/tmforum/common/filter/PaginationFilter.java).
  A filter that removes items from a serialised response leaves every one of those describing a
  collection the caller cannot see. Filtering at the storage port keeps them honest.
* **Every caller arrives here.** Enforcement in a gateway covers the callers that happen to be
  routed through it; enforcement in the API covers all of them.

## Contents

| Document | What it covers |
|---|---|
| [ANALYSIS.md](./ANALYSIS.md) | What governs access to TMForum resources today, who calls these APIs, and the precise gap |
| [ARCHITECTURE.md](./ARCHITECTURE.md) | The design against this codebase: the storage-port decorator, subject resolution, the PDP client, pagination, configuration, rollout |
| [USE_CASES.md](./USE_CASES.md) | UC-1 … UC-12, with actors, preconditions, flow and acceptance criteria |
| [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md) | The ODRL a provider writes, and the vocabulary the PDP has to understand |
| [DECISIONS.md](./DECISIONS.md) | The decisions behind the design, including the gateway-plugin alternative and why it was dropped |
| [AP-01_FINDINGS.md](./AP-01_FINDINGS.md) | Whether a policy survives the entity round-trip on each carrier and storage, and the accessor paths to read it |
| [TICKETS.md](./TICKETS.md) | The implementation broken into tickets, their order and what each built, and the six points (D1–D6) where the design as first written did not hold against the code |

## Reading order

[ANALYSIS.md](./ANALYSIS.md) for why the feature is needed. [USE_CASES.md](./USE_CASES.md) for what
it does. [ARCHITECTURE.md](./ARCHITECTURE.md) if you are going to change it.
[TICKETS.md](./TICKETS.md) for what each ticket built.

## The shape of it, in one paragraph

A new optional module provides three things: an `HttpServerFilter` that resolves the calling subject
from a bearer token, a decorator around the
[`EntityReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/EntityReadRepository.java)
storage port that filters what the port returns, and a client for the Policy Decision Point. With
`access-policy.enabled` unset, `@Requires` keeps every one of those beans out of the context and the
APIs behave exactly as they did before. With the feature on, a `GET` of a restricted entity answers `404`, a
list omits it and still returns a full page, with `X-Total-Count`, the `Link` relations and the `206` status
describing only what the caller may see (see `access-policy.total-count` in
[ARCHITECTURE.md § Configuration](./ARCHITECTURE.md#configuration)), and a `ProductOrder` or `Quote` referencing an
offering whose contract policy does not permit the caller is refused with `403` before anything is written. A
product offering, product specification, catalog, category or service specification the caller may not see is
treated as unknown wherever it is referenced, under any `href`: a `POST` or `PATCH` that references it answers
the same `400` as an unknown id. While the PDP is unreachable (and `fail-open` is `false`), every such reference
answers that `400` too, so writes referencing governed entities fail until the PDP is back.

## Prerequisites outside this project

* A **Policy Decision Point** that evaluates ODRL. The reference implementation is the
  [ODRL-PAP](https://github.com/SEAMWARE/odrl-pap) and its `/validate` endpoint; the project depends
  on the endpoint contract, not on that implementation.
* **Callers must forward the end user's token.** A caller acting on a user's behalf that sends no
  token is, to this filter, anonymous. See
  [ARCHITECTURE.md § Identity](./ARCHITECTURE.md#identity-who-is-calling).
* **A rate limit in front of the list endpoints.** In `enforce`, one list request may read, render and
  decide up to `max-scan` entities (`max(max-window, limit) + max-scan` when a stale cursor-memo entry is discarded), and the list caps bound requests in flight per identity, not the
  number of identities. See
  [ARCHITECTURE.md § Scan budget and load bound](./ARCHITECTURE.md#scan-budget-and-load-bound-enforce-mode).
* **On Orion-LD or Scorpio, the broker's result count.** Every module ships
  `general.countHeader: NGSILD-Results-Count`. Keep it set, and make sure your broker returns that
  header: without it the startup fails, or, if the broker ignores the header, every offering and
  category in a catalog answers `404`, also under `fail-open: true`. See
  [ARCHITECTURE.md § Defaults and failure modes](./ARCHITECTURE.md#defaults-and-failure-modes).
* **Governed entities of another deployment are not referenceable unvalidated.** In `enforce`, a
  reference whose id names a governed type is validated as local even under an href on a
  `references.external-hosts` host, so it answers `400` unless the entity exists here and the caller
  may read it. See [DECISIONS.md AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read).
* **Restrict who may write catalogs and categories.** A catalog or category passes its
  `accessPolicy` to every entity it lists, whoever owns that entity, and this project does not
  authorize writes: neither the API nor its PDP calls check who may `POST` or `PATCH` a `/catalog`
  or `/category`. Restrict those operations to trusted providers at the gateway or identity layer in
  front of the API. See
  [ARCHITECTURE.md § How inherited policies are found](./ARCHITECTURE.md#how-inherited-policies-are-found).
