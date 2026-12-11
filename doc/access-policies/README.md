# Access policies on the TMForum APIs

Design documentation for an **optional** filter in `tmforum-api` that decides, per entity, whether
the calling subject may see or order it — from ODRL policies the entities already carry, with the
decision delegated to an external Policy Decision Point.

> The code and its Javadoc, mapped by [access-policy/README.md](../../access-policy/README.md), are the
> reference; [RELEASE_NOTES_ACCESS_POLICIES.md](../../release-notes/RELEASE_NOTES_ACCESS_POLICIES.md) is the
> release note. This folder is the architecture, the decisions and the use cases behind it.

## Where this comes from

The requirement originates in the [FIWARE Data Space Connector](https://github.com/FIWARE/data-space-connector),
which bundles this project with an identity stack (VCVerifier, Trusted Issuers List) and an ODRL
Policy Administration Point. In that setting a provider publishes a `ProductOffering` and attaches
two ODRL policies to it — an **access policy** (who may see it) and a **contract policy** (who may
contract it). Today those policies are read by exactly one component, the EDC-based connector that
serves the **Dataspace Protocol** catalog. A consumer that instead calls these TMForum APIs, or uses
a marketplace UI built on them, sees and can order everything.

Those policies sit in the entities this project serves (`ProductOffering.productOfferingTerm`), but in the
connector's shape: two bodies, bound by where they are attached. This project reads one plain ODRL policy
per entity instead, a top-level `accessPolicy` schema extension, and asks the PDP with the ODRL action
`read` (visible) or `use` (orderable)
([DECISIONS.md AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)).

A worked example of what a provider wants and cannot currently express: *"this offering is visible
and orderable only to participants established in DE, AT or CH."*

## Why it lands in this project

The short version — the long one is [DECISIONS.md AP-3](./DECISIONS.md#ap-3--enforce-at-the-storage-port):

* **The policy is carried by the entity.** The component that just loaded the offering already holds
  its policy. Anything outside has to fetch it again, over HTTP, with privileged credentials. It is
  not a typed field: it survives in `Entity.additionalProperties` and needs a `@schemaLocation`
  ([policy round-trip finding](./AP-01_FINDINGS.md), [hosting the schema](#hosting-the-schema)).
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
| [ARCHITECTURE.md](./ARCHITECTURE.md) | The design against this codebase: the storage-port decorator, subject resolution, the PDP client, pagination, configuration |
| [USE_CASES.md](./USE_CASES.md) | UC-1 … UC-12, with actors, preconditions, flow and acceptance criteria |
| [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md) | The ODRL a provider writes, and the vocabulary the PDP has to understand |
| [DECISIONS.md](./DECISIONS.md) | The decisions behind the design, including the gateway-plugin alternative and why it was dropped |
| [AP-01_FINDINGS.md](./AP-01_FINDINGS.md) | Whether a policy survives the entity round-trip on each carrier and storage, and the accessor paths to read it |

## Reading order

[USE_CASES.md](./USE_CASES.md) for what it does. [ARCHITECTURE.md](./ARCHITECTURE.md) if you are going
to change it. [DECISIONS.md](./DECISIONS.md) for why it is built this way.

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
offering whose policy does not permit the caller `use` is refused with `403` before anything is written. A
product offering, product specification, catalog, category or service specification the caller may not see is
treated as unknown wherever it is referenced, under any `href`: a `POST` or `PATCH` that references it answers
the same `400` as an unknown id. While the PDP is unreachable (and `fail-open` is `false`), every such reference
answers that `400` too, so writes referencing governed entities fail until the PDP is back.

## Prerequisites outside this project

* A **Policy Decision Point** that evaluates ODRL. The reference implementation is the
  [ODRL-PAP](https://github.com/SEAMWARE/odrl-pap) and its `/validate` endpoint; the project depends
  on the endpoint contract, not on that implementation.
* **A PDP that matches the request's action.** A request with action `use` must be answered only by rules
  whose action is `use` or broader, never by a `read` rule (exact matching and ODRL's `includedIn` hierarchy
  both qualify). See [DECISIONS.md AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension).
* **The policy schema, hosted.** See [Hosting the schema](#hosting-the-schema).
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

## Hosting the schema

A policy is a schema extension: an entity carrying `accessPolicy` must name a `@schemaLocation` whose schema
admits it, or the write answers `400`. The project ships
[`extension-schemas/tmf-access-policy.json`](../../extension-schemas/tmf-access-policy.json); its `$id` is
`https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json`. That URL
follows the repository's `main` branch, so do not point stored entities at it: the migrator has no default and
writes whatever `--schema-location` names.

Every deployment must serve that file, or a schema that `allOf`s it, at a URL the API can reach, and its
entities must point there. The API loads the schema to validate a write, so an unreachable
`@schemaLocation` answers `400`; a deployment without outbound access to GitHub hosts its own copy (the ITs
serve it from the `schema-provider` ConfigMap in [`k3s/schema-provider`](../../k3s/schema-provider/static-fileserver.yaml)).
An entity that needs another extension as well names its own schema, which must `allOf`
`tmf-access-policy.json`.

## Upgrading to one plain access policy

The release that brings [AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension) changes
what a stored policy means from the deploy on, before any data is migrated: every body is sent to the PDP whole,
a term's `contractPolicy` is no longer read, and a top-level `accessPolicy` on an offering or specification
governs `read` and `use`. The migrator's dry run names every entity affected. The procedure, with
[`migrate-access-policies`](../../data-migrator/README.md#migrate-access-policies):

1. **Before deploying**, run the dry run against the current storage, with the API's configuration so prefixes
   and `@context`s expand as the deployed API will:
   `migrate-access-policies --storage <broker|postgresql> --dry-run --schema-location <the hosted schema>
   --access-policy-config <the API's file>`. It exits `3` while it reports `contract-policy-dropped`,
   `governs-orders`, `unorderable` or `refused-at-use`, so a rollout pipeline can stop on it.
2. Act on its flags:
   * `unorderable`: add a `use` permission to the existing top-level `accessPolicy` if the entity should stay
     orderable.
   * `refused-at-use`: the order check refuses the body without asking the PDP, because a rule may constrain the
     resource (with `pdp.matches-action: false`, a `read` rule's owner clause or `odrl:target` counts too). Drop
     that constraint; if only `read` rules are flagged and the PDP matches on action, set `matches-action` back to
     `true` (the default).
   * The edits for `governs-orders` and `contract-policy-dropped` below are made now, **before deploying**. The
     previous release does not read a top-level `accessPolicy` on an offering or specification, so a policy
     written now takes effect when the new release starts and not before. Written after the deploy, it leaves a
     window in which those orders are not gated: a term's `contractPolicy` is no longer read, and the
     `contract.negotiation` rules of an `authorizationPolicy` characteristic no longer count at `use` (legacy
     bindings are skipped there), so the offering falls back to `default-decision` (`allow` unless configured)
     for anyone who can see it. The schema must already be hosted ([§ Hosting the schema](#hosting-the-schema)).
   * `governs-orders`: the entity has no top-level policy yet, so there is nothing of this project's own to edit.
     Do not add the `use` permission to the legacy body: a term's `accessPolicy` is `fdsc-edc`'s EDC access
     policy, and the `authorizationPolicy` characteristic is applied to the purchased service at order activation
     ([§ Authoring](./POLICY_EXAMPLES.md#authoring-for-this-project-and-the-connector)). A plain `--apply` copies
     the legacy body without `use`, and under the PDP's default deny the entity cannot be ordered from then on.
     For an entity that must stay orderable, write its top-level `accessPolicy` by hand instead, before
     deploying: the legacy body's access rules plus a `use` permission, under a `@schemaLocation` that is, or
     `allOf`s, `tmf-access-policy.json`. The migrator then reports the entity as `conflict` and leaves it alone
     (and the next dry run flags the new body `previously-not-read`, as expected). The alternative is to let
     `--apply` copy the body and edit the top-level copy right after it; orders of that entity are refused between
     the two, and the window above applies until then.
   * `contract-policy-dropped`: an offering whose orders were gated only by a term's `contractPolicy` falls back
     to the default decision at `use` from the deploy on, until it has a top-level policy with a `use`
     permission. Write that policy by hand before deploying, as above. The same applies to `contract.negotiation`
     rules in a specification's `authorizationPolicy` characteristic, so check the `governs-orders`
     specifications as well: such a characteristic stops gating orders at the deploy.
   * `hidden-on-deploy`: add a `read` permission wherever the body should keep its entity visible, on any binding,
     catalogs and categories included. For a `use`-only body this holds only under exact action matching at the
     PDP.
   * `previously-unreadable`: review the body. The previous release failed closed on it; it is now sent whole
     and may permit.
   * `previously-ignored-rules`: review the body. Rules the previous release dropped at `read` (unscoped, or
     scoped other than `catalog`) now reach the PDP and may narrow or widen visibility.
   * `previously-not-read`: review the top-level policy on that offering or specification. It was ignored
     before, and governs `read` and `use` from the deploy on.
   * A flagged term `accessPolicy` is also the connector's EDC access policy. If adding a `read` rule there is
     unwanted for `fdsc-edc`, migrate it to the top level, add the `read` rule to the top-level copy, and deploy
     with `access-policy.legacy-bindings: false` instead; while it is on, the term body still applies at `read`.
3. **Update the audit consumers.** Every log query, dashboard or alert that matches the audit field `scope` must
   match `action` from the deploy on, with the values `catalog` and `contract.negotiation` becoming `read` and
   `use`.
4. Deploy with `access-policy.legacy-bindings: true` (the default; it logs a deprecation `WARN` at startup).
   The legacy bindings keep deciding visibility, at `read` only. If step 2 is not finished for every order
   finding, also set `access-policy.default-decision-use: deny`: an offering without a policy is then
   unorderable instead of orderable by anyone who can see it, while `read` keeps `default-decision`. Remove it
   once every orderable offering has a policy granting `use`.
   `access-policy.pdp.matches-action` is on by default, which asserts that the PDP answers a `use` request only
   from `use` (or broader) rules. Turn it off for a PDP that ignores action; a policy whose `read` rule
   constrains the resource (an owner clause) is then refused at `use`
   ([ARCHITECTURE.md § Writes](./ARCHITECTURE.md#writes-ordering-and-quoting)).
5. Finish anything step 2 left over: a `use` permission still missing, or a hand-written top-level policy not
   yet written (orders of that entity were ungated or refused since the deploy). Then run
   `migrate-access-policies --dry-run` again.
6. Run `migrate-access-policies --apply`. It copies a single legacy body verbatim to the top level and never
   merges, overwrites a different top-level policy or a foreign `@schemaLocation`; it reports those for manual
   work. A plain `--apply` needs no write freeze. A term's `accessPolicy` is never removed, because `fdsc-edc`
   still reads it.
7. Set `access-policy.legacy-bindings: false`.

**The `authorizationPolicy` characteristic is not only a legacy binding.** The deployment applies it to the
purchased service at order activation, and its rules there are data-plane rules (what the buyer may do with the
service), not rules about who may see or order the specification. Two consequences:
* `--apply` copies the body whole, so its data-plane rules become access rules of the top-level policy and reach
  the PDP at `read` and `use`. The dry run flags such bodies as `previously-ignored-rules`. Before migrating, split
  the access rules out: write the top-level `accessPolicy` by hand with only those (step 2), so the migrator
  reports `conflict` and leaves the characteristic as it is.
* `--apply --remove-legacy` deletes the characteristic, and with it a policy that order activation still
  enforces. Do not pass `--remove-legacy` while order activation reads the characteristic. When it no longer
  does, `--apply --remove-legacy` also needs a write freeze on product and service specifications while it runs,
  because it rewrites their characteristic list whole.

The runbook ([RUNBOOK_POSTGRESQL.md § 10](../../data-migrator/RUNBOOK_POSTGRESQL.md#10-access-policies-ap-24-any-deployment))
summarises the dry-run and apply steps for any deployment; the order of deploy, `--apply` and
`legacy-bindings` is the one above.

