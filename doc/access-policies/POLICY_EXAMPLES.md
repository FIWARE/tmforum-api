# Policy examples and vocabulary

Concrete ODRL for the use cases in [USE_CASES.md](./USE_CASES.md), plus the vocabulary the Policy
Decision Point has to understand. None of this is implemented in this project — it is what a
provider authors and what the PDP evaluates; this project resolves the policy from the entity and
asks. Everything here follows the conventions already used in
[`it/src/test/resources/policies/`](https://github.com/FIWARE/data-space-connector/tree/main/it/src/test/resources/policies) and
[CENTRAL_MARKETPLACE.md](https://github.com/FIWARE/data-space-connector/blob/main/doc/CENTRAL_MARKETPLACE.md).

- [Vocabulary](#vocabulary)
- [An entity restricted by a subject attribute](#an-entity-restricted-by-a-subject-attribute)
- [Visible but not orderable](#visible-but-not-orderable)
- [A catalog restricted to a named partner](#a-catalog-restricted-to-a-named-partner)
- [A visibility policy on a service specification](#a-visibility-policy-on-a-service-specification)
- [The owner keeps reading its own entity](#the-owner-keeps-reading-its-own-entity)
- [Scoping: which permission is evaluated where](#scoping-which-permission-is-evaluated-where)
- [What the PDP receives](#what-the-pdp-receives)

## Vocabulary

| Operand | Meaning | Status |
|---|---|---|
| `tmf:resource` | the resource **type**, the NGSI-LD type segment of its id: at `catalog` the governed entity's (`product-offering`, `catalog`, …), at `contract.negotiation` the order or quote being created or patched (`product-order`, `quote`), never the offering | exists in the reference PDP |
| `tmf:resourceId` | the instance id: at `catalog` the governed entity's, at `contract.negotiation` the id of the order or quote being created or patched | **new** |
| `tmf:relatedParty` | the caller's role on the entity. The right operand is a `role` string; `odrl:eq` holds when some entry of the forwarded entity's `relatedParty` has that `role` and an `id` the PAP resolves (e.g. `urn:ngsi-ld:organization:<uuid>` to a DID) to the subject's identity. At `contract.negotiation` the forwarded entity is the caller's own order, so this operand must not grant access there ([What the PDP receives](#what-the-pdp-receives)) | **new** |
| `tmf:catalog`, `tmf:category` | the containing catalog / category, read by the PAP from the forwarded entity. That entity shows only the links it holds itself (e.g. `ProductOffering.category`), not container-side ones such as `Category.productOffering`, so such a constraint sees less than the API's composition does | **new** |
| `vc:type`, `vc:role` | credential type, role claim | exist in the reference PDP |
| `vc:<claim>` | any claim of a presented, verified credential — `vc:country`, `vc:legalName`, … | **new** (generic form) |
| `odrl:spatial` | the standard ODRL spatial operand, mapped onto the subject's established country | **new**, optional sugar over `vc:country` |
| `dspace:membershipType` | membership asserted by a membership credential | exists on the DSP path |
| `dspace:scope` | the evaluation point a permission applies to; **the discriminator this project reads** | exists on the DSP path |

Operators in use: `odrl:eq`, `odrl:isAnyOf`, `odrl:hasPart`, `odrl:lt`, `http:isInPath`.

The `tmf:` operands other than `tmf:resource` and `tmf:resourceId` are evaluated by the PAP over the
forwarded `resource.entity` ([What the PDP receives](#what-the-pdp-receives)). This project extracts
and resolves nothing: since AP-09 every access decision belongs to the ODRL-PAP (wistefan on PR #20),
so the request carries no `catalog`, `category` or `relatedParty` field of its own, and mapping a
party id to a DID is the PAP's job.

## An entity restricted by a subject attribute

[UC-1](./USE_CASES.md#uc-1--an-entity-restricted-by-a-subject-attribute). Written
on the `ProductOffering` as the DSP access/contract pair, so one authoring step covers both paths.
The block is one entry of the offering's `productOfferingTerm` array.

```json
{
  "name": "edc:contractDefinition",
  "@schemaLocation": "https://raw.githubusercontent.com/wistefan/edc-dsc/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas/contract-definition.json",
  "accessPolicy": {
    "@context": [
      "http://www.w3.org/ns/odrl.jsonld",
      { "vc": "https://w3id.org/fiware/dsc/vc#", "dspace": "https://w3id.org/dspace/2024/1/" }
    ],
    "@type": "Offer",
    "odrl:uid": "https://mp-operation.org/policy/offering/k8s-eu/access",
    "assigner": "did:web:mp-operations.org",
    "permission": [
      {
        "action": "read",
        "dspace:scope": "catalog",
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
  },
  "contractPolicy": {
    "@context": [
      "http://www.w3.org/ns/odrl.jsonld",
      { "vc": "https://w3id.org/fiware/dsc/vc#", "dspace": "https://w3id.org/dspace/2024/1/" }
    ],
    "@type": "Offer",
    "odrl:uid": "https://mp-operation.org/policy/offering/k8s-eu/contract",
    "assigner": "did:web:mp-operations.org",
    "permission": [
      {
        "action": "use",
        "dspace:scope": "contract.negotiation",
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

**The `@schemaLocation` is mandatory.** `ProductOfferingTerm` has no policy fields, so
`accessPolicy` and `contractPolicy` are extensions. Without a `@schemaLocation` whose schema admits
them, the API rejects the term with `400` ("No additional properties are allowed without a
@schemaLocation"), and the body never names the offending key. The schema above is the one the DSC's
[DSP integration guide](https://github.com/FIWARE/data-space-connector/blob/main/doc/DSP_INTEGRATION.md#prepare-the-offering)
uses, pinned to commit `ef67c0f` of `wistefan/edc-dsc`; the guide links the moving `init` branch,
which served the same file on 2026-11-25. A deployment may host its own schema instead, as long as it admits both keys as objects. With
a schema that declares both keys as `{"type":"object"}`, the pair round-trips unchanged on every
storage ([AP-01 finding](./AP-01_FINDINGS.md)). No IT runs with the DSC schema itself.

The DSC [`contract-definition.json`](https://github.com/wistefan/edc-dsc/blob/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas/contract-definition.json) (at `ef67c0f`, fetched
2026-11-25) lists `accessPolicy` and `contractPolicy` as `required`. On
write the API validates only the term's extension keys against the schema, and only when there is at
least one. A term that points at it with exactly one of the two keys gets `400`; a term with neither
is accepted. The same applies to the term carrying the UC-2 contract policy below.

Two things worth stating plainly:

* **Restate the constraint on the contract policy.** Access and contract are separate decisions;
  a consumer who learned the offering id elsewhere is only stopped from ordering by the contract
  policy. Omitting it makes the restriction a visibility nicety, not a control.
* **`vc:country` reads a claim of the presented credential**, which an issuer asserted and the
  deployment's verifier checked. Reading the same value from a TMForum party record instead would be
  a weaker statement — the participant wrote it themselves — and is not part of this design.

The same constraint using the standard spatial operand, if the PDP implements the sugar:

```json
{ "action": "read", "dspace:scope": "catalog",
  "constraint": { "leftOperand": "odrl:spatial", "operator": "odrl:isAnyOf",
                  "rightOperand": [ "https://publications.europa.eu/resource/authority/country/DEU",
                                    "https://publications.europa.eu/resource/authority/country/AUT",
                                    "https://publications.europa.eu/resource/authority/country/CHE" ] } }
```

## Visible but not orderable

[UC-2](./USE_CASES.md#uc-2--visible-but-not-orderable). No access policy at all (or one that
permits everyone), and a contract policy that constrains membership. The term needs a
`@schemaLocation` like the UC-1 term. Under the DSC `contract-definition.json`, which requires both
keys, "no access policy" is not accepted: write a permit-all `accessPolicy`, or point the term at a
schema that does not require it.

```json
"contractPolicy": {
  "@context": [ "http://www.w3.org/ns/odrl.jsonld", "https://w3id.org/dspace/2024/1/context.json" ],
  "@type": "Offer",
  "odrl:uid": "https://mp-operation.org/policy/offering/browse-only/contract",
  "assigner": "did:web:mp-operations.org",
  "permission": [
    { "action": "use",
      "dspace:scope": "contract.negotiation",
      "constraint": { "leftOperand": "dspace:membershipType",
                      "operator": "eq",
                      "rightOperand": "FullMember" } }
  ]
}
```

This is byte-for-byte the shape the DSP path already uses
([the DSC's DSP integration guide](https://github.com/FIWARE/data-space-connector/blob/main/doc/DSP_INTEGRATION.md#prepare-the-offering)) — which is the point.

The parity holds for contract policies that read only the subject (`dspace:membershipType`, `vc:*`),
like this one. On the TMF path the resource at `contract.negotiation` is the order or quote being
created, on the DSP path it is the offering. A contract policy that reads `tmf:resource` or
`tmf:resourceId` would decide differently on the two paths, so this project refuses every order or
quote write (`POST`, a `PATCH` that adds the offering, or a `PATCH` that changes `relatedParty`)
that such a policy governs, without asking the PDP: `tmf:resource eq product-offering` permits a DSP
negotiation and blocks ordering and quoting through TMF.

## A catalog restricted to a named partner

[UC-3](./USE_CASES.md#uc-3--a-private-catalog-for-a-named-partner). Carried on the `Catalog` as a
top-level `accessPolicy` extension; TMF620 gives `Catalog` no characteristic array, so the catalog
names a `@schemaLocation` whose schema admits an object `accessPolicy`. Nothing is registered at the
PDP. Assignee-based rather than constraint-based, because the audience is enumerated rather than
described. The body of `POST /catalog` (or of a `PATCH` on an existing catalog):

```json
{
  "name": "Partner Preview",
  "@schemaLocation": "https://mp-operation.org/schemas/entity-access-policy.json",
  "category": [ { "id": "urn:ngsi-ld:category:preview" } ],
  "accessPolicy": {
    "@context": { "odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/" },
    "@id": "https://mp-operation.org/policy/catalog/partner-preview/access",
    "odrl:uid": "https://mp-operation.org/policy/catalog/partner-preview/access",
    "@type": "odrl:Policy",
    "odrl:permission": {
      "odrl:assigner": { "@id": "did:web:mp-operations.org" },
      "odrl:assignee": { "@id": "did:web:fancy-marketplace.biz" },
      "dspace:scope": "catalog",
      "odrl:action": { "@id": "odrl:read" }
    }
  }
}
```

The schema at `@schemaLocation` only has to admit the property, for example:

```json
{ "$schema": "https://json-schema.org/draft/2020-12/schema", "type": "object", "properties": { "accessPolicy": { "type": "object" } } }
```

Without a schema there, a catalog carrying `accessPolicy` is rejected with `400`. The same schema
serves a `Category`.

The same policy decides the catalog, every category in it and every offering in those categories,
each time with the entity being read as `resource`. So it names no `odrl:target` refinement on
`tmf:resource` or `tmf:resourceId`: one pinned to the catalog would deny every offering it is meant
to admit. An offering or category is in the catalog through any link, held by either side
(`ProductOffering.category` or `Category.productOffering`, `Category.parentId` or the parent's
`subCategory`, `Catalog.category`): an offering listed only in a category's `productOffering`
inherits the policy too. A `Category` carries its policy the same way. An offering may sit at
most 7 category levels below its catalog (8 links, counting the one to the catalog); anything deeper
is denied, also under `fail-open: true`.

## A visibility policy on a service specification

[UC-6](./USE_CASES.md#uc-6--a-restriction-inherited-from-a-shared-service-specification). Note the
container names — `specCharacteristic` / `characteristicValueSpecification` on a
`ServiceSpecification`, not the product's `productSpecCharacteristic` /
`productSpecCharacteristicValue`. Getting this wrong is the most common authoring mistake
([COMPOSED_SPECIFICATIONS.md](https://github.com/FIWARE/data-space-connector/blob/main/doc/deployment-integration/roles/provider/COMPOSED_SPECIFICATIONS.md#the-container-names-differ)).

```json
{
  "name": "M&P K8S Cluster API (EU only)",
  "version": "1.0.0",
  "lifecycleStatus": "ACTIVE",
  "specCharacteristic": [
    {
      "id": "visibility",
      "name": "Who may see products built from this API",
      "valueType": "authorizationPolicy",
      "characteristicValueSpecification": [
        {
          "isDefault": true,
          "value": {
            "@context": { "odrl": "http://www.w3.org/ns/odrl/2/",
                          "vc": "https://w3id.org/fiware/dsc/vc#",
                          "dspace": "https://w3id.org/dspace/2024/1/" },
            "@id": "https://mp-operation.org/policy/service/k8s-eu/visibility",
            "odrl:uid": "https://mp-operation.org/policy/service/k8s-eu/visibility",
            "@type": "odrl:Policy",
            "odrl:permission": {
              "odrl:assigner": { "@id": "did:web:mp-operations.org" },
              "dspace:scope": "catalog",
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
      ]
    }
  ]
}
```

Give every policy its own `odrl:uid`. Two different policies claiming one uid fail the resolution
([UC-6](./USE_CASES.md#uc-6--a-restriction-inherited-from-a-shared-service-specification)), exactly
as they fail order activation in the surrounding deployment today.

## The owner keeps reading its own entity

[UC-7](./USE_CASES.md#uc-7--a-provider-manages-its-own-restricted-entity). There is no local owner
exemption: a provider that should keep seeing (and fixing) its restricted entity says so in the
policy. The permission is an `odrl:or` of the business constraint and a `tmf:relatedParty` clause
that holds when the caller is the entity's provider:

```json
{
  "@context": [
    "http://www.w3.org/ns/odrl.jsonld",
    { "vc": "https://w3id.org/fiware/dsc/vc#", "tmf": "https://w3id.org/fiware/tmf#", "dspace": "https://w3id.org/dspace/2024/1/" }
  ],
  "@type": "Offer",
  "odrl:uid": "https://mp-operation.org/policy/specification/compute/access",
  "assigner": "did:web:mp-operations.org",
  "permission": [
    {
      "action": "read",
      "dspace:scope": "catalog",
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

## Scoping: which permission is evaluated where

`dspace:scope` is the discriminator that lets one `authorizationPolicy` characteristic list carry
both kinds of rule without ambiguity:

| `dspace:scope` | Read by | Governs |
|---|---|---|
| `catalog` | **this project**, and the EDC connector for the DSP catalog | whether the resource is visible |
| `contract.negotiation` | **this project**, and the EDC connector for DSP negotiation | whether it can be ordered / negotiated |
| `transfer.process` | the EDC connector only | whether a DSP transfer proceeds |
| *(absent)* | the surrounding deployment, at order activation | the purchased data service — ignored by this project |

A permission with no scope therefore keeps exactly the meaning it has today, and this project
ignores it. That is what makes the feature additive rather than a migration.

Only the rules at the asked scope are sent: the resolved policy keeps its policy-level keys
(`@context`, `@type`, `odrl:uid`, …), but each of `permission`, `prohibition` and `obligation` keeps
only the rules that declare that scope, and a rule key left empty is dropped.

The uid is read from a key that expands to `odrl:uid`, else from `@id`, or from a bare `uid` under
the `odrl.jsonld` context, as a string, `{"@id": …}` or a one-element list. The scope is read only
from a key directly on a top-level rule that expands to exactly `https://w3id.org/dspace/2024/1/scope`
(`dspace:scope` or the full IRI), as a string, `{"@value": …}` or a one-element list. A scope anywhere
else, under another IRI or as a `leftOperand` makes the policy unreadable, and `fail-open` decides.

## What the PDP receives

For reference when writing or debugging policy rules — this project sends the same request shape the
Dataspace Protocol side sends
([the DSC's DSP integration guide](https://github.com/FIWARE/data-space-connector/blob/main/doc/DSP_INTEGRATION.md#policy-context-what-the-pap-receives)),
plus `resource.entity` and `subject.token`. See
[ARCHITECTURE.md § The PDP contract](./ARCHITECTURE.md#the-pdp-contract). The request below is
observed output, not hand-written: `resource.entity` is the real-mapper render of a
`ProductSpecification` (`product-catalog/src/test/resources/access-policy/product-specification-resource-entity.json`,
asserted by `ProductSpecificationResourceViewTest`; `AccessPolicyOwnerExemptionIT` asserts that the
entity the PDP receives equals the `GET` body), and the envelope with
`subject.token` is `access-policy/src/test/resources/pdp/validation-request-full.json`.

```json
{
  "policy": { "…the resolved policy, expanded JSON-LD…" },
  "jsonInput": {
    "payload": {
      "scope": "catalog",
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

`resource.entity` is the TMF resource as `GET /<resource>/{id}` returns it without `fields`: TMF
names (`@referredType`, `@schemaLocation`), extension fields such as `region` as top-level keys.
**Any field visible there is visible to the policy**, and the caller's `?fields=` never cuts it.
`subject.token` is the bearer token as presented, sent only once it passed validation. A request
without a token, or with a rejected one, carries neither `token` nor `identity` and is decided as
anonymous.

At `contract.negotiation` (action `use`) the policy is still the offering's contract policy, but the
resource is the order or quote being written, in its TMF format: on `POST` as `POST` answers it, on
`PATCH` the patch body. The offering
appears only as the reference in an item, directly or inline on the product:

```json
"payload": {
  "scope": "contract.negotiation",
  "protocol": "tmf",
  "action": "use",
  "resource": {
    "type": "product-order",
    "id": "urn:ngsi-ld:product-order:7",
    "entity": {
      "id": "urn:ngsi-ld:product-order:7",
      "productOrderItem": [
        { "id": "item-1", "action": "add",
          "productOffering": { "id": "urn:ngsi-ld:product-offering:42" } }
      ]
    }
  }
}
```

An order or quote referencing several offerings sends each offering's policies with the same whole
order, and nothing says which item the policy came from.

**That resource is caller-supplied.** Every field of the order — `relatedParty`, the items, the
prices — is what the caller put in the request body; reference validation only checks that a
referenced entity exists. A contract policy must therefore decide on the subject alone (`vc:*`,
`dspace:membershipType`): a caller can name its own organization `provider` on its order, so the
owner exemption of [The owner keeps reading its own entity](#the-owner-keeps-reading-its-own-entity)
does not carry over to contract policies. The API enforces this: a contract policy it cannot prove
subject-only (`odrl:target`, `tmf:relatedParty`, `tmf:resource`, `tmf:resourceId`, an item field,
any unknown operand) is denied at `contract.negotiation` without asking the PDP, also under
`fail-open: true`, and a `WARN` names its uid.

`protocol` is `"tmf"` from this project and `"dsp"` from the EDC connector. A policy that ignores it — which is almost
every policy — is enforced identically on both paths, except a `contract.negotiation` policy that
reads the resource (`tmf:resource`, `tmf:resourceId`, an item field): its resource is the order or
quote here and the offering on the DSP path ([Visible but not orderable](#visible-but-not-orderable)),
so this project denies it outright. A `catalog` policy that reads `protocol` can deliberately
differ, and the difference is then visible in the policy text rather than hidden in deployment
configuration. At `contract.negotiation` a `protocol` operand is not provably subject-side, so this
project denies such a policy too.
