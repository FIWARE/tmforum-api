# Release Notes: contract policies on ordering and quoting

## Overview

With `access-policy.enabled: true`, `POST` of `/productOrder` and `/quote` asks the PDP, at scope
`contract.negotiation` and action `use`, about the contract policy of every product offering the items
reference (`productOffering`, or inline as `product.productOffering`, nested items included). `PATCH`
asks only about offerings the patch adds to the stored order or quote, or about all of them when the
patch changes `relatedParty`. The decision is for the caller (the token's subject), not for the
party the order names as customer. An offering the caller cannot see at `catalog` is not
contract-checked: reference validation treats it as unknown (`400`), see
[DECISIONS.md AP-9](../doc/access-policies/DECISIONS.md#ap-9--hide-references-the-subject-may-not-read).
Reads are unchanged. With the feature off, nothing
changes. Design: [ARCHITECTURE.md § Writes: ordering and quoting](../doc/access-policies/ARCHITECTURE.md#writes-ordering-and-quoting).

## New responses

* `403 FORBIDDEN`, nothing is written. The message names the offering and the next step:
  * a contract policy denied: `contract policy <uid> denies it. Present a credential that this
    policy accepts, or ask the offering's provider which one it requires.`
  * a contract policy is not subject-only (see below) or unreadable: `its contract policy <uid>
    cannot be evaluated. Contact the offering's provider.`; without a readable uid: `one of its
    policies cannot be evaluated. Contact the offering's provider.`
  * the order or quote could not be rendered for the PDP (a server defect): `the order or quote
    could not be checked against its contract policy. Contact the operator of this API.`
  * `default-decision: deny` applied to an offering without a contract policy: `no contract policy
    permits it. Contact the offering's provider.`
* `503` with `Retry-After`: the PDP gave no verdict in `enforce` mode and `fail-open` is `false`.
  Nothing is written.
* `400`: the write references more distinct offerings than `access-policy.max-contract-offerings`
  (default `100`), in `observe` too. Nothing is read or written.
* `mode: observe` logs `Observe mode admits a write enforce would refuse: …` at `INFO` and lets the
  write through.
* At startup, with the feature enabled, a `WARN` when `access-policy.jwt.audience` is unset or
  `access-policy.jwt.jwks-uri` is not `https`. Both tokens now decide contract checks as well as reads.

## Before enabling

Contract policies already stored on offerings may now refuse every order and quote: an ODRL `Offer`
with an `odrl:target`, or a policy using `tmf:relatedParty` as an owner exemption, was ignored on
this path and now answers `403`, also under `fail-open: true`. Run with `access-policy.mode: observe`
first. Every contract policy the API will refuse logs a `WARN` `Contract policy <uid> of <offering>
is refused: its verdict may depend on the order or quote…`. Every write that `enforce` would refuse
logs `Observe mode admits a write enforce would refuse: …` at `INFO`. Rewrite the policies named in
the `WARN` lines so that they constrain only the subject (`vc:*`, `dspace:membershipType`), then
switch to `enforce`.

## Writing contract policies

On this path the PDP's `resource` is the order or quote being written, not the offering, and its
body is whatever the caller sent. Decide on the subject only (`vc:*`, `dspace:membershipType`). A
contract policy that reads `odrl:target`, `tmf:resource`, `tmf:resourceId`, `tmf:relatedParty`, an
item field or any operand the API cannot prove subject-side is denied without a PDP call, also under
`fail-open: true`, and a `WARN` names its uid. See
[POLICY_EXAMPLES.md § What the PDP receives](../doc/access-policies/POLICY_EXAMPLES.md#what-the-pdp-receives).

## Known gaps

* The `403` names the offering's contract policy uid. It is only answered for an offering the caller
  can see at `catalog`, so it confirms nothing a `GET` would not.
* If `references.external-hosts` is set, a caller can order or quote an offering it cannot see at
  `catalog` by naming it under an `href` on such a host. The order is created and the offering's
  contract policy is not checked. While the PDP is unavailable such a write answers `503`, so a
  visible offering is never written unchecked. Leave `references.external-hosts` empty while access
  policies are enforced if that is not acceptable. See
  [ARCHITECTURE.md § Writes: ordering and quoting](../doc/access-policies/ARCHITECTURE.md#writes-ordering-and-quoting).
* An item that reaches an offering only through another reference (a `productOfferingPrice`, a
  `quoteItem`, a `productOfferingQualificationItem`, a `productSpecification`, an existing
  `product.id`) and names no `productOffering` is not contract-checked. The `403` therefore only
  holds if fulfilment does not resolve such an item to an offering without a check of its own.
* The customer `relatedParty` of an order or quote is not bound to the caller: a permitted caller
  can order on behalf of another party.
* Orders and quotes have no write authorization. A `PATCH` re-decides stored offerings only when it
  changes the top-level `relatedParty`; a change of `billingAccount` (order or item) or of an item's
  `relatedParty` is not re-decided.
* A `PATCH` that changes `relatedParty` (for example a provider adding itself as `seller`) or adds an
  item naming an offering is decided for the patching subject. A provider that its own contract
  policy does not permit gets `403` for such a patch.
