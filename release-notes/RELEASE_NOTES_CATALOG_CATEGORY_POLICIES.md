# Release Notes: catalog and category access policies

## Overview

With `access-policy.enabled: true`, a `Catalog` or `Category` can carry its own `accessPolicy`, a
top-level `@schemaLocation` extension. Its policy passes down to every category and offering it
lists, whichever side holds the link. Design and examples:
[doc/access-policies/ARCHITECTURE.md](../doc/access-policies/ARCHITECTURE.md#how-inherited-policies-are-found)
and [POLICY_EXAMPLES.md](../doc/access-policies/POLICY_EXAMPLES.md).

## Breaking configuration changes

* **`access-policy.derive-catalog-visibility` is removed.** Setting it, to `false` too, now fails
  the startup. Delete the key; a catalog's visibility follows its own `accessPolicy` only.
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

* This project does not authorize writes. Anyone who can write a catalog or category decides over
  the visibility of what it lists, so restrict catalog and category writes at the gateway.
* An unreadable that a container write can cause (a failed or over-limit container index, a
  depth overrun through a container, an `odrl:uid` collision with an inherited policy) denies even
  under `fail-open: true`.
* `EntityChangeListener`s are now also told about creates.
