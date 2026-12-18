# Release Notes: access policies (PR #217)

> Proposal for the release notes of [PR #217](https://github.com/FIWARE/tmforum-api/pull/217).
> The repository keeps one file per topic under [release-notes/](release-notes/); this file summarises the whole
> pull request and links to those. Say where you want it and it can be moved or folded in.

## Overview

The pull request adds **optional, per-entity access control** to the TMForum APIs. With
`access-policy.enabled: true`, every read of a governed entity (`ProductOffering`, `ProductSpecification`,
`ServiceSpecification`, `Catalog`, `Category`) made for an HTTP caller is decided by an external Policy Decision
Point, typically the ODRL-PAP. The policy is not registered at the PDP: it travels with the entity as a top-level
`accessPolicy`, an ODRL document under a `@schemaLocation` extension, and the PDP decides over it together with the
policies of what the entity is composed of and of the catalogs and categories that list it. Ordering and quoting an
offering is decided the same way, at action `use`.

The feature is **off by default and inert when off**: with `access-policy.enabled` unset or `false` none of its
beans exist, so nothing is decided, cached, logged or audited. A deployment that does not enable it sees only the
changes under [Always on](#always-on).

The code is the new [access-policy](access-policy) module; [access-policy/README.md](access-policy/README.md)
explains the configuration, and [doc/access-policies](doc/access-policies/README.md) the design, the decisions and
the policy vocabulary.

## What ships

| Topic | Notes |
|---|---|
| The feature as a whole, its limits and its deployment obligations | [Per-entity access policies](release-notes/RELEASE_NOTES_ACCESS_POLICIES.md) |
| One ODRL policy per entity, opaque to this project, keyed by digest | [One plain access policy per entity](release-notes/RELEASE_NOTES_PLAIN_ACCESS_POLICY.md) |
| A catalog's or category's policy passing down to what it lists | [Catalog and category policies](release-notes/RELEASE_NOTES_CATALOG_CATEGORY_POLICIES.md) |
| References to entities the caller may not read | [Reference visibility](release-notes/RELEASE_NOTES_REFERENCE_VISIBILITY.md) |
| Ordering and quoting, now decided at action `use` | [Contract policies](release-notes/RELEASE_NOTES_CONTRACT_POLICIES.md) (superseded by the plain policy) |
| TMF730 resource sub-types through `/resource` and `/resourceSpecification` | [Resource sub-entities](release-notes/RELEASE_NOTES_SUB_ENTITIES.md) |

## Enabling it

```yaml
access-policy:
  enabled: true
  mode: observe                  # decide and log, refuse nothing
  pdp:
    url: http://odrl-pap:8080
  jwt:
    jwks-uri: https://verifier.example.org/.well-known/jwks
    issuer: https://verifier.example.org
    audience: tmforum-api
```

Start in `observe`: it asks the PDP as `enforce` does for reads by id and for the order and quote check, filters
nothing and logs every would-be drop once at `INFO`. Do not size PDP load or `max-scan` from an observe run,
though - a list in `enforce` asks more, because it refills the page.

Three caches must be declared - `decisions`, `cursor-memo` and `policy-compositions`. Every module's
`application-{in-memory,redis}.yaml` already does. On Orion-LD or Scorpio, `general.countHeader` must name the count
header the broker sends.

### What a caller sees when enabled

* A denied read answers **`404`**, indistinguishable from a missing id. `PATCH` and `DELETE` read first, so a caller
  who cannot read an entity cannot change it.
* A list omits denied items and still returns a full page; `X-Total-Count`, `Link` and `206` describe only what the
  caller may see.
* A reference to a hidden entity answers **`400`**, like an unknown id.
* A denied order or quote answers **`403`**, naming the offering.
* PDP failures follow `fail-open` (default `false`): under `enforce` a `get` hides the entity, a list and the
  order check answer `503` with `Retry-After`.

## Upgrading

### Configuration that fails the boot

Six keys were removed, and `AccessPolicyConfigurationGuard` **fails the start** when any of them is set - to any
value, and also with the feature off, so a leftover cannot be silently ignored. Delete
`access-policy.owner-exempt`, `.anonymous-decision`, `.bypass-unauthenticated`, `.bypass-roles`, `.bypass-subjects`
and `.derive-catalog-visibility`. The reason for each is in
[the detailed notes](release-notes/RELEASE_NOTES_ACCESS_POLICIES.md#removed-configuration-keys).

### Always on

These apply with the feature off as well:

* `TmForumExceptionReason` has a new `FORBIDDEN` value, rendered `403`. Before it, a forbidden outcome rendered
  `500`.
* `DELETE` reads the entity first, as `PATCH` already did: one extra `get` per delete, and a `DELETE` of a missing
  id answers `404` before any write.
* `Catalog` moved from `product-catalog` to `product-shared-models`, keeping its package
  `org.fiware.tmforum.productcatalog.domain`. Code that depended on `product-catalog` for it must now depend on
  `product-shared-models`.
* Several modules ship `resource-shared-models` or `product-shared-models` that did not before.

### Tokens are a deployment obligation

A request without a valid bearer token is **not rejected** - it is decided as *anonymous*. Every caller that does
not forward the user's token is anonymous too, including UI backends and infrastructure components, and under
`enforce` it gets `404` for restricted entities. This project can name the obligation but not enforce it: tokens
must be forwarded, and the API must not be published so that dropping the `Authorization` header gains anything a
policy did not grant to anonymous. Reads outside an HTTP request - event handlers, the outbox, migrators - pass
unfiltered, and notifications are not filtered. The full list is in
[access-policy/README.md § What it does not protect](access-policy/README.md#what-it-does-not-protect).

## Also in this pull request

* **`ngsi-ld-java-mapping` 1.6.33 → 1.6.34.** A `SubscriptionVO` could be written to a serializing cache but never
  read back from one: `PositionDefinitionVO` and `PositionArrayDefinitionVO` have the same signature and Jackson
  could not deduce between them. On a broker deployment with the Redis cache, every cache hit therefore failed
  `POST /callback`, so NGSI-LD notifications after the first for a subscription were answered `500` and lost until
  the entry expired. 1.6.34 registers its own deserializers for the geo coordinates and both mappers that matter
  carry them, so the subscription cache works again.
* **`nimbus-jose-jwt` 10.10** is new, for validating the bearer token against the issuer's JWKS.
* **CI resilience.** A run of the test workflow starts about a hundred jobs, each resolving the full dependency tree
  from Maven Central at the same moment, and Central answered a share of them with `429` or with a bogus "absent" -
  killing jobs before they compiled anything. One job now fills the maven repository and the rest restore it from
  the cache, maven is retried when (and only when) it died resolving artifacts, and the resolver's own retry window
  for `429` was widened.
