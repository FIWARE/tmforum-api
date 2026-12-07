# Release Notes: contract policies on ordering and quoting

## Overview

With `access-policy.enabled: true`, `POST` of `/productOrder` and `/quote` asks the PDP, at scope
`contract.negotiation` and action `use`, about the contract policy of every product offering the items
reference (`productOffering`, or inline as `product.productOffering`, nested items included). `PATCH`
asks only about offerings the patch adds to the stored order or quote. The check runs even when the
caller cannot see the offering at `catalog`. Reads are unchanged. With the feature off, nothing
changes. Design: [ARCHITECTURE.md § Writes: ordering and quoting](../doc/access-policies/ARCHITECTURE.md#writes-ordering-and-quoting).

## New responses

* `403 FORBIDDEN`: a contract policy denied, a contract policy is not subject-only (see below), or
  `default-decision: deny` applied to an offering without a contract policy. The message names the
  offering and, when a policy denied, its uid. Nothing is written.
* `503` with `Retry-After`: the PDP gave no verdict in `enforce` mode and `fail-open` is `false`.
  Nothing is written.
* `mode: observe` logs `Observe mode admits a write enforce would refuse: …` at `INFO` and lets the
  write through.

## Writing contract policies

On this path the PDP's `resource` is the order or quote being written, not the offering, and its
body is whatever the caller sent. Decide on the subject only (`vc:*`, `dspace:membershipType`). A
contract policy that reads `odrl:target`, `tmf:resource`, `tmf:resourceId`, `tmf:relatedParty`, an
item field or any operand the API cannot prove subject-side is denied without a PDP call, also under
`fail-open: true`, and a `WARN` names its uid. See
[POLICY_EXAMPLES.md § What the PDP receives](../doc/access-policies/POLICY_EXAMPLES.md#what-the-pdp-receives).

## Known gaps

* The `403` confirms that a hidden offering exists, as reference validation's `400` already does.
  AP-17 closes both.
* An item that reaches an offering only through another reference (a `productOfferingPrice`, a
  `quoteItem`, a `productOfferingQualificationItem`, a `productSpecification`) and names no
  `productOffering` is not contract-checked.
