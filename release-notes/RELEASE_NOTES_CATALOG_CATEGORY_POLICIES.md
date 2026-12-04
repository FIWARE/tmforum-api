# Release Notes: catalog and category access policies

## Overview

With `access-policy.enabled: true`, a `Catalog` or `Category` can carry its own `accessPolicy`, a
top-level `@schemaLocation` extension. Its policy passes down to every category and offering it
lists, whichever side holds the link. Design and examples:
[doc/access-policies/ARCHITECTURE.md](../doc/access-policies/ARCHITECTURE.md#how-inherited-policies-are-found)
and [POLICY_EXAMPLES.md](../doc/access-policies/POLICY_EXAMPLES.md).

## Breaking configuration changes

* **`access-policy.derive-catalog-visibility` is removed.** Setting it, to any value and even with
  `access-policy.enabled: false`, now fails the startup. Delete the key; a catalog's visibility follows its own `accessPolicy` only.
* **On Orion-LD or Scorpio, `general.countHeader` is required** while access policies are on
  (`AccessPolicyCountHeaderGuard` fails the startup without it). Every module ships
  `NGSILD-Results-Count`; keep it, and make sure the broker returns that header.

## New settings

| Setting | Default | Meaning |
|---|---|---|
| `access-policy.max-container-scan` | `5000` | the most catalogs and categories the container index may scan; more deny every contained entity |
| `access-policy.index-load-timeout` | `60s` | how long one container index load may take |

Keep `micronaut.caches.policy-compositions.maximumSize` (in-memory profiles, `10000`) well above
`max-container-scan`.

## Behaviour to know before upgrading

* This project does not authorize writes. Anyone who can write a catalog or category can hide what
  it lists, and can force every process to rebuild the container index. Enabling access policies
  without restricting `/catalog` and `/category` writes at the gateway is not supported. Under
  `default-decision: deny`, a policy inherited only over links the container holds narrows but
  never widens the default, so a container cannot expose an offering that has no policy of its own.
* On Orion-LD or Scorpio, every enforced list now reads each listed offering, specification,
  catalog or category once by id, so its policies and categories cannot be lost to a list response
  that drops multi-element properties. A cold list therefore costs up to `max-scan` extra broker
  `GET`s. The result is cached for `decision-ttl`. PostgreSQL skips this read.
* To attach a policy, a catalog or category must name a `@schemaLocation` whose schema admits an
  object `accessPolicy` (example in
  [POLICY_EXAMPLES.md § A catalog restricted to a named partner](../doc/access-policies/POLICY_EXAMPLES.md#a-catalog-restricted-to-a-named-partner)).
  Without one, the request is rejected with `400`.
* A failed or timed-out container index load increments the Micrometer counter
  `tmforum.access-policy.container-index.failures` (tag `cause`: `failed` or `timeout`).
* An unreadable that a container write can cause (a failed or over-limit container index, a
  depth overrun through a container, an `odrl:uid` collision with an inherited policy) denies even
  under `fail-open: true`.
* `EntityChangeListener`s are now also told about creates.
