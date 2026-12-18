# Access policies on the TMForum APIs

An **optional** filter in `tmforum-api` that decides, per entity, whether the calling subject may see
or order it. The rule is an ODRL policy the entity itself carries; the decision is made by an
external Policy Decision Point. This project resolves the policy from the entity, asks, and applies
the answer — it evaluates nothing itself. With `access-policy.enabled` unset, none of its beans
exist and the APIs behave exactly as they did before.

- [What you can express](#what-you-can-express)
- [What a caller sees](#what-a-caller-sees)
- [A worked example](#a-worked-example)
- [What the PAP can evaluate today](#what-the-pap-can-evaluate-today)
- [Running it](#running-it)
- [Upgrading to one plain access policy](#upgrading-to-one-plain-access-policy)
- [How it works](#how-it-works)

## What you can express

Without this filter, every caller that reaches these APIs sees and can order the whole catalog.
Visibility can be restricted in a gateway, but only per endpoint, never per offering — and a
gateway that drops items from a page leaves the page counts and `Link` headers describing a
collection the caller cannot see. The policies are usually already there: a provider in a FIWARE
data space attaches ODRL to its offerings, but without this filter only the EDC-based connector
serving the Dataspace Protocol catalog acts on them, so a consumer calling these APIs — or a
marketplace UI built on them — reaches everything.

With the feature on, a provider writes one ODRL policy on the entity and gets:

| What you want | What you write | Works today |
|---|---|---|
| An offering only the provider's named partners may see and order | one permission, action `json:use`, constraining `$.identity` ([example](#2-publish-the-offering-with-its-policy)) | yes |
| An offering any authenticated caller may see but only partners may order | the same, with an `odrl:or` over `$.action` and `$.identity` ([example](#what-the-pap-can-evaluate-today)) | yes |
| A private catalog for a named partner, covering everything listed in it | the same policy on the `Catalog`; the composition walk applies it to what it lists ([UC-3](./USE_CASES.md#uc-3--a-private-catalog-for-a-named-partner)) | yes |
| A restriction that follows a shared service specification into every offering built on it | the same policy on the `ServiceSpecification` ([UC-6](./USE_CASES.md#uc-6--a-restriction-inherited-from-a-shared-service-specification)) | yes |
| A decision on any field of the entity itself, such as its lifecycle status | a constraint on `json:payloadValue` with `$.resource.entity.…` | yes, at `read` |
| An offering restricted to participants established in DE, AT or CH | a constraint on a credential claim ([proposed form](./POLICY_EXAMPLES.md#an-entity-restricted-by-a-subject-attribute)) | **not yet** — needs PAP vocabulary that does not exist ([below](#what-the-pap-can-evaluate-today)) |
| The provider keeps reading its own restricted entity | a rule on `tmf:relatedParty` ([proposed form](./POLICY_EXAMPLES.md#the-owner-keeps-reading-its-own-entity)) | **not yet**, same reason; name the provider's DID in `$.identity` instead |
| Nothing — the entity stays public | no policy; `default-decision` applies | yes |

Five properties are worth knowing before you design around it:

* **Switching it on hides nothing by itself.** An entity without a policy falls to `default-decision`,
  which is `allow`: it stays readable by everyone until someone writes a policy for it. Enabling the
  feature is therefore safe for a running deployment, and it is not a lock-down. `default-decision: deny`
  turns the absence of a policy into a denial instead.
* **The policy travels with the entity.** Nothing is registered at the PDP and there is no second
  store to keep in sync. Writing the entity is writing the policy.
* **One policy, one answer on every path.** Listing, reading by id, and naming the entity in a write
  all reach the same decision, because it is made at the storage port rather than per endpoint.
* **Pages stay full and counts stay honest.** A filtered list refills the page and recomputes
  `X-Total-Count`, the `Link` relations and the `206` status over what the caller may see.
* **The policy language is ODRL and the evaluator is yours.** This project never interprets a rule,
  so what you can express is what your PDP understands, not what this project implements. That cuts
  both ways: the reference PAP's vocabulary is narrower than ODRL's, and the third column above is
  what it can decide today ([What the PAP can evaluate today](#what-the-pap-can-evaluate-today)).

Governed today: `ProductOffering`, `ProductSpecification`, `ServiceSpecification`, `Catalog` and
`Category`. Orders, quotes, agreements and inventory are not governed by an offering's policy — see
[What it does not protect](../../access-policy/README.md#what-it-does-not-protect).

## What a caller sees

| Situation | Answer |
|---|---|
| Read permitted | unchanged; identical to the feature being off |
| `GET /{resource}/{id}`, read denied | `404`, body and headers indistinguishable from a genuine miss ([why not `403`](./DECISIONS.md#ap-5--a-denied-read-answers-404-a-denied-order-answers-403)) |
| `GET /{resource}`, read denied | the entity is absent, and the page is still full: `limit=20` returns 20 visible entities while any remain |
| The id is referenced in a `POST` or `PATCH` | `400`, the same answer as an unknown id, under any `href` ([AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read)) |
| `POST`/`PATCH` of a `ProductOrder` or `Quote`, `use` denied | `403` naming the offering and the denying policy; nothing is written |
| A page that cannot be filled within `max-scan` | `400` |
| Too many lists in flight (`max-concurrent-lists`) | `503` with `Retry-After` |
| The PDP is unreachable and `fail-open` is `false` | a `get` answers `404`; a list and an order answer `503` with `Retry-After`; every write referencing a governed entity answers `400` until the PDP is back |

## A worked example

[UC-1](./USE_CASES.md#uc-1--an-entity-restricted-by-a-subject-attribute) in the shape the reference
PAP evaluates today: *the provider publishes an offering that only its named partners may see and
order.* Consumer A presents a token the API resolves to `did:web:a.example.org`, which the policy
names; consumer B presents one for `did:web:b.example.org`, which it does not.

### 1. Turn it on

```yaml
access-policy:
  enabled: true
  mode: observe                  # start here; see step 5
  pdp:
    url: http://odrl-pap:8080
  jwt:
    jwks-uri: https://verifier.example.org/.well-known/jwks
    issuer: https://verifier.example.org
    audience: tmforum-api
```

The three caches the feature needs, and the broker's count header, are in
[access-policy/README.md § Enabling it](../../access-policy/README.md#enabling-it); the boot fails
without them.

### 2. Publish the offering with its policy

`accessPolicy` is a schema extension, so the entity must name a `@schemaLocation` whose schema
admits it ([Hosting the schema](#hosting-the-schema)). Without one the write answers `400`.

The policy below is the one the reference PAP evaluates today; [What the PAP can evaluate
today](#what-the-pap-can-evaluate-today) explains each part and the traps around it.

```bash
curl -X POST http://tmforum-api:8080/tmf-api/productCatalogManagement/v4/productOffering \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $PROVIDER_TOKEN" \
  -d '{
    "name": "M&P K8S Cluster (partners only)",
    "@schemaLocation": "https://schemas.example.org/tmf-access-policy.json",
    "accessPolicy": {
      "@context": {
        "odrl": "http://www.w3.org/ns/odrl/2/",
        "json": "https://odrl-pap.io/json#"
      },
      "@type": "odrl:Offer",
      "odrl:uid": "https://mp-operation.org/policy/offering/k8s-partners",
      "odrl:permission": {
        "odrl:assignee": "json:any",
        "odrl:target": {
          "@type": "odrl:AssetCollection",
          "odrl:source": "urn:tmf:any",
          "odrl:refinement": {
            "@type": "odrl:Constraint",
            "json:payloadValue": "$.protocol",
            "odrl:operator": {"@id": "odrl:eq"},
            "odrl:rightOperand": "tmf"
          }
        },
        "odrl:action": {"@id": "json:use"},
        "odrl:constraint": {
          "@type": "odrl:Constraint",
          "json:subjectValue": "$.identity",
          "odrl:operator": {"@id": "odrl:isAnyOf"},
          "odrl:rightOperand": ["did:web:a.example.org", "did:web:c.example.org"]
        }
      }
    }
  }'
```

One permission with action `json:use` governs both decisions: `json:use` matches any
`payload.action`, so the same constraint is applied when the API asks `read` and when it asks
`use`. Do not add a second permission for `read` — permissions are **and**-ed, not or-ed
([below](#what-the-pap-can-evaluate-today)).

### 3. Consumer A, a named partner

```bash
curl -H "Authorization: Bearer $TOKEN_A" \
  'http://tmforum-api:8080/tmf-api/productCatalogManagement/v4/productOffering?limit=20'
# 200, the offering is in the page

curl -X POST http://tmforum-api:8080/tmf-api/productOrderingManagement/v4/productOrder \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN_A" \
  -d '{"productOrderItem": [{"id": "1", "action": "add",
       "productOffering": {"id": "urn:ngsi-ld:product-offering:3f6...", "name": "M&P K8S Cluster (partners only)"}}]}'
# 201, the order is created
```

### 4. Consumer B, who is not

```bash
curl -H "Authorization: Bearer $TOKEN_B" \
  'http://tmforum-api:8080/tmf-api/productCatalogManagement/v4/productOffering?limit=20'
# 200, 20 other offerings, X-Total-Count counting only what B may see

curl -i -H "Authorization: Bearer $TOKEN_B" \
  http://tmforum-api:8080/tmf-api/productCatalogManagement/v4/productOffering/urn:ngsi-ld:product-offering:3f6...
# 404 - the same body as an id that was never created

curl -i -X POST http://tmforum-api:8080/tmf-api/productOrderingManagement/v4/productOrder \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN_B" -d '<the body above>'
# 403, naming the offering and https://mp-operation.org/policy/offering/k8s-partners; nothing persisted
```

### 5. Watch it before you enforce it

`mode: observe` decides and logs but filters and refuses nothing. Every read `enforce` would have
dropped produces one `INFO` line:

```
Observe mode admits a read enforce would drop: request GET, resource product-offering
urn:ngsi-ld:product-offering:3f6..., subject did:web:b.example.org, source POLICY,
policy https://mp-operation.org/policy/offering/k8s-partners, reason <the PDP's reason>
```

Read those lines for the callers that do not forward a user token — they appear as `anonymous` — give
them tokens, write the policies that permit them, and only then switch to `enforce`. Do not size PDP
load or `max-scan` from an observe run: a list in `observe` is decided only over the one page storage
returns, with no refill and no count scan, so `enforce` asks the PDP considerably more often.

## What the PAP can evaluate today

The API always calls `/validate` with `jsonInput`, never `testRequest`, and the reference
[ODRL-PAP](https://github.com/SEAMWARE/odrl-pap) picks its evaluation mode from exactly that. So a
policy stored on a TMForum entity is evaluated in the PAP's **JSON mode**, and only the `json:`
vocabulary applies to it. Everything below was checked against odrl-pap built from `main` with
OPA 1.2.0, by replaying the request bodies this project sends.

**What does not work, however standard it looks.** `odrl:read` and `odrl:use` as actions, and the
`vc:`, `ovc:`, `tmf:`, `ngsi-ld:` and `http:` left operands, all read an HTTP request —
`odrl:read` is literally `request.method == "GET"`. The API sends no HTTP request to the PAP, so
every one of them is undefined and the policy denies. A policy written with them is not merely
ineffective: `/validate` answers `404` with *"The permission does not contain an assignee"* or a
similar mapping error, because the bare ODRL keywords are not the prefixed ones the mapper looks
for.

**The parts a permission must have.** The policy needs `@type` (`odrl:Offer`, `odrl:Agreement`,
`odrl:Set` or `odrl:Policy`) and `odrl:uid` (or `@id`); the permission needs a target, an assignee
and an action. A missing one is a mapping error, not a denial.

| Part | What works in JSON mode |
|---|---|
| Action | `json:use` matches any `payload.action`, so one permission covers `read` and `use`. `json:read` matches only `read`, which is how you make an entity visible but never orderable. |
| Assignee | `"odrl:assignee": "json:any"`. A DID written there instead maps to an HTTP-only check and never matches — bind the identity in a constraint. |
| Target | Only `odrl:AssetCollection` with an `odrl:refinement`. A plain id compares against the HTTP path, and `json:target` reads a `payload.target` the API does not send. The refinement on `$.protocol` above is the idiom for "whatever entity carries this policy", which is the right target anyway: the policy travels with the entity. |
| Constraints | `json:payloadValue` with a path into the payload (`$.action`, `$.protocol`, `$.resource.type`, `$.resource.id`, `$.resource.entity.…`) and `json:subjectValue` with a path into the subject (`$.identity`). Operators `eq`, `neq`, `isAnyOf`/`anyOf`, `isNoneOf`, `isPartOf`, `hasPart`, `gt`, `gteq`, `lt`, `lteq`, `regex`; logical `odrl:and`, `odrl:or`, `odrl:xone`. |

**Three traps, each one confirmed by a denied request.**

* **Permissions are and-ed, not or-ed.** Every permission of a policy becomes one more line in a
  single rego rule. Two permissions mean both must hold, so a `read` permission next to a `use`
  permission can never be satisfied. Write one permission.
* **At `use` the resource is the order, not the offering.** The contract check sends the
  `ProductOrder` or `Quote` being written as `resource`, with the offering's policy. A target or
  constraint pinning `$.resource.type` to `product-offering` therefore denies every order of that
  offering — it is visible and permanently unorderable. Constrain `$.protocol`, or accept all of
  `product-offering`, `product-order` and `quote`.
* **An undefined operand denies the whole rule, even inside an `odrl:or`.** Rego has no null: a
  path that does not resolve makes the enclosing expression undefined, and an undefined branch
  takes the whole `or` with it. An anonymous caller carries no `$.identity`, so a policy mentioning
  `$.identity` anywhere denies it — including on the branch that was meant to let everyone read.

**Visible to any authenticated caller, orderable only by partners.** The `or` admits the read
before the identity is examined, which is why this is one permission and not two:

```json
"odrl:action": {"@id": "json:use"},
"odrl:constraint": {
  "@type": "odrl:LogicalConstraint",
  "odrl:or": { "@list": [
    { "@type": "odrl:Constraint", "json:payloadValue": "$.action",
      "odrl:operator": {"@id": "odrl:eq"}, "odrl:rightOperand": "read" },
    { "@type": "odrl:Constraint", "json:subjectValue": "$.identity",
      "odrl:operator": {"@id": "odrl:isAnyOf"},
      "odrl:rightOperand": ["did:web:a.example.org", "did:web:c.example.org"] }
  ]}
}
```

Per the third trap, "any authenticated caller" is exact: an anonymous caller is denied here too.
For an entity that really should be public, write no policy at all and let `default-decision` carry
it.

**The richer vocabulary in [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md) is a proposal.**
`vc:country`, `tmf:relatedParty`, `tmf:resource` and `odrl:spatial` are marked *new* in its
vocabulary table: they describe what a PAP would have to implement for this project, not what the
reference PAP does today. Until it does, a constraint on a credential claim is not available, and
subject binding goes through `$.identity` — the DID the API resolved from the validated token.

## Running it

### Configuration

Every key, its default and its effect is the table in
[access-policy/README.md § Configuration reference](../../access-policy/README.md#configuration-reference).
The ones that shape a deployment most: `mode`, `default-decision`, `fail-open`, `total-count`,
`max-scan` and the `max-concurrent-lists*` bounds.

### What your deployment must provide

* A **Policy Decision Point** that evaluates ODRL. The reference implementation is the
  [ODRL-PAP](https://github.com/SEAMWARE/odrl-pap) and its `/validate` endpoint; the project depends
  on the endpoint contract, not on that implementation.
* **A PDP that matches the request's action.** A request with action `use` must be answered only by rules
  whose action is `use` or broader, never by a `read` rule (exact matching and ODRL's `includedIn` hierarchy
  both qualify). See [DECISIONS.md AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension).
* **The policy schema, hosted.** See [Hosting the schema](#hosting-the-schema).
* **Callers must forward the end user's token.** A caller acting on a user's behalf that sends no
  token is, to this filter, anonymous. See
  [ARCHITECTURE.md § Identity](./ARCHITECTURE.md#identity-who-is-calling).
* **A rate limit in front of the list endpoints.** In `enforce`, one list request may read, render and
  decide up to `max-scan` entities (`max(max-window, limit) + max-scan` when a stale cursor-memo entry is discarded), and the list caps bound requests in flight per identity, not the
  number of identities. See
  [ARCHITECTURE.md § Scan budget and load bound](./ARCHITECTURE.md#scan-budget-and-load-bound-enforce-mode).
* **On Orion-LD or Scorpio, the broker's result count.** Every module ships
  `general.countHeader: NGSILD-Results-Count`. Keep it set, and make sure your broker returns that
  header: without it the startup fails, or, if the broker ignores the header, every offering and
  category in a catalog answers `404`, also under `fail-open: true`. See
  [ARCHITECTURE.md § Defaults and failure modes](./ARCHITECTURE.md#defaults-and-failure-modes).
* **Governed entities of another deployment are not referenceable unvalidated.** In `enforce`, a
  reference whose id names a governed type is validated as local even under an href on a
  `references.external-hosts` host, so it answers `400` unless the entity exists here and the caller
  may read it. See [DECISIONS.md AP-9](./DECISIONS.md#ap-9--hide-references-the-subject-may-not-read).
* **Restrict who may write catalogs and categories.** A catalog or category passes its
  `accessPolicy` to every entity it lists, whoever owns that entity, and this project does not
  authorize writes: neither the API nor its PDP calls check who may `POST` or `PATCH` a `/catalog`
  or `/category`. Restrict those operations to trusted providers at the gateway or identity layer in
  front of the API. See
  [ARCHITECTURE.md § How inherited policies are found](./ARCHITECTURE.md#how-inherited-policies-are-found).

What the feature deliberately leaves to the deployment — unauthenticated callers, notifications,
reads outside an HTTP request — is listed in
[access-policy/README.md § What it does not protect](../../access-policy/README.md#what-it-does-not-protect).
Read it before enabling.

### Hosting the schema

A policy is a schema extension: an entity carrying `accessPolicy` must name a `@schemaLocation` whose schema
admits it, or the write answers `400`. The project ships
[`extension-schemas/tmf-access-policy.json`](../../extension-schemas/tmf-access-policy.json); its `$id` is
`https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json`. That URL
follows the repository's `main` branch, so do not point stored entities at it: the migrator has no default and
writes whatever `--schema-location` names.

Every deployment must serve that file, or a schema that `allOf`s it, at a URL the API can reach, and its
entities must point there. The API loads the schema to validate a write, so an unreachable
`@schemaLocation` answers `400`; a deployment without outbound access to GitHub hosts its own copy (the ITs
serve it from the `schema-provider` ConfigMap in [`k3s/schema-provider`](../../k3s/schema-provider/static-fileserver.yaml)).
An entity that needs another extension as well names its own schema, which must `allOf`
`tmf-access-policy.json`.

## Upgrading to one plain access policy

Only for deployments whose entities already carry the FIWARE Data Space Connector's policy bindings —
a term's `accessPolicy` and `contractPolicy`, or an `authorizationPolicy` characteristic. A new
deployment can skip this section.

A release carrying [AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension) changes
what a stored policy means from the deploy on, before any data is migrated: every body is sent to the PDP whole,
a term's `contractPolicy` is no longer read, and a top-level `accessPolicy` on an offering or specification
governs `read` and `use`. The migrator's dry run names every entity affected. The procedure, with
[`migrate-access-policies`](../../data-migrator/README.md#migrate-access-policies):

1. **Before deploying**, run the dry run against the current storage, with the API's configuration so prefixes
   and `@context`s expand as the deployed API will:
   `migrate-access-policies --storage <broker|postgresql> --dry-run --schema-location <the hosted schema>
   --access-policy-config <the API's file>`. It exits `3` while it reports `contract-policy-dropped`,
   `governs-orders`, `unorderable` or `refused-at-use`, so a rollout pipeline can stop on it.
2. Act on its flags:
   * `unorderable`: add a `use` permission to the existing top-level `accessPolicy` if the entity should stay
     orderable.
   * `refused-at-use`: the order check refuses the body without asking the PDP, because a rule may constrain the
     resource (with `pdp.matches-action: false`, a `read` rule's owner clause or `odrl:target` counts too). Drop
     that constraint; if only `read` rules are flagged and the PDP matches on action, set `matches-action` back to
     `true` (the default).
   * The edits for `governs-orders` and `contract-policy-dropped` below are made now, **before deploying**. The
     previous release does not read a top-level `accessPolicy` on an offering or specification, so a policy
     written now takes effect when the new release starts and not before. Written after the deploy, it leaves a
     window in which those orders are not gated: a term's `contractPolicy` is no longer read, and the
     `contract.negotiation` rules of an `authorizationPolicy` characteristic no longer count at `use` (legacy
     bindings are skipped there), so the offering falls back to `default-decision` (`allow` unless configured)
     for anyone who can see it. The schema must already be hosted ([§ Hosting the schema](#hosting-the-schema)).
   * `governs-orders`: the entity has no top-level policy yet, so there is nothing of this project's own to edit.
     Do not add the `use` permission to the legacy body: a term's `accessPolicy` is `fdsc-edc`'s EDC access
     policy, and the `authorizationPolicy` characteristic is applied to the purchased service at order activation
     ([§ Authoring](./POLICY_EXAMPLES.md#authoring-for-this-project-and-the-connector)). A plain `--apply` copies
     the legacy body without `use`, and under the PDP's default deny the entity cannot be ordered from then on.
     For an entity that must stay orderable, write its top-level `accessPolicy` by hand instead, before
     deploying: the legacy body's access rules plus a `use` permission, under a `@schemaLocation` that is, or
     `allOf`s, `tmf-access-policy.json`. The migrator then reports the entity as `conflict` and leaves it alone
     (and the next dry run flags the new body `previously-not-read`, as expected). The alternative is to let
     `--apply` copy the body and edit the top-level copy right after it; orders of that entity are refused between
     the two, and the window above applies until then.
   * `contract-policy-dropped`: an offering whose orders were gated only by a term's `contractPolicy` falls back
     to the default decision at `use` from the deploy on, until it has a top-level policy with a `use`
     permission. Write that policy by hand before deploying, as above. The same applies to `contract.negotiation`
     rules in a specification's `authorizationPolicy` characteristic, so check the `governs-orders`
     specifications as well: such a characteristic stops gating orders at the deploy.
   * `hidden-on-deploy`: add a `read` permission wherever the body should keep its entity visible, on any binding,
     catalogs and categories included. For a `use`-only body this holds only under exact action matching at the
     PDP.
   * `previously-unreadable`: review the body. The previous release failed closed on it; it is now sent whole
     and may permit.
   * `previously-ignored-rules`: review the body. Rules the previous release dropped at `read` (unscoped, or
     scoped other than `catalog`) now reach the PDP and may narrow or widen visibility.
   * `previously-not-read`: review the top-level policy on that offering or specification. It was ignored
     before, and governs `read` and `use` from the deploy on.
   * A flagged term `accessPolicy` is also the connector's EDC access policy. If adding a `read` rule there is
     unwanted for `fdsc-edc`, migrate it to the top level, add the `read` rule to the top-level copy, and deploy
     with `access-policy.legacy-bindings: false` instead; while it is on, the term body still applies at `read`.
3. **Update the audit consumers.** Every log query, dashboard or alert that matches the audit field `scope` must
   match `action` from the deploy on, with the values `catalog` and `contract.negotiation` becoming `read` and
   `use`.
4. Deploy with `access-policy.legacy-bindings: true` (the default; it logs a deprecation `WARN` at startup).
   The legacy bindings keep deciding visibility, at `read` only. If step 2 is not finished for every order
   finding, also set `access-policy.default-decision-use: deny`: an offering without a policy is then
   unorderable instead of orderable by anyone who can see it, while `read` keeps `default-decision`. Remove it
   once every orderable offering has a policy granting `use`.
   `access-policy.pdp.matches-action` is on by default, which asserts that the PDP answers a `use` request only
   from `use` (or broader) rules. Turn it off for a PDP that ignores action; a policy whose `read` rule
   constrains the resource (an owner clause) is then refused at `use`
   ([ARCHITECTURE.md § Writes](./ARCHITECTURE.md#writes-ordering-and-quoting)).
5. Finish anything step 2 left over: a `use` permission still missing, or a hand-written top-level policy not
   yet written (orders of that entity were ungated or refused since the deploy). Then run
   `migrate-access-policies --dry-run` again.
6. Run `migrate-access-policies --apply`. It copies a single legacy body verbatim to the top level and never
   merges, overwrites a different top-level policy or a foreign `@schemaLocation`; it reports those for manual
   work. A plain `--apply` needs no write freeze. A term's `accessPolicy` is never removed, because `fdsc-edc`
   still reads it.
7. Set `access-policy.legacy-bindings: false`.

**The `authorizationPolicy` characteristic is not only a legacy binding.** The deployment applies it to the
purchased service at order activation, and its rules there are data-plane rules (what the buyer may do with the
service), not rules about who may see or order the specification. Two consequences:
* `--apply` copies the body whole, so its data-plane rules become access rules of the top-level policy and reach
  the PDP at `read` and `use`. The dry run flags such bodies as `previously-ignored-rules`. Before migrating, split
  the access rules out: write the top-level `accessPolicy` by hand with only those (step 2), so the migrator
  reports `conflict` and leaves the characteristic as it is.
* `--apply --remove-legacy` deletes the characteristic, and with it a policy that order activation still
  enforces. Do not pass `--remove-legacy` while order activation reads the characteristic. When it no longer
  does, `--apply --remove-legacy` also needs a write freeze on product and service specifications while it runs,
  because it rewrites their characteristic list whole.

The runbook ([RUNBOOK_POSTGRESQL.md § 10](../../data-migrator/RUNBOOK_POSTGRESQL.md#10-access-policies-one-plain-accesspolicy-per-entity-any-deployment))
summarises the dry-run and apply steps for any deployment; the order of deploy, `--apply` and
`legacy-bindings` is the one above.

## How it works

### The shape of it, in one paragraph

An optional module provides three things: an `HttpServerFilter` that resolves the calling subject
from a bearer token, a decorator around the
[`EntityReadRepository`](../../storage-api/src/main/java/org/fiware/tmforum/storage/EntityReadRepository.java)
storage port that filters what the port returns, and a client for the Policy Decision Point. A `get`
of a restricted entity returns empty from the decorator, so the controller answers `404` like a
genuine miss; a list refills the page within `max-scan` and recomputes `X-Total-Count`, the `Link`
relations and the `206` status over what the caller may see (see `access-policy.total-count` in
[ARCHITECTURE.md § Configuration](./ARCHITECTURE.md#configuration)); a `ProductOrder` or `Quote`
referencing an offering whose policy does not permit `use` is refused with `403` before anything is
written; and a governed entity the caller may not see is treated as unknown wherever it is
referenced, under any `href`, so a `POST` or `PATCH` naming it answers the same `400` as an unknown
id. The class-by-class map is in
[access-policy/README.md § How a request is decided](../../access-policy/README.md#how-a-request-is-decided).

### Why the decision is made here, at the storage port

The long version is [DECISIONS.md AP-3](./DECISIONS.md#ap-3--enforce-at-the-storage-port) and
[AP-3a](./DECISIONS.md#ap-3a--rejected-enforce-in-a-gateway-plugin); in short:

* **The policy is carried by the entity.** The component that just loaded the offering already holds
  its policy. Anything outside has to fetch it again, over HTTP, with privileged credentials.
* **Pagination.** This project implements TMF630 pagination properly — `X-Result-Count`,
  `X-Total-Count`, `Link` with `self`/`first`/`prev`/`next`/`last`, and `206 Partial Content`. A
  filter that removes items from a serialised response leaves every one of those describing a
  collection the caller cannot see. Filtering at the port keeps them honest.
* **Every caller arrives here.** Enforcement in a gateway covers the callers routed through it;
  enforcement at the port covers all of them, including references resolved during a write.

### Where it fits

The reference deployment is the [FIWARE Data Space Connector](https://github.com/FIWARE/data-space-connector),
which bundles this project with an identity stack (VCVerifier, Trusted Issuers List) and an ODRL
Policy Administration Point. A provider there publishes a `ProductOffering` and attaches ODRL to it;
the EDC-based connector reads those bindings for the Dataspace Protocol catalog, and this filter
makes the TMForum APIs answer consistently with them. Nothing in the module depends on that stack:
any issuer publishing a JWKS, and any PDP honouring
[the PDP contract](./ARCHITECTURE.md#the-pdp-contract), will do.

This project reads one plain ODRL policy per entity — a top-level `accessPolicy` schema extension —
and asks the PDP with the ODRL action `read` (visible) or `use` (orderable)
([AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)). The connector's own
bindings have a different shape, so authoring one policy that satisfies both is covered in
[POLICY_EXAMPLES.md § Authoring](./POLICY_EXAMPLES.md#authoring-for-this-project-and-the-connector).

### Further reading

| Document | What it covers |
|---|---|
| [access-policy/README.md](../../access-policy/README.md) | The module: enabling it, the full configuration reference, the classes, what it does not protect |
| [ARCHITECTURE.md](./ARCHITECTURE.md) | The design against this codebase: the storage-port decorator, subject resolution, the PDP contract, pagination, caching, failure modes, audit |
| [USE_CASES.md](./USE_CASES.md) | UC-1 … UC-12, with actors, preconditions, flow, acceptance criteria and the IT that proves each |
| [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md) | The ODRL a provider writes, and the vocabulary the PDP has to understand |
| [DECISIONS.md](./DECISIONS.md) | The decisions behind the design, including the gateway-plugin alternative and why it was dropped |
| [POLICY_ROUND_TRIP.md](./POLICY_ROUND_TRIP.md) | Whether a policy survives the entity round-trip on each carrier and storage, and the accessor paths to read it |
| [RELEASE_NOTES_ACCESS_POLICIES.md](../../release-notes/RELEASE_NOTES_ACCESS_POLICIES.md) | The release note |

The code and its Javadoc are the reference; this folder is the architecture, the decisions and the
use cases behind it.
