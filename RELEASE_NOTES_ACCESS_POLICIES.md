# Release Notes: per-entity access policies

## Overview

Adds optional, per-entity access control to every TMForum API. With `access-policy.enabled: true`, each read of a
governed entity (`ProductOffering`, `ProductSpecification`, `Catalog`, `Category`, `ServiceSpecification`) made for
an HTTP caller is decided by an external Policy Decision Point (PDP), typically the ODRL-PAP. The PDP decides over the
ODRL policies the entity carries, plus those of what it is composed of and of the catalogs and categories that list
it. Creating or patching a product order or quote is also checked against each referenced offering's contract
policy. The caller is identified by the bearer token, validated here against the issuer's JWKS.

The feature is **off by default and inert when off**: with `access-policy.enabled` unset or `false` none of its
beans exist, so nothing is decided, cached, logged or audited. The exceptions are listed under
[Always on](#always-on).

* Configuration, the class map and the limits: [access-policy/README.md](./access-policy/README.md).
* Design, decisions, use cases and the policy vocabulary: [doc/access-policies](./doc/access-policies/README.md).

## Shipped phases

The phases and ticket ids are those of [TICKETS.md](./doc/access-policies/TICKETS.md), which follows
[ARCHITECTURE.md § Rollout](./doc/access-policies/ARCHITECTURE.md#rollout). Ticket ids are zero-padded (AP-01 …
AP-23). Decision records are not (AP-1 … AP-10 in [DECISIONS.md](./doc/access-policies/DECISIONS.md)), and AP-10
the ticket is not AP-10 the decision.

| Phase | Content | Status | Tickets |
|---|---|---|---|
| 0 | prove the premise: policies survive the entity round-trip, a decorator is possible | shipped here; the PDP's instance-level vocabulary is external ([POLICY_EXAMPLES.md](./doc/access-policies/POLICY_EXAMPLES.md#vocabulary)) | AP-01, AP-02 |
| 1 | `access-policy` module, `Subject` from the bearer token, PDP client, decision cache | shipped | AP-03, AP-04, AP-05, AP-06 |
| 2 | decorator on `get`, `observe` mode, no local bypass, writes gated by the read | shipped | AP-07, AP-08, AP-09, AP-23, AP-10 |
| 3 | lists with refill and `total-count`, composition walk, catalog and category policies | shipped | AP-11, AP-12, AP-13, AP-14 |
| 4 | contract check on order and quote, `FORBIDDEN` reason, hidden references | shipped | AP-15, AP-16, AP-17 |
| 5 | audit log, cursor memo | shipped | AP-18, AP-19 |
| 6 | predicate push-down, infrastructure callers permitted by policy | **not shipped** | AP-20, AP-21 |

What phase 6 not shipping means:

* **No predicate push-down (AP-20).** No policy is translated into a storage query. A list reads storage entities
  and asks the PDP entity by entity, refilling the page within `max-scan` (default `2000`). A page that cannot be
  filled within it answers `400`; a deep page into a mostly hidden collection hits that. `total-count: exact`
  decides the whole matching set on every page and degrades to `omit` past `max-scan`, so it costs scans and PDP
  calls that `omit` does not.
* **No infrastructure-caller support (AP-21).** Nothing in this project recognises `contract-management`, the EDC
  connector, `consent-facade` or a UI backend. The operator must give each of them a token the PAP permits for the
  governed entities it reads (or write policies that permit anonymous reads of them). There is no dedicated test that
  a permitted infrastructure token reads a restricted entity.

## Behaviour when enabled

* **A denied read answers `404`**, the standard not-found body, indistinguishable from a missing id: `GET` by id,
  `PATCH` and `DELETE` (both read first, so a caller who cannot read an entity cannot change it). A list omits
  denied items and still returns a full page; `X-Total-Count`, `Link` and `206` describe only what the caller may see.
* **A reference to a hidden entity answers `400`** on create and update, like an unknown id.
* **A denied contract check answers `403`** (`FORBIDDEN`) on product order and quote create and patch. The message
  names the offering.
* **PDP failures** follow `fail-open` (default `false`) and `mode`: under `enforce` a single `get` hides the entity,
  a list and the contract check answer `503` with `Retry-After`, and a write referencing a governed entity answers
  `400`. Limits (`max-scan`, `max-references`, `max-contract-offerings`) answer `400`, a full
  `max-concurrent-lists` or `max-concurrent-lists-per-subject` answers `503`.
* **`mode: observe`** asks the PDP as `enforce` does for reads by id and for the contract check, but for a list only
  over the one page storage returns: no refill, no `exact` count scan, no cursor memo. It filters and refuses
  nothing; every would-be drop is logged once at `INFO`. Start here, but do not size PDP load or `max-scan` from an
  observe run: `enforce` asks more.
* **Audit log** (`audit.enabled`, off by default): each decision is handed to an `AccessAuditSink` on one worker;
  the default sink logs one `INFO` line per record. `audit.list-detail` chooses the per-entity records of a list.
* **Cursor memo** (`cursor-memo.enabled`, on by default): a sequential next page resumes from a memoised storage
  offset with a fresh `max-scan`, instead of re-deciding the prefix.
* Three caches must be declared: `decisions`, `cursor-memo` and `policy-compositions`. Every module's
  `application-{in-memory,redis}.yaml` does. On Orion-LD or Scorpio, `general.countHeader` must name the count header
  the broker sends.

## Deployment obligation

**Tokens are a deployment obligation.** A request without a valid bearer token is not rejected; it is decided as
*anonymous*. A policy that permits anonymous reads opens that data to every unauthenticated caller. Every caller that
does not forward the user's token (UI backends, `contract-management`, the EDC connector, `consent-facade`) is
decided as anonymous too: under `enforce` it gets `404` for restricted entities, and order activation and catalog
building break, unless the PAP permits its token or anonymous. This project can name the obligation but not enforce
it. Tokens must be forwarded, and the API must not be published so that dropping the `Authorization` header gains
anything a policy did not grant to anonymous.

Also not protected: reads outside an HTTP request (event handlers, the outbox, migrators) pass unfiltered;
notifications to hub and NGSI-LD subscribers are not filtered; who may write a catalog or category, and so pass its
policy to what it lists, is not decided here. Restrict `/hub`, `/catalog` and `/category` writes in front of the API.
The full list is in [access-policy/README.md § What it does not protect](./access-policy/README.md#what-it-does-not-protect).

## Upgrading / breaking changes

### Removed configuration keys

[AccessPolicyConfigurationGuard](./access-policy/src/main/java/org/fiware/tmforum/accesspolicy/AccessPolicyConfigurationGuard.java)
fails the boot when any of these is set, to any value and also with the feature off, so a leftover cannot be
silently ignored. Delete them:

| Key | Why it is gone |
|---|---|
| `access-policy.owner-exempt` | an owner exemption is a rule in the policy ([decision record AP-6](./doc/access-policies/DECISIONS.md#ap-6--optional-default-allow-and-every-decision-the-paps)) |
| `access-policy.anonymous-decision` | an anonymous caller is decided by the PDP like any other |
| `access-policy.bypass-unauthenticated` | no caller is exempted locally ([ARCHITECTURE.md § Bypass](./doc/access-policies/ARCHITECTURE.md#bypass-no-caller-is-exempted-locally)) |
| `access-policy.bypass-roles` | as above |
| `access-policy.bypass-subjects` | as above |
| `access-policy.derive-catalog-visibility` | a catalog's visibility follows its own `accessPolicy` only (AP-14) |

### Only when enabled

Bullets marked *enforce* do not apply in `observe`, which only logs them; an operator starting observe-first meets
them at the switch.

* An inline offering on an order or quote (`product.productOffering`) is reference-validated: an unknown one answers
  `400`, where it used to be created, and in *enforce* so does a hidden one.
* *enforce*: a reference whose id names a governed type is validated as local under any `href`, a
  `references.external-hosts` one included. Another deployment's governed entity is no longer accepted unvalidated.
  `observe` logs `Observe mode skips the external reference …` and leaves it unvalidated.
* *enforce*, with `fail-open: false`: an order or quote whose contract check gets no `catalog` verdict from
  `ContractPolicyCheck` answers `503`, so no offering skips its contract policy while the PDP is unavailable.
* *enforce*: an offering the caller cannot see answers `400` on an order or quote (hidden reference), not `403`.

### Always on

* `TmForumExceptionReason` has a new `FORBIDDEN` value, rendered `403` by `TmForumExceptionHandler`;
  before it, a forbidden outcome had no reason and rendered `500`.
* `DELETE` reads the entity first, as `PATCH` already did: one extra `get` per delete, a `DELETE` of a missing id
  answers `404` before any write, and an entity that cannot be mapped on read can no longer be deleted through the
  API ([decision record AP-8](./doc/access-policies/DECISIONS.md#ap-8--a-write-is-gated-by-the-read-before-it)).
* `Catalog` moved from `product-catalog` to `product-shared-models` and kept its package
  `org.fiware.tmforum.productcatalog.domain`. Code depending on `product-catalog` for it must depend on
  `product-shared-models`
  ([decision record AP-10](./doc/access-policies/DECISIONS.md#ap-10--carriers-and-resource-views-live-in-the-shared-models-modules)).
* `agreement`, `party-role`, `usage-management`, `document-management` and `customer-bill-management` ship
  `resource-shared-models` (and `customer-bill-management` also `service-shared-models`); document-management,
  service-catalog, service-inventory and service-order-management ship `product-shared-models`.

## See also

* [Catalog and category policies](./release-notes/RELEASE_NOTES_CATALOG_CATEGORY_POLICIES.md)
* [Contract policies on ordering and quoting](./release-notes/RELEASE_NOTES_CONTRACT_POLICIES.md)
* [References to entities the caller may not see](./release-notes/RELEASE_NOTES_REFERENCE_VISIBILITY.md)
