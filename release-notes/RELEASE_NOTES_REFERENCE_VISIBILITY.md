# Release Notes: references to entities the caller may not see

## Overview

With `access-policy.enabled: true`, a reference (on any `POST` or `PATCH`, in any API) to a product
offering, product specification, catalog, category or service specification that the caller may not
read is rejected with the same `400` as a reference to an id that does not exist. A version pin to
such an entity fails the same way and never reports a version mismatch. With the feature off, nothing
changes. Design:
[DECISIONS.md AP-9](../doc/access-policies/DECISIONS.md#ap-9--hide-references-the-subject-may-not-read).

## Behaviour changes

* An order or quote naming an offering the caller cannot see at `catalog` answers `400`, no longer
  `403`.
* An order or quote naming an unknown inline offering (`product.productOffering`) answers `400`, where
  it used to be created.
* A `PATCH` that revalidates a reference the patcher can no longer see answers `400`.
* While the PDP is unavailable (and `fail-open` is `false`, the default), every `POST` or `PATCH` that
  references a governed entity is rejected with the same `400` as an unknown id. Before, such writes
  succeeded, and orders and quotes answered `503`. The `WARN` log of the failing PDP call names the
  policy. A `503` is not answered, because it would tell an existing entity from an unknown one. With
  `fail-open: true` these references are accepted.
* An order or quote naming an offering under an external `href` answers `503` while the PDP is
  unavailable, so its contract policy is never skipped.
* The `tmforum.references` metric counts a hidden reference as `local/unresolved`, and a hidden one
  under an external href as `external/skipped`.
* document-management, service-catalog, service-inventory and service-order-management now ship
  `product-shared-models`, so an `entitySpecRelationship` naming a `ProductSpecification` is decided
  like any other governed reference.
* More than `max-contract-offerings` distinct offerings in an order or quote body answer `400` before
  any reference is read.

## New settings

| Setting | Default | Meaning |
|---|---|---|
| `access-policy.max-references` | `1000` | the most ids the reference lookups of one request may name, summed over its reference lists (distinct within each); the lookup that passes it answers `400` before it reads, in `observe` too. Must be positive |

## Before enabling

* If you set `references.external-hosts`, read the external-href bypass in
  [ARCHITECTURE.md § Writes: ordering and quoting](../doc/access-policies/ARCHITECTURE.md#writes-ordering-and-quoting):
  an offering named under an href on such a host is not contract-checked when the caller cannot see
  it.
* Run `mode: observe` first. The `INFO` lines `Observe mode admits …` show the references `enforce`
  would reject.
* document-management now ships `application-in-memory.yaml` and `application-redis.yaml` with the
  `decisions` and `policy-compositions` caches, which the feature needs to start. A deployment that
  overrides these files must declare both caches.
