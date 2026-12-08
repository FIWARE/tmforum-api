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
* In `enforce`, a reference whose id names a governed type (the five above, plus
  `additional-governed-types`) is validated as local under any `href`, a `references.external-hosts`
  one included: a hidden or unknown id there answers the same `400`, a visible one keeps the type and
  version checks, and an order or quote naming it is contract-checked. The cost: a reference to another
  deployment's entity of a governed type, named by its NGSI-LD id under that deployment's href, is no
  longer accepted unvalidated; it must exist here and be readable. Ungoverned types under external
  hrefs are unchanged.
* An order or quote whose contract check gets no `catalog` verdict answers `503`, so no offering skips
  its contract policy while the PDP is unavailable.
* The `tmforum.references` metric counts a hidden reference as `local/unresolved`, under any href.
* document-management, service-catalog, service-inventory and service-order-management now ship
  `product-shared-models`, so an `entitySpecRelationship` naming a `ProductSpecification` is decided
  like any other governed reference.
* More than `max-contract-offerings` distinct offerings in an order or quote body answer `400` before
  any reference is read.
* A `POST` or `PATCH` whose reference lists name more than `access-policy.max-references` ids in total
  (default 1000, governed or not) answers `400` before any reference is read, for example a category
  listing more than 1000 offerings. The `INFO` log line `Refused a request whose reference lookups name
  at least … ids` names the setting. Raise it if your catalogs or categories are that large.

## New settings

| Setting | Default | Meaning |
|---|---|---|
| `access-policy.max-references` | `1000` | the most ids the reference lookups of one request may name, summed over its reference lists (distinct within each); the lookup that passes it answers `400` before it reads, in `observe` too. Must be positive |
| `access-policy.additional-governed-types` | empty | NGSI-LD types a third-party `PolicyCarrier` governs besides the five above. Every module of the deployment must list them; an enabled deployment whose carriers govern an unlisted type fails the boot |

## Before enabling

* Run `mode: observe` first. A reference that `enforce` would reject logs `Observe mode admits a read
  enforce would drop: request <POST|PATCH>, resource …` at `INFO`; a governed one under an external
  href logs `Observe mode skips the external reference …`.
* document-management now ships `application-in-memory.yaml` and `application-redis.yaml` with the
  `decisions` and `policy-compositions` caches, which the feature needs to start. A deployment that
  overrides these files must declare both caches.
