# Release Notes: the `use` check decides on the offering

## Overview

* At `use` (creating or updating a `ProductOrder` or `Quote`), the PDP resource is now the governing
  `ProductOffering`, rendered as the `read` gate renders it (`type` `product-offering`, the offering's `id`,
  `entity` as `GET` returns it). The order or quote the caller writes no longer reaches the PDP; the audit record
  and the log lines still name it as the written resource (`writtenType`, `writtenId`).
* The check no longer refuses a policy up front because a rule might constrain the resource. Every policy is
  sent to the PDP whole, so a `use` rule on a credential claim, e.g.
  `ovc:leftOperand: "$.credentialSubject.country"`, is now decided instead of vetoing the whole policy.
* An unreadable policy, or an offering that cannot be rendered, still fails closed and refuses the write.

Design: [DECISIONS.md AP-12](../doc/access-policies/DECISIONS.md#ap-12--at-use-the-pdp-judges-the-offering-not-the-order).

## Breaking changes

* A rule on an order or quote field (its `relatedParty`, items or prices) never matches at `use`, as the
  offering has no such field. A `tmf:relatedParty` owner clause or an `odrl:target` is judged against the
  provider's offering, as at `read`, so a caller can no longer satisfy it by what it writes.
* `access-policy.pdp.matches-action` is ignored. A deployment that still sets it boots and logs a `WARN`; remove
  the key. The PDP must still match on action, so that a `read` rule does not grant `use`.
* `access-policy.resource-constraints.*` now only decides whether the resource digest enters the decision cache
  key; it no longer refuses anything.
* `data-migrator`: `migrate-access-policies` no longer reports `refused-at-use`, and its dry run exits `3` only
  for `contract-policy-dropped`, `governs-orders` or `unorderable`.

## Before deploying

Review `use` permissions that constrain the resource: they are now evaluated against the offering instead of
being refused, and a rule written for the order's fields stops matching. Remove
`access-policy.pdp.matches-action` from the configuration.
