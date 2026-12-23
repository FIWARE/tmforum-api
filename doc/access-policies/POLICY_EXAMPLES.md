# Policy examples and vocabulary

> **Status: these bodies are the target vocabulary, not what the reference PAP evaluates today.**
> They use bare ODRL terms (`permission`, `action`, `constraint`) and the `vc:` / `tmf:` operands,
> which the [ODRL-PAP](https://github.com/SEAMWARE/odrl-pap) resolves only against an HTTP request.
> This project calls `/validate` with `jsonInput`, so such a body is rejected or denied. For the
> form that does evaluate today, and what it can and cannot express, see
> [README § What the PAP can evaluate today](./README.md#what-the-pap-can-evaluate-today). The
> vocabulary table below marks with **new** every operand the PAP would still have to implement.

Concrete ODRL for the use cases in [USE_CASES.md](./USE_CASES.md), plus the vocabulary the Policy
Decision Point has to understand. None of this is implemented in this project — it is what a
provider authors and what the PDP evaluates; this project resolves the policy from the entity and
asks. Everything here follows the conventions already used in
[`it/src/test/resources/policies/`](https://github.com/FIWARE/data-space-connector/tree/main/it/src/test/resources/policies) and
[CENTRAL_MARKETPLACE.md](https://github.com/FIWARE/data-space-connector/blob/main/doc/CENTRAL_MARKETPLACE.md).

- [Vocabulary](#vocabulary)
- [Where the policy goes](#where-the-policy-goes)
- [An entity restricted by a subject attribute](#an-entity-restricted-by-a-subject-attribute)
- [Visible but not orderable](#visible-but-not-orderable)
- [A catalog restricted to a named partner](#a-catalog-restricted-to-a-named-partner)
- [A visibility policy on a service specification](#a-visibility-policy-on-a-service-specification)
- [The owner keeps reading its own entity](#the-owner-keeps-reading-its-own-entity)
- [Actions: which permission is evaluated where](#actions-which-permission-is-evaluated-where)
- [What the PDP receives](#what-the-pdp-receives)
- [Authoring for this project and the connector](#authoring-for-this-project-and-the-connector)

## Vocabulary

| Operand | Meaning | Status |
|---|---|---|
| `tmf:resource` | the resource **type**, the NGSI-LD type segment of the governed entity's id (`product-offering`, `catalog`, …). At `use` it is the offering's type ([What the PDP receives](#what-the-pdp-receives)) | exists in the reference PDP |
| `tmf:resourceId` | the governed entity's id; at `use` the offering's id | **new** |
| `tmf:relatedParty` | the caller's role on the entity. The right operand is a `role` string; `odrl:eq` holds when some entry of the forwarded entity's `relatedParty` has that `role` and an `id` the PAP resolves (e.g. `urn:ngsi-ld:organization:<uuid>` to a DID) to the subject's identity. At `use` the forwarded entity is the offering too, so the role is the caller's role on the offering, never on its order ([What the PDP receives](#what-the-pdp-receives)) | **new** |
| `tmf:catalog`, `tmf:category` | the containing catalog / category, read by the PAP from the forwarded entity. That entity shows only the links it holds itself (e.g. `ProductOffering.category`), not container-side ones such as `Category.productOffering`, so such a constraint sees less than the API's composition does | **new** |
| `vc:type`, `vc:role` | credential type, role claim | exist in the reference PDP |
| `vc:<claim>` | any claim of a presented, verified credential — `vc:country`, `vc:legalName`, … | **new** (generic form) |
| `odrl:spatial` | the standard ODRL spatial operand, mapped onto the subject's established country | **new**, optional sugar over `vc:country` |
| `dspace:membershipType` | membership asserted by a membership credential | exists on the DSP path |

Actions in use: `read` (the entity is visible) and `use` (it can be ordered or quoted), see
[Actions](#actions-which-permission-is-evaluated-where). Operators in use: `odrl:eq`, `odrl:isAnyOf`,
`odrl:hasPart`, `odrl:lt`, `http:isInPath`.

The `tmf:` operands other than `tmf:resource` and `tmf:resourceId` are evaluated by the PAP over the
forwarded `resource.entity` ([What the PDP receives](#what-the-pdp-receives)). This project extracts
and resolves nothing: every access decision belongs to the ODRL-PAP,
so the request carries no `catalog`, `category` or `relatedParty` field of its own, and mapping a
party id to a DID is the PAP's job.

Which operands count as subject-side (`vc:*`, `dspace:membershipType`, `odrl:spatial`), and which prefixes and
remote `@context`s the API expands to tell, is configuration: `access-policy.resource-constraints.*`
([ARCHITECTURE.md § Configuration](./ARCHITECTURE.md#configuration)). It only decides whether a verdict is
shared across entities in the decision cache, never whether a policy is evaluated. The defaults are the table
above.

## Where the policy goes

Every governed entity (`ProductOffering`, `ProductSpecification`, `ServiceSpecification`, `Catalog`,
`Category`) carries at most one policy, as a top-level `accessPolicy` next to its TMF fields. TMF gives none of
them a policy field, so `accessPolicy` is a schema extension: the entity names a `@schemaLocation` whose schema
admits it. The project ships that schema,
[`tmf-access-policy.json`](../../extension-schemas/tmf-access-policy.json):

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json",
  "type": "object",
  "properties": { "accessPolicy": { "type": "object" } }
}
```

Nothing is required, so an entity without a policy may point at it too. **The `@schemaLocation` is
mandatory**: without one, an entity carrying `accessPolicy` is rejected with `400` ("No additional properties
are allowed without a @schemaLocation"), and the body never names the offending key. An entity that needs
another extension as well names its own schema, which must `allOf` `tmf-access-policy.json`. The schema has to be
reachable from the API ([README § Hosting the schema](./README.md#hosting-the-schema)).

The body is opaque to this project: it is forwarded to the PDP as written, and two entities carrying the same
body (compared as canonical JSON) are one policy. Its `odrl:uid` (or `uid`, `@id`) only labels it in the audit
and in a `403`. Without one, the label is the body's SHA-256 digest, so give every policy an `odrl:uid` if you want a
`403` or an audit line to name it.

## An entity restricted by a subject attribute

[UC-1](./USE_CASES.md#uc-1--an-entity-restricted-by-a-subject-attribute). One policy on the `ProductOffering`
with a `read` and a `use` permission. The body of `POST /productOffering` (or of a `PATCH`):

```json
{
  "name": "M&P K8S Cluster (EU only)",
  "@schemaLocation": "https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json",
  "accessPolicy": {
    "@context": [
      "http://www.w3.org/ns/odrl.jsonld",
      { "vc": "https://w3id.org/fiware/dsc/vc#" }
    ],
    "@type": "Offer",
    "odrl:uid": "https://mp-operation.org/policy/offering/k8s-eu",
    "assigner": "did:web:mp-operations.org",
    "permission": [
      {
        "action": "read",
        "constraint": {
          "leftOperand": "vc:country",
          "operator": "odrl:isAnyOf",
          "rightOperand": [
            { "@value": "DE", "@type": "xsd:string" },
            { "@value": "AT", "@type": "xsd:string" },
            { "@value": "CH", "@type": "xsd:string" }
          ]
        }
      },
      {
        "action": "use",
        "constraint": {
          "leftOperand": "vc:country",
          "operator": "odrl:isAnyOf",
          "rightOperand": [
            { "@value": "DE", "@type": "xsd:string" },
            { "@value": "AT", "@type": "xsd:string" },
            { "@value": "CH", "@type": "xsd:string" }
          ]
        }
      }
    ]
  }
}
```

Two things worth stating plainly:

* **Restate the constraint on the `use` permission.** Visibility and ordering are separate decisions;
  a consumer who learned the offering id elsewhere is only stopped from ordering by the `use` permission.
  Omitting it makes the offering unorderable for everyone under ODRL's default deny, and a `use` permission
  without the constraint makes the restriction a visibility nicety, not a control.
* **`vc:country` reads a claim of the presented credential**, which an issuer asserted and the
  deployment's verifier checked. Reading the same value from a TMForum party record instead would be
  a weaker statement — the participant wrote it themselves — and is not part of this design.

The same constraint using the standard spatial operand, if the PDP implements the sugar:

```json
{ "action": "read",
  "constraint": { "leftOperand": "odrl:spatial", "operator": "odrl:isAnyOf",
                  "rightOperand": [ "https://publications.europa.eu/resource/authority/country/DEU",
                                    "https://publications.europa.eu/resource/authority/country/AUT",
                                    "https://publications.europa.eu/resource/authority/country/CHE" ] } }
```

## Visible but not orderable

[UC-2](./USE_CASES.md#uc-2--visible-but-not-orderable). One policy with an unconstrained `read` permission and
a `use` permission that constrains membership:

```json
"accessPolicy": {
  "@context": [ "http://www.w3.org/ns/odrl.jsonld", { "dspace": "https://w3id.org/dspace/2024/1/" } ],
  "@type": "Offer",
  "odrl:uid": "https://mp-operation.org/policy/offering/browse-only",
  "assigner": "did:web:mp-operations.org",
  "permission": [
    { "action": "read" },
    { "action": "use",
      "constraint": { "leftOperand": "dspace:membershipType",
                      "operator": "eq",
                      "rightOperand": "FullMember" } }
  ]
}
```

Everyone sees the offering; only a full member can order or quote it. This relies on the PDP matching the
request's action ([Actions](#actions-which-permission-is-evaluated-where)): a PDP that let the `read`
permission answer a `use` request would let everyone order.

At `use` the resource is the offering, not the order or quote being written
([What the PDP receives](#what-the-pdp-receives)), so a `use` rule may read the offering's fields as a `read`
rule does. A rule on an order field never matches.

## An order restricted by a credential claim

A `use` permission can decide on any claim of the caller's credential. The ODRL-PAP addresses a claim by a JSON
path into the credential, with `ovc:leftOperand`:

```json
"accessPolicy": {
  "@context": [ "http://www.w3.org/ns/odrl.jsonld", { "ovc": "https://w3id.org/gaia-x/ovc/1/" } ],
  "@type": "Offer",
  "odrl:uid": "https://mp-operation.org/policy/offering/dach-orders",
  "permission": [
    { "action": "read" },
    { "action": "use",
      "constraint": { "@type": "ovc:Constraint",
                      "ovc:leftOperand": "$.credentialSubject.country",
                      "odrl:operator": "odrl:isAnyOf",
                      "odrl:rightOperand": [ "DE", "AT", "CH" ] } }
  ]
}
```

Everyone sees the offering; a caller whose credential states a DACH country can order or quote it. The API does
not read the path: it forwards the body, the offering and the caller's verified credentials (`subject.claims`),
and leaves the claim to the PAP. Since [AP-12](./DECISIONS.md#ap-12--at-use-the-pdp-judges-the-offering-not-the-order)
nothing on the API side refuses such a rule at `use`.

> **Target vocabulary, like the rest of this file.** The reference ODRL-PAP does not evaluate this body today.
> The API's `/validate` call puts it in JSON mode, where `ovc:leftOperand`, the bare `read`/`use` actions and
> two and-ed permissions all deny ([README § What the PAP can evaluate today](./README.md#what-the-pap-can-evaluate-today)).
> The rule needs a PAP that resolves `ovc:leftOperand` against the forwarded `subject.claims` in JSON mode.
> `AccessPolicyOrderingIT` and `AccessPolicyQuoteIT` carry the same rule, but they run against
> `StubPolicyDecisionPoint`, which never evaluates a body: they show that the rule reaches the PDP at `use` with
> the offering as resource, not that any PAP decides the claim.

## A catalog restricted to a named partner

[UC-3](./USE_CASES.md#uc-3--a-private-catalog-for-a-named-partner). Carried on the `Catalog` as its top-level
`accessPolicy`, like every other policy. Nothing is registered at the PDP. Assignee-based rather than
constraint-based, because the audience is enumerated rather than described. The body of `POST /catalog` (or of
a `PATCH` on an existing catalog):

```json
{
  "name": "Partner Preview",
  "@schemaLocation": "https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json",
  "category": [ { "id": "urn:ngsi-ld:category:preview" } ],
  "accessPolicy": {
    "@context": { "odrl": "http://www.w3.org/ns/odrl/2/" },
    "@id": "https://mp-operation.org/policy/catalog/partner-preview/access",
    "odrl:uid": "https://mp-operation.org/policy/catalog/partner-preview/access",
    "@type": "odrl:Policy",
    "odrl:permission": {
      "odrl:assigner": { "@id": "did:web:mp-operations.org" },
      "odrl:assignee": { "@id": "did:web:fancy-marketplace.biz" },
      "odrl:action": { "@id": "odrl:read" }
    }
  }
}
```

A `Category` carries its policy the same way.

The same policy decides the catalog, every category in it and every offering in those categories,
each time with the entity being read as `resource`. So it names no `odrl:target` refinement on
`tmf:resource` or `tmf:resourceId`: one pinned to the catalog would deny every offering it is meant
to admit. An offering or category is in the catalog through any link, held by either side
(`ProductOffering.category` or `Category.productOffering`, `Category.parentId` or the parent's
`subCategory`, `Catalog.category`): an offering listed only in a category's `productOffering`
inherits the policy too. An offering may sit at most 7 category levels below its catalog (8 links, counting
the one to the catalog); anything deeper is denied, also under `fail-open: true`.

A catalog or category policy is asked at `read` only, never at `use`, so it needs no `use` permission and
cannot restrict ordering on its own. It still affects orders indirectly: an order or quote reads the offering
at `read` first, so an offering the catalog hides from the caller cannot be ordered or quoted by that caller
either ([Actions](#actions-which-permission-is-evaluated-where)).

## A visibility policy on a service specification

[UC-6](./USE_CASES.md#uc-6--a-restriction-inherited-from-a-shared-service-specification). Carried on the
`ServiceSpecification` as its top-level `accessPolicy`. Every `ProductSpecification` built from it, and every
`ProductOffering` on such a spec, inherits it.

```json
{
  "name": "M&P K8S Cluster API (EU only)",
  "version": "1.0.0",
  "lifecycleStatus": "ACTIVE",
  "@schemaLocation": "https://raw.githubusercontent.com/FIWARE/tmforum-api/main/extension-schemas/tmf-access-policy.json",
  "accessPolicy": {
    "@context": { "odrl": "http://www.w3.org/ns/odrl/2/",
                  "vc": "https://w3id.org/fiware/dsc/vc#" },
    "@id": "https://mp-operation.org/policy/service/k8s-eu/visibility",
    "odrl:uid": "https://mp-operation.org/policy/service/k8s-eu/visibility",
    "@type": "odrl:Policy",
    "odrl:permission": {
      "odrl:assigner": { "@id": "did:web:mp-operations.org" },
      "odrl:action": { "@id": "odrl:read" },
      "odrl:constraint": {
        "@type": "odrl:Constraint",
        "odrl:leftOperand": "vc:country",
        "odrl:operator": { "@id": "odrl:isAnyOf" },
        "odrl:rightOperand": [ { "@value": "DE", "@type": "xsd:string" },
                               { "@value": "AT", "@type": "xsd:string" },
                               { "@value": "CH", "@type": "xsd:string" } ]
      }
    }
  }
}
```

Unlike a catalog's, a specification's policy is also asked at `use` for every offering composed of it. This
one has only a `read` permission, so under exact action matching it makes every such offering unorderable;
add a `use` permission (here with the same constraint) where those offerings should stay orderable.

Each body is one policy, keyed by its canonical JSON: the same body on the offering and on its service
specification is asked once, and two different bodies both have to permit, whatever their `odrl:uid` says.

Before [AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension) this policy was written as an `authorizationPolicy` characteristic
(`specCharacteristic[].characteristicValueSpecification[].value`, `productSpecCharacteristic[].
productSpecCharacteristicValue[].value` on a product specification). That binding is still read at `read`
while `access-policy.legacy-bindings` is on (the default), and never at `use`. Write new policies
at the top level; `migrate-access-policies` moves existing ones
([README § Upgrading](./README.md#upgrading-to-one-plain-access-policy)).

## The owner keeps reading its own entity

[UC-7](./USE_CASES.md#uc-7--a-provider-manages-its-own-restricted-entity). There is no local owner
exemption: a provider that should keep seeing (and fixing) its restricted entity says so in the
policy. The `read` permission is an `odrl:or` of the business constraint and a `tmf:relatedParty` clause
that holds when the caller is the entity's provider:

```json
{
  "@context": [
    "http://www.w3.org/ns/odrl.jsonld",
    { "vc": "https://w3id.org/fiware/dsc/vc#", "tmf": "https://w3id.org/fiware/tmf#" }
  ],
  "@type": "Offer",
  "odrl:uid": "https://mp-operation.org/policy/specification/compute/access",
  "assigner": "did:web:mp-operations.org",
  "permission": [
    {
      "action": "read",
      "constraint": {
        "odrl:or": [
          { "leftOperand": "vc:country",
            "operator": "odrl:isAnyOf",
            "rightOperand": [ "DE", "AT", "CH" ] },
          { "leftOperand": "tmf:relatedParty",
            "operator": "odrl:eq",
            "rightOperand": "provider" }
        ]
      }
    },
    {
      "action": "use",
      "constraint": { "leftOperand": "vc:country",
                      "operator": "odrl:isAnyOf",
                      "rightOperand": [ "DE", "AT", "CH" ] }
    }
  ]
}
```

The second clause reads, per [§ Vocabulary](#vocabulary): some entry of the forwarded entity's
`relatedParty` with `role` `provider` has an `id` that the PAP resolves to the caller's identity. The
caller is the request's subject, so the constraint does not name it. An entry with the right `id` but
another `role` does not match. The PAP reads `relatedParty[].id` and `role` from the wire, as in the
fixture below, because it sees the TMF resource as `GET` returns it, not a projection of it.
`AccessPolicyOwnerExemptionIT` carries the same clause in
`product-catalog/src/test/resources/access-policy/owner-exemption-policy.json`; its stub PDP models
the PAP side, including the id-to-DID resolution. The
owner's read costs a PDP call like any other, and a policy without the clause locks the owner out.

The clause works on a `use` permission too: at `use` the forwarded resource is the same offering, so the clause
lets the offering's provider order or quote its own offering. The caller cannot satisfy it by naming itself
`provider` on its order, because the order never reaches the PDP
([What the PDP receives](#what-the-pdp-receives)).

## Actions: which permission is evaluated where

The ODRL `action` of a rule is the only discriminator. This project asks the PDP with one of two actions:

| Action | Asked when | Policies asked | Denial means |
|---|---|---|---|
| `read` | listing, reading, and before every `PATCH`/`DELETE`; for every reference a write names | the entity's own, those of what it is composed of (an offering's specification and its service specifications), and those of every catalog and category it sits in | `404`, or omitted from a list; a reference to it answers `400` |
| `use` | creating or patching a `ProductOrder` or `Quote`, per referenced offering | the offering's own and those of what it is composed of; **no** catalog or category | `403`, naming the offering |

* **The offering's own and composed policies must grant `use`.** The PDP denies by default, so an offering
  whose policy has `read` rules only cannot be ordered or quoted. An offering without any policy falls back to
  the default decision ([ARCHITECTURE.md § Defaults and failure modes](./ARCHITECTURE.md#defaults-and-failure-modes)).
* **Containers are not asked at `use`, but an order still needs the offering visible.** The order and quote
  paths read the offering at `read` before the `use` check, so a catalog or category that hides it from the
  caller, or one that cannot be evaluated (unreadable, or nested too deep), still refuses the order with `400`.
  A catalog's or category's `use` rules have no effect.
* **At both actions the resource is the offering.** A rule of either action may constrain the subject (a
  credential claim, `dspace:membershipType`, `odrl:spatial`) or the offering (`tmf:relatedParty`,
  `tmf:resourceId`, an `odrl:target`). Nothing is refused before the PDP is asked; the order or quote being
  written is never sent, so a rule on its fields never matches.
* **The PDP must match on action.** The whole body reaches the PDP at both actions, so it must answer a request
  with action `a` only from rules whose action is `a` or broader. Exact action matching does, and so does ODRL's
  `includedIn` hierarchy (`read` is included in `use`, so a `read` rule never answers a `use` request). A PDP that
  ignores `action` lets a `read` permission make the offering orderable.
* Under exact matching a policy without a `read`-applicable permission hides its entity, and one without a
  `use`-applicable permission makes it unorderable. Under ODRL's hierarchy a `use` permission also grants `read`.
  Write both explicitly, as above, and the policy means the same under either.
* A rule's `dspace:scope`, if a body still carries one, is forwarded untouched like every other key; this
  project does not read it.

## What the PDP receives

For reference when writing or debugging policy rules: `/validate` receives the policy, the action, the TMF
resource and the subject. See
[ARCHITECTURE.md § The PDP contract](./ARCHITECTURE.md#the-pdp-contract). The request below is
observed output, not hand-written: `resource.entity` is the real-mapper render of a
`ProductSpecification` (`product-catalog/src/test/resources/access-policy/product-specification-resource-entity.json`,
asserted by `ProductSpecificationResourceViewTest`; `AccessPolicyOwnerExemptionIT` asserts that the
entity the PDP receives equals the `GET` body), and the envelope with
`subject.token` is `access-policy/src/test/resources/pdp/validation-request-full.json`.

```json
{
  "policy": { "…the policy, as the entity carries it…" },
  "jsonInput": {
    "payload": {
      "protocol": "tmf",
      "action": "read",
      "resource": {
        "type": "product-specification",
        "id": "urn:ngsi-ld:product-specification:42",
        "entity": {
          "id": "urn:ngsi-ld:product-specification:42",
          "lifecycleStatus": "Active",
          "name": "Compute",
          "version": "1.0",
          "relatedParty": [
            {
              "id": "urn:ngsi-ld:organization:provider",
              "role": "provider",
              "@referredType": "Organization"
            },
            {
              "id": "urn:ngsi-ld:organization:customer",
              "role": "customer",
              "@referredType": "Organization"
            }
          ],
          "@schemaLocation": "classpath:access-policy/product-specification-extension-schema.json",
          "region": [ "eu-central" ]
        }
      }
    },
    "subject": {
      "identity": "did:web:fancy-marketplace.biz",
      "token": "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJodHRwczovL3ZlcmlmaWVyLmV4YW1wbGUiLCJzdWIiOiJkaWQ6d2ViOmZhbmN5LW1hcmtldHBsYWNlLmJpeiJ9.YWNjZXNzLXRva2VuLXNpZ25hdHVyZQ",
      "claims": { "vc": [ { "…the verified credential, as presented…" } ] }
    }
  }
}
```

`policy` is the body as written, not re-scoped or rewritten. `payload` carries no `scope`. A PAP whose rules are
keyed on one can have it sent per action with `access-policy.pdp.request-scopes` (e.g. `read: catalog`), and
`scope` then appears next to `protocol` for that action only (`validation-request-configured-scope.json`).

`resource.entity` is the TMF resource as `GET /<resource>/{id}` returns it without `fields`: TMF
names (`@referredType`, `@schemaLocation`), extension fields such as `region` as top-level keys.
**Any field visible there is visible to the policy**, and the caller's `?fields=` never cuts it.
`subject.token` is the bearer token as presented, sent only once it passed validation. A request
without a token, or with a rejected one, carries neither `token` nor `identity` and is decided as
anonymous.

At `use` (creating or patching an order or quote) the policy is the offering's, or its specification's, and
the resource is the offering, exactly as the `read` gate sends it. The order or quote being written is not
sent:

```json
"payload": {
  "protocol": "tmf",
  "action": "use",
  "resource": {
    "type": "product-offering",
    "id": "urn:ngsi-ld:product-offering:42",
    "entity": {
      "id": "urn:ngsi-ld:product-offering:42",
      "name": "Compute S",
      "lifecycleStatus": "Launched",
      "relatedParty": [
        { "id": "urn:ngsi-ld:organization:provider", "role": "provider", "@referredType": "Organization" }
      ]
    }
  }
}
```

An order or quote referencing several offerings sends each offering's policies with that offering.

**That resource is provider-controlled.** Every field the PDP sees at `use` is the provider's, so a `use` rule
may read the offering (`tmf:relatedParty`, `tmf:resourceId`, an `odrl:target`) as well as the subject, and the
API refuses no rule up front
([AP-12](./DECISIONS.md#ap-12--at-use-the-pdp-judges-the-offering-not-the-order)). What the caller writes on
its order (`relatedParty`, the items, the prices) never reaches the PDP.

`protocol` is `"tmf"` from this project. A `read` rule that reads it can deliberately differ from what another
client of the same PAP is granted, and the difference is then visible in the policy text rather than hidden in
deployment configuration. The same holds at `use`.

## Authoring for this project and the connector

This project and the EDC connector (`fdsc-edc`) read different bindings:

| Binding | Read by `fdsc-edc` | Read by this project |
|---|---|---|
| top-level `accessPolicy` on the entity | no | yes: at `read` and `use` (catalogs and categories at `read`) |
| `productOfferingTerm[].accessPolicy` | yes, the EDC access policy | at `read` only, while `legacy-bindings` is on (deprecated) |
| `productOfferingTerm[].contractPolicy` | yes, the EDC contract policy | no |
| `authorizationPolicy` characteristic | no; the deployment applies it to the purchased service at order activation | at `read` only, while `legacy-bindings` is on (deprecated) |

An offering offered on both paths carries both: the term's pair for the connector, and the top-level
`accessPolicy` for the TMF APIs. The rules can be the same: the connector's access policy usually corresponds
to the top-level `read` permission and its contract policy to the `use` permission. Keep the term pair as the
connector expects it (with the term's own `@schemaLocation`); `migrate-access-policies --remove-legacy` never
removes a term's `accessPolicy`.

Do not copy the connector's scoping into the top-level policy. A rule scoped the `fdsc-edc` way, with an
`odrl:target` (an `AssetCollection` with a `dspace:scope` refinement), constrains the resource. This project
forwards it, and the PAP judges the target against the forwarded offering at `read` and `use`, which the
connector's `AssetCollection` does not describe. Write the top-level permissions without `target`.

While `legacy-bindings` is on, the term's `accessPolicy` also decides visibility here, whole, at `read`. An
EDC-style access policy with only `use` permissions then hides the offering under exact action matching. Either
add a `read` permission to it, or, if that is unwanted for the connector, give the offering a top-level policy
with a `read` permission and run with `access-policy.legacy-bindings: false`, so the term policy no longer
applies here. See [README § Upgrading](./README.md#upgrading-to-one-plain-access-policy).
