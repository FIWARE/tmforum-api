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
* While the PDP is unavailable, a reference to a governed entity answers `400`, not `503`.
* The `tmforum.references` metric counts a hidden reference as `local/unresolved`, and a hidden one
  under an external href as `external/skipped`.
* On document-management, service-catalog, service-inventory and service-order-management, an
  `entitySpecRelationship` naming a `ProductSpecification` is always rejected in `enforce`, even when
  the caller may read it. No setting changes this.

## New settings

| Setting | Default | Meaning |
|---|---|---|
| `access-policy.max-references` | `1000` | the most distinct ids one reference list of a request may name; more answer `400` before anything is read, in `observe` too. Must be positive |

## Before enabling

* If you set `references.external-hosts`, read the external-href bypass in
  [ARCHITECTURE.md § Writes: ordering and quoting](../doc/access-policies/ARCHITECTURE.md#writes-ordering-and-quoting):
  an offering named under an href on such a host is not contract-checked when the caller cannot see
  it, or when the PDP is unavailable.
* Run `mode: observe` first. The `INFO` lines `Observe mode admits …` show the references `enforce`
  would reject.
* document-management now ships `application-in-memory.yaml` and `application-redis.yaml` with the
  `decisions` and `policy-compositions` caches, which the feature needs to start. A deployment that
  overrides these files must declare both caches.
