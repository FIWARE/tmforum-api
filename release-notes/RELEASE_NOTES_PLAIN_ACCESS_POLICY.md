# Release Notes: one plain access policy per entity

## Overview

* Every governed entity (`ProductOffering`, `ProductSpecification`, `ServiceSpecification`, `Catalog`,
  `Category`) carries at most one ODRL policy as a top-level `accessPolicy`, a schema extension under a
  `@schemaLocation` that is, or `allOf`s,
  [`tmf-access-policy.json`](../extension-schemas/tmf-access-policy.json).
* The policy is opaque to this project: it is forwarded to the PDP whole and keyed by the SHA-256 digest of
  its canonical JSON. Its `odrl:uid` (or `uid`, `@id`) only labels it in the audit and in a `403`; without
  one, the label is the digest.
* The PDP is asked with action `read` (visible) or `use` (orderable, quotable). `dspace:scope` is no longer
  read, and `scope` is no longer sent unless `access-policy.pdp.request-scopes` maps the action to one.
* At `use`, an order or quote asks the offering's own policy and those of what it is composed of (its
  `ProductSpecification` and that spec's `ServiceSpecification`s). Catalogs and categories are not asked at
  `use`; a container that hides the offering at `read` still refuses the order.
* A term's `accessPolicy` and the `authorizationPolicy` characteristic are still read, at `read` only, while
  `access-policy.legacy-bindings` is `true` (the default, deprecated, warned at boot).
* New keys: `access-policy.legacy-bindings`, `access-policy.default-decision-use` (fail safe at `use` during
  the upgrade), `access-policy.pdp.request-scopes`, `access-policy.pdp.matches-action` (default `true`: only
  the `use`-applicable rules are checked for resource constraints) and `access-policy.resource-constraints.*`.
  `matches-action` is obsolete since [the `use` check decides on the offering](RELEASE_NOTES_USE_DECIDED_ON_OFFERING.md).
* `data-migrator`: `migrate-access-policies` moves a single legacy body to the top level and flags every entity
  whose visibility or orderability changes.

Design: [DECISIONS.md AP-11](../doc/access-policies/DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension).

## Breaking changes

* A term's `contractPolicy` is no longer read. An offering whose orders it gated falls back to the default
  decision at `use` until it has a top-level policy granting `use`.
* The audit key `scope` (`catalog`/`contract.negotiation`) is now `action` (`read`/`use`), in the records, the
  list summary and the logging sink's structured fields.
* A body without a `read`-applicable permission hides its entity under the PDP's default deny, legacy bindings
  included; a body the previous release refused as unreadable is now forwarded and may permit.
* The PDP must match on action: with the default `access-policy.pdp.matches-action: true`, a UC-7 owner clause
  or an `odrl:target` (e.g. a `dspace:scope` refinement) on a `read` rule no longer blocks orders, because the
  order and quote check looks only at the `use`-applicable rules. A PDP that ignores action would let a caller
  satisfy such a `read` rule with its own order; for one, set the switch to `false`. An order or quote is then
  refused, without asking the PDP, for a policy any of whose rules may constrain the resource, `read` rules
  included. `migrate-access-policies` flags bodies the check refuses as `refused-at-use`, following the switch.
  Superseded: the `use` check now sends the offering and refuses nothing up front, and both the switch and the
  flag are gone ([RELEASE_NOTES_USE_DECIDED_ON_OFFERING.md](RELEASE_NOTES_USE_DECIDED_ON_OFFERING.md)).
* The `403` texts of an order or quote say "may not be ordered" and name the access policy's label instead of
  "may not be contracted" and the contract policy's uid.
* Every deployment must serve `tmf-access-policy.json` (or a schema that `allOf`s it) at a URL the API reaches;
  an unreachable `@schemaLocation` answers `400`.

## Before deploying

Follow [Upgrading to one plain access policy](../doc/access-policies/README.md#upgrading-to-one-plain-access-policy):
run `migrate-access-policies --dry-run` against the current storage, act on its flags, and update audit queries
on `scope`.
