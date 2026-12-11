# Finding: the policy round-trip

Whether a policy survives the entity round-trip on each carrier and storage. The policy is not a field of
the domain class: it survives only in `Entity.additionalProperties`, so a carrier reads it from there.

> **Since [AP-11](./DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)** every governed entity
> carries one top-level `accessPolicy` under
> [`tmf-access-policy.json`](../../extension-schemas/tmf-access-policy.json), which requires nothing, so the
> `required` defect below is resolved for it. The term's `accessPolicy` and the `authorizationPolicy`
> characteristic are legacy visibility bindings, and `contractPolicy` is no longer read. The top-level binding
> round-trips byte-equal on every storage (`ProductOfferingPolicyRoundTripIT`,
> `ServiceSpecificationPolicyRoundTripIT`). The finding below is kept as measured.

**Verdict.** Every carrier **preserves** the policy on every storage (except the offering term on
scorpio, see the correction below), at the API, on a store read
through the storage port, on a list read through it (a listed item is decided on the listed object)
and on an `entities`-cache hit (Redis included). The one condition is on the
offering term: it must carry a `@schemaLocation` whose schema admits `accessPolicy`/`contractPolicy`.
Without one, the API rejects the term with `400`, so nothing is silently dropped. No carrier is
dropped, and [AP-2](./DECISIONS.md#ap-2--read-the-policies-the-entities-already-carry) stands
unchanged.

**Correction (2026-12).** Re-running these ITs against Scorpio `java-5.0.3`, plain and with Redis, shows
the offering term's policy coming back **lossy** at every level, although the original run saw it
preserved: Scorpio compacts the single-element `permission` array to an object, on reads by id and list reads alike. The
JSON-LD meaning is unchanged. Since AP-11 the PDP receives the body as stored, so the PDP, like any other
consumer that reads the policy as plain JSON, must accept both shapes. The observed shape is pinned in
`offering-term-with-schema-{accessPolicy,contractPolicy}-observed-scorpio.json`.

**List reads.** A list read through the port (`findEntities`, plain and polymorphic) returns
the same policy as a read by id, on every run, including Scorpio's lossy term. A list therefore decides a
listed item on the listed object, with no re-read by id.

| Carrier | Verdict |
|---|---|
| `ProductOffering.productOfferingTerm[]`, `accessPolicy`/`contractPolicy` | preserved **with** a term `@schemaLocation` (lossy on scorpio, see the correction); rejected (`400`) without one |
| `ProductSpecification.productSpecCharacteristic[].productSpecCharacteristicValue[].value` | preserved everywhere |
| `ServiceSpecification.specCharacteristic[].characteristicValueSpecification[].value` | preserved everywhere |

## How it was measured

* Tests:
  * [`ProductOfferingPolicyRoundTripIT`](../../product-catalog/src/test/java/org/fiware/tmforum/productcatalog/ProductOfferingPolicyRoundTripIT.java)
    covers the offering term and the product specification.
  * [`ServiceSpecificationPolicyRoundTripIT`](../../service-catalog/src/test/java/org/fiware/tmforum/servicecatalog/ServiceSpecificationPolicyRoundTripIT.java)
    covers the service specification.
  * Each case pins its outcome per run and level, so a change in behaviour fails the test.
* Payloads are taken verbatim from [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md):
  * the UC-1 term as it read before this finding corrected it, without `@schemaLocation`
    ([`uc1-product-offering-term.json`](../../access-policy/src/test/resources/access-policy/uc1-product-offering-term.json)).
    `OFFERING_TERM_WITH_SCHEMA` adds the test schema to it;
  * the UC-6 service specification ([`uc6-service-specification.json`](../../service-catalog/src/test/resources/access-policy/uc6-service-specification.json));
  * the UC-6 policy object placed in a product specification characteristic
    ([`uc6-policy.json`](../../product-catalog/src/test/resources/access-policy/uc6-policy.json)),
    because the examples have no product-spec case.
* Each case is checked at five levels:
  * **API**: the raw `GET /{id}` body, read as a string and not through the generated VOs.
  * **Store read**: `EntityReadRepository.get(id, <DomainClass>)`, after the `entities` cache entry
    for the id is invalidated.
  * **Cached read**: the same call again, once the entry is confirmed to be in the cache. This level
    exists on orion-ld and scorpio only. The PostgreSQL adapter does not read through the cache.
  * **List read**: `EntityReadRepository.findEntities(0, 1, <DomainClass>, null, id, type)`, which must
    list exactly the created entity. On NGSI-LD a list is a `queryEntities` call and never reads the
    `entities` cache, so there is no cached list level.
  * **Polymorphic list read**: the same through `findEntitiesPolymorphic`.
* Equality is Jackson `JsonNode.equals` between the request subtree and the response or domain
  subtree. Key order and whitespace are ignored. Array order, value types, `@`-prefixed keys and URL
  strings must match exactly.
* Runs: `orion-ld`, `scorpio`, `postgresql` (each with the in-memory cache), plus `orion-ld+redis` and
  `scorpio+redis`. `general.escape-forbidden-characters` stayed at its default, `true`.

## Outcome matrix

`P` preserved, `L` lossy, `R` rejected with `400`, `–` level not reached. The dropped outcome did not
occur. The columns are the runs: orion-ld (OL), scorpio (SC), postgresql (PG), and the two Redis runs.

| Case | Level | OL | SC | PG | OL+redis | SC+redis |
|---|---|---|---|---|---|---|
| `OFFERING_TERM_VERBATIM` (UC-1 as documented) | API | R | R | R | R | R |
| `OFFERING_TERM_WITH_SCHEMA` (UC-1 + `@schemaLocation`) | API | P | L | P | P | L |
| | store read | P | L | P | P | L |
| | cached read | P | L | – | P | L |
| | list read | P | L | P | P | L |
| | polymorphic list read | P | L | P | P | L |
| `PRODUCT_SPEC_CHARACTERISTIC_VALUE` | API | P | P | P | P | P |
| | store read | P | P | P | P | P |
| | cached read | P | P | – | P | P |
| | list read | P | P | P | P | P |
| | polymorphic list read | P | P | P | P | P |
| `PRODUCT_SPEC_WRONG_CONTAINER` | API | R | R | R | R | R |
| `SERVICE_SPEC_CHARACTERISTIC_VALUE` | API | P | P | P | P | P |
| | store read | P | P | P | P | P |
| | cached read | P | P | – | P | P |
| | list read | P | P | P | P | P |
| | polymorphic list read | P | P | P | P | P |
| `SERVICE_SPEC_WRONG_CONTAINER` | API | R | R | R | R | R |
| `SERVICE_SPEC_WRONG_CHARACTERISTIC_CONTAINER` | API | R | R | R | R | R |

The offering-term rows hold for `accessPolicy` and `contractPolicy` separately.

What the payloads put at risk, and what survived:
* `@context` as an array that mixes a URL and an object (UC-1), and as a bare object (UC-6).
* `@id`, `@type` and `@value` keys.
* Single-element arrays (`permission` in UC-1). Scorpio compacts them in the offering term (see the
  correction).
* A single permission object that is not wrapped in an array (`odrl:permission` in UC-6). No backend
  wrapped it.
* `did:web:` and `https://` strings.

Apart from that compaction, all of these round-trip unchanged on every run, including after
`EntityVOSerializer` on a Redis hit.

## The accessor paths for `PolicyCarrier`

| Carrier | Accessor on the object `EntityReadRepository.get` returns |
|---|---|
| Offering term | `ProductOffering.getProductOfferingTerm().get(i).getAdditionalProperties()`: a `List<UnmappedProperty>`. Select by `getName()` equal to `accessPolicy` or `contractPolicy`, then take `getValue()` |
| Product spec | `ProductSpecification.getProductSpecCharacteristic().get(i).getProductSpecCharacteristicValue().get(j).getTmfValue()` |
| Service spec | `ServiceSpecification.getSpecCharacteristic().get(i).getCharacteristicValueSpecification().get(j).getTmfValue()` |

* **Both specification carriers end at one holder,**
  [`org.fiware.tmforum.service.CharacteristicValueSpecification`](../../service-shared-models/src/main/java/org/fiware/tmforum/service/CharacteristicValueSpecification.java)`.getTmfValue()`.
  `ProductSpecificationCharacteristic` imports the service class. The similarly named
  `org.fiware.tmforum.productcatalog.domain.CharacteristicValueSpecification` in `product-catalog` is
  not on this path. One value accessor
  therefore serves both specification types, and only the walk down to the holder differs.
  `ProductOfferingTerm` (in `product-shared-models`) has no policy field of its own.
* **Unwrapping.**
  * `UnmappedProperty.getValue()` and `getTmfValue()` are untyped `Object`s that hold the
    deserialised JSON tree.
  * Convert them with `ObjectMapper.valueToTree`/`convertValue`, as the ITs do, and do not cast to a
    concrete type.
  * No re-wrapping of compacted arrays and no `@context` re-expansion is needed. The value is
    JSON-equal to what the provider wrote.
  * A characteristic is a policy carrier when its `valueType` is `authorizationPolicy`. The value
    container can hold several entries, so iterate over them.
* **The domain object is the unreshaped store shape.** On the API path, `BaseMapper.coerceToSchema`
  reshapes additional properties to the term's schema. The domain object the port returns does not go
  through `BaseMapper`. A `PolicyCarrier` therefore sees what was stored, even when a schema would
  change the API rendering.

## What a provider must write

* **Offering term:** a `@schemaLocation` on the `productOfferingTerm` entry, pointing to a schema that
  admits `accessPolicy` and `contractPolicy` as objects. This is the same rule as for every other
  extension in this project (`ValidatingDeserializer`, `BaseMapper`). The Dataspace Protocol side
  already writes the term this way: the DSC's
  [DSP integration guide](https://github.com/FIWARE/data-space-connector/blob/main/doc/DSP_INTEGRATION.md#prepare-the-offering)
  points it at `contract-definition.json` (on the moving `init` branch; the examples now pin
  commit [`ef67c0f`](https://github.com/wistefan/edc-dsc/blob/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas), which served the same file on 2026-11-25). Only the UC-1 example lacked it, and
  [POLICY_EXAMPLES.md](./POLICY_EXAMPLES.md#an-entity-restricted-by-a-subject-attribute) is corrected.
  The ITs use the minimal test schema `product-offering-term-policy-schema.json` from
  [`static-fileserver.yaml`](../../k3s/schema-provider/static-fileserver.yaml), which declares both
  keys as `{"type":"object"}` and nothing else.
* **Admitting is not enough when the schema requires.** `ValidatingDeserializer.deserialize`
  validates only the extension keys (what is left after the known VO fields and `@type` are
  removed) against the schema, `required` included, and skips validation when there are none.
  `contract-definition.json` at `ef67c0f` requires both `accessPolicy` and `contractPolicy`, so a term that
  points at it with exactly one of them gets `400`; a term with neither is accepted. A UC-2 term
  ("no access policy") must then carry a permit-all `accessPolicy`, or the deployment must host a
  schema that does not require it. Because the known fields never reach the validator, a schema
  that lists a standard term field (`name`, `description`, …) under `required` rejects every term
  that carries an extension key. **Resolved by AP-11** for this project: the top-level `accessPolicy` points at
  `tmf-access-policy.json`, which requires nothing, so a provider can write a policy, or none, on its own. The
  term pair, and `contract-definition.json`'s `required`, concern only the connector now.
* **Specifications:** nothing beyond the documented examples, as long as the container names match the
  type. The values need no schema.
* **The term rejection does not name the key.** A term without `@schemaLocation` gets `400` with
  `No additional properties are allowed without a @schemaLocation` and the Jackson reference chain
  `ProductOfferingCreateVO["productOfferingTerm"]`. The body never says `accessPolicy`, so the
  documentation has to say it.

## Wrong containers

Every wrong-container case is rejected with `400` on every run. None of them is stored and silently
dropped.

| Case | Request | Response body contains |
|---|---|---|
| `PRODUCT_SPEC_WRONG_CONTAINER` | `characteristicValueSpecification` inside `productSpecCharacteristic[]` | the unknown-property message, chain `ProductSpecificationCreateVO["productSpecCharacteristic"]` |
| `SERVICE_SPEC_WRONG_CONTAINER` | `productSpecCharacteristicValue` inside `specCharacteristic[]` | the unknown-property message, chain `ServiceSpecificationCreateVO["specCharacteristic"]` |
| `SERVICE_SPEC_WRONG_CHARACTERISTIC_CONTAINER` | `productSpecCharacteristic` at the top level of a service specification | the unknown-property message, and from schema validation `Additional properties not allowed: [productSpecCharacteristic]` |

Only a wrong top-level key is named in the response. A wrong nested container shows up only as the
reference chain to its parent.

## Not covered

* **`ProductOfferingPrice.productOfferingTerm`**, which is a second term carrier and is not tested.
* **PATCH**: both a policy written by PATCH and a PATCH that replaces or removes one.
* **Redis on postgresql.** The PostgreSQL adapter does not read through the `entities` cache, so there
  is no cached level to test.
* **A real-world term schema.** No IT runs with the DSC's
  [`contract-definition.json`](https://github.com/wistefan/edc-dsc/blob/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas/contract-definition.json). Reading it and
  [`policy.json`](https://github.com/wistefan/edc-dsc/blob/ef67c0f64b47e8097f3cb4dc806df5aba95ec089/schemas/policy.json) at commit `ef67c0f` (fetched 2026-11-25):
  * it gives each key as `{"$ref": "policy.json"}` with no `type`. `BaseMapper.coerceToSchema` only
    acts on a `type` and does not follow `$ref`, so the API response is not reshaped;
  * `policy.json` declares only `permissions: {"type":"array"}`, has no `required` and allows
    additional properties, so the UC-1 policy (`permission`, singular) validates;
  * the constraint that does bite is the `required` pair (see
    [What a provider must write](#what-a-provider-must-write)).
* **A policy without an explicit `@context`**, and characteristics whose `valueType` is not
  `authorizationPolicy`.

## Reproducing

```bash
mvn install -pl product-catalog,service-catalog -am -DskipTests -DskipITs
mvn integration-test -pl product-catalog -Dit.test=ProductOfferingPolicyRoundTripIT -DskipTests -Dbroker=<orion-ld|scorpio|postgresql> [-Dcache=redis]
mvn integration-test -pl service-catalog -Dit.test=ServiceSpecificationPolicyRoundTripIT -DskipTests -Dbroker=<orion-ld|scorpio|postgresql> [-Dcache=redis]
```

Run `mvn clean` on the module between runs. Otherwise the K3S cluster from the previous run is reused.
If the host's DNS server lies in K3S's default service range `10.43.0.0/16`, the cluster cannot pull
images; move that range with `-Dk3s.serviceCidr=10.96.0.0/16 -Dk3s.clusterDns=10.96.0.10`.
