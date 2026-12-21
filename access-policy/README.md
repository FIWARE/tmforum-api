# access-policy

Optional per-entity access control for the TMForum APIs. With it enabled, every read of a governed entity made for
an HTTP caller is decided by an external Policy Decision Point (PDP), over the ODRL policies the entity (and what it
is composed of or listed in) carries. A denied read looks like a missing entity. The module is inert when off: with
`access-policy.enabled` unset or `false` none of its beans exist, so nothing is decided, cached or logged.

The module sits below `common` (enforcer rule `below-common`: it may depend on `storage-api` only), and `common`
depends on it, so every API module has it on the classpath. The design, its trade-offs and the policy vocabulary are
in [doc/access-policies](../doc/access-policies/README.md), mainly [ARCHITECTURE.md](../doc/access-policies/ARCHITECTURE.md)
and [POLICY_EXAMPLES.md](../doc/access-policies/POLICY_EXAMPLES.md). The Javadoc of the classes is the contract.
This file is only a map of it.

## Enabling it

A minimal working configuration. The PDP is typically the ODRL-PAP, the token issuer the VCVerifier:

```yaml
access-policy:
  enabled: true
  mode: observe                  # start here, see below
  pdp:
    url: http://odrl-pap:8080
  jwt:
    jwks-uri: https://verifier.example.org/.well-known/jwks
    issuer: https://verifier.example.org
    audience: tmforum-api
```

`jwt.audience` is required: without it, a token the same issuer minted for another relying party is accepted
here. `jwt.jwks-uri` must be `https` unless its host is loopback, because whoever can alter that network path can
substitute the signing keys and mint any identity. The guard fails the start on either.

> **Switching the feature on hides nothing by itself.** `default-decision` is `allow`, so an entity that carries
> no `accessPolicy` stays readable by everyone, anonymous callers included; only entities that carry a policy are
> decided by the PDP. That keeps an existing deployment working when the feature is switched on, and it means a
> governed type is *not* locked down until its entities carry policies. To make a missing policy a denial instead,
> set `default-decision: deny` — and `default-decision-use: deny` for ordering and quoting — which hides every
> entity nobody has written a policy for yet.

The PDP must answer `POST {pdp.url}{pdp.path}` with `200 {"allow": true|false, "explanation": ["…"]}`; any other
answer counts as a PDP failure. The request shape is in
[ARCHITECTURE.md § The PDP contract](../doc/access-policies/ARCHITECTURE.md#the-pdp-contract). Policies are not
registered at the PDP, they travel with the entity. Every governed entity (`ProductOffering`, `ProductSpecification`,
`ServiceSpecification`, `Catalog`, `Category`) carries at most one ODRL policy as a top-level `accessPolicy`, under a
`@schemaLocation` that is, or `allOf`s, `tmf-access-policy.json`
([Hosting the schema](../doc/access-policies/README.md#hosting-the-schema)). Without one the write answers `400`.
The PDP is asked with action `read` (visible) or `use` (orderable). A term's `contractPolicy` is not read. A term's
`accessPolicy` and the `authorizationPolicy` characteristic are still read at `read` only while `legacy-bindings` is
on (deprecated). An entity without a policy is decided by `default-decision` (default `allow`; at `use`,
`default-decision-use` when set), so an observe run against unpoliced entities logs no would-be drop. See
[POLICY_EXAMPLES.md](../doc/access-policies/POLICY_EXAMPLES.md#an-entity-restricted-by-a-subject-attribute).

The feature needs three caches. `DecisionCache`, `CursorMemo` and `CompositionCache` are eager and fail the boot
with `No cache configured for name: <cache>` when theirs is missing, whatever `cursor-memo.enabled` says. In the
`in-memory` profile:

```yaml
micronaut:
  caches:
    decisions:
      maximumSize: 10000
      expire-after-write: ${access-policy.decision-ttl:60s}
    cursor-memo:
      maximumSize: 10000
      expire-after-write: ${access-policy.cursor-memo.ttl:60s}
    # one node per governed entity plus the container index: keep maximumSize well above max-container-scan
    policy-compositions:
      maximumSize: 10000
      expire-after-write: ${access-policy.decision-ttl:60s}
```

In the `redis` profile the same three go under `redis.caches`, without `maximumSize` and each with
`value-serializer: io.micronaut.jackson.serialize.JacksonObjectSerializer`. Every module's
`src/{main,test}/resources/application-{in-memory,redis}.yaml` already declares them, e.g.
[product-catalog](../product-catalog/src/test/resources/application-in-memory.yaml).

**On an NGSI-LD broker, the count header must arrive.** The container index checks every scan against the broker's
total, so `general.countHeader` (env `GENERAL_COUNT_HEADER`) must name the header the broker sends,
`NGSILD-Results-Count` for Orion-LD and Scorpio. Every module's `application.yaml` sets it; an empty override (e.g. a
blank Helm value) fails the boot in `common`'s
[AccessPolicyCountHeaderGuard](../common/src/main/java/org/fiware/tmforum/common/configuration/AccessPolicyCountHeaderGuard.java).
A broker or proxy that does not send the header is only caught at read time: the index never loads, and every
offering and category in a catalog answers `404`, also under `fail-open: true`
([ARCHITECTURE § Defaults and failure modes](../doc/access-policies/ARCHITECTURE.md#defaults-and-failure-modes)).
PostgreSQL needs nothing.

**Migrate observe-first.** In `mode: observe`, reads by id and the contract check ask the PDP exactly as in
`enforce`. A list is decided only over the one page storage returns: no refill, no `exact` count scan, no cursor
memo. So do not size PDP load or `max-scan` from an observe run, because `enforce` asks more. Nothing is filtered or refused: every would-be drop is
logged once at `INFO` (type, id, subject or `anonymous`, decision source, policy uid, reason), and recorded by the
audit when `audit.enabled` is on. Read those lines for the callers that do not forward a user token (see
[What it does not protect](#what-it-does-not-protect)), give them tokens and write the policies that permit them,
then switch to `enforce`.

## Configuration reference

All keys are below `access-policy` and bound to [AccessPolicyProperties](src/main/java/org/fiware/tmforum/accesspolicy/AccessPolicyProperties.java).
Durations need a unit (`60s`).

| Key | Default | What it does |
|---|---|---|
| `enabled` | `false` | Switches the feature; only lowercase `true`/`false` are accepted. |
| `mode` | `enforce` | `observe` decides, logs and audits but filters and refuses nothing. |
| `default-decision` | `allow` | Decision for an entity that carries no policy; `allow` costs no PDP call. |
| `default-decision-use` | unset | Decision at `use` (order, quote) for an offering that carries no policy; unset uses `default-decision`. `deny` fails safe while orders gated by bindings no longer read are moved to top-level policies. |
| `total-count` | `exact` | `X-Total-Count` of a filtered list: `exact` (becomes `omit` past `max-scan`), `omit`, or `upstream` (the unfiltered count, leaks the hidden set's size; warned at boot). |
| `max-scan` | `2000` | Storage entities one list request may read to refill a page or count; a page it cannot fill answers `400`. |
| `overfetch-factor` | `4` | Multiple of the remaining page read per storage call while refilling. |
| `max-window` | `1000` | Largest window of one storage call; keep it at or below 1000 on Orion-LD and Scorpio. |
| `max-concurrent-lists` | `32` | Decided lists in flight per process; one more answers `503` in `enforce`. |
| `max-concurrent-lists-per-subject` | `4` | Decided lists in flight per identity; one more answers `503` in `enforce`. Anonymous callers are keyed by client address, which is only as trustworthy as the proxy setting the forwarding header; without one, all anonymous lists share these slots. |
| `max-container-scan` | `5000` | Catalogs plus categories the container index may scan; past it every contained offering and category is denied. |
| `max-contract-offerings` | `100` | Distinct offerings one order or quote write may reference; more answer `400`. |
| `max-references` | `1000` | Ids the reference checks of one request may name in total; more answer `400`. |
| `additional-governed-types` | `[]` | NGSI-LD types a third-party `PolicyCarrier` governs; every module of the deployment must list them. |
| `index-load-timeout` | `60s` | Longest load of the container index; raise it with `max-container-scan`. |
| `decision-ttl` | `60s` | Lifetime of a cached PDP decision (also capped by the token's expiry). |
| `fail-open` | `false` | Whether a PDP call without a verdict, or an unreadable policy, permits. |
| `legacy-bindings` | `true` | Deprecated. Reads a term's `accessPolicy` and the `authorizationPolicy` characteristic as visibility policies, at `read` only. Warned at boot while on; set to `false` once `migrate-access-policies` has run. |
| `pdp.url` | none | Absolute base URL of the PDP. Alternatively set `micronaut.http.services.pdp.url(s)`, never both. |
| `pdp.path` | `/validate` | Decision endpoint below the PDP's base URL. |
| `pdp.timeout` | `2s` | Timeout of one decision request. |
| `pdp.request-scopes` | `{}` | A scope string per action (`read`, `use`) sent to the PDP, for a PAP whose rules are keyed on scope. An action without an entry is sent without scope. |
| `pdp.matches-action` | `true` | Whether the PDP answers a request with action `a` only from rules whose action is `a` or broader; while `true`, an order or quote is refused, without asking the PDP, only for a policy whose `use`-applicable rules may constrain the caller-written resource. Set `false` for a PDP that ignores action: every rule is then checked, `read` rules included, so a `read` rule's owner clause or `odrl:target` makes the offering unorderable. |
| `resource-constraints.*` | see [ARCHITECTURE.md](../doc/access-policies/ARCHITECTURE.md) | `subject-side-operands`, `subject-side-namespaces`, `prefixes` and `trusted-remote-contexts`: the vocabulary used to decide whether a policy constrains only the caller. A set value replaces the default whole; an entry that is not an absolute http(s) IRI fails the boot. |
| `jwt.jwks-uri` | none | Where the token signing keys are published; required, a non-https URI is warned about. |
| `micronaut.http.services.jwks.*` | unset | Http client of the key-set fetch alone (`proxy-type`, `proxy-address`, `ssl.*`, timeouts); `proxy-type: direct` also drops a default-client proxy (this holds for every named client of every module, `pdp` and `notifications` included, whether or not access-policy is enabled). A service that sets its own `proxy-address` still inherits the default `proxy-username`/`proxy-password`, so set or override those too. Without any such key the fetch uses `micronaut.http.client.*`; with one, it inherits those settings except that a `ssl.*` key replaces the whole default `ssl` block. `url`, `urls` and `path` fail the boot while enabled, the endpoint is `jwt.jwks-uri`. |
| `jwt.issuer` | none | Expected `iss`; required. |
| `jwt.audience` | unset | Expected `aud`; unset skips the check and is warned about. |
| `jwt.identity-claim` | `verifiableCredential.issuer` | Claim path that identifies the subject. |
| `audit.enabled` | `false` | Writes each decision to the audit sink; read per call. |
| `audit.list-detail` | `summary` | Per-entity records of a list besides its summary: `summary`, `denied` or `all`. |
| `audit.queue-capacity` | `10000` | Records waiting for the sink; a record past it is dropped and counted. |
| `cursor-memo.enabled` | `true` | Lets a sequential page resume from a memoised storage offset; read per call. |
| `cursor-memo.ttl` | `60s` | Longest age of a memoised prefix, never beyond `decision-ttl`. |

[AccessPolicyConfigurationGuard](src/main/java/org/fiware/tmforum/accesspolicy/AccessPolicyConfigurationGuard.java)
fails the boot on a value that does not convert (Micronaut would otherwise bind a misspelt boolean as `false`), on
a bound below 1, and, while enabled, on a missing or malformed `jwt.jwks-uri`/`jwt.issuer`, on no PDP endpoint or two
of them, on a `micronaut.http.services.jwks` endpoint, on a non-positive timeout or memo ttl, and on a
`resource-constraints` entry that is not an absolute http(s) IRI. It also fails the boot on removed keys, so a leftover cannot be
dropped silently: `owner-exempt`, `anonymous-decision`, `bypass-unauthenticated`, `bypass-roles` and `bypass-subjects`
(the PDP decides every caller, an owner exemption is a rule in the policy) and `derive-catalog-visibility` (a
catalog's visibility follows its own `accessPolicy` only). Governed types are not configurable beyond
`additional-governed-types`: which entity carries which policy is part of the TMForum model.

## How a request is decided

| Class | Role |
|---|---|
| `SubjectResolutionFilter`, `BearerTokenValidator` | Turn the bearer token into a `Subject`. A missing or invalid token never fails the request: the caller is *anonymous*. |
| `PolicyEnforcingEntityRepository` | The `@Primary` decorator of the storage port around the `@StorageAdapter` delegate. `get` returns empty on deny, so the controller answers `404` like a genuine miss. `findEntities`/`findEntitiesPolymorphic` refill pages through `PageRefill` within `max-scan`, compute `total-count`, resume through `CursorMemo` and are admitted by `ListSlots`. |
| `PolicyEnforcingReferenceReadRepository` | The `@Primary` decorator of `ReferenceReadRepository`: a reference to an entity the caller may not read resolves like an unknown id (`400` on create/update). `GovernedExternalReferences` keeps a governed id under an external `href` from skipping that check. |
| write gate (`common`'s `AbstractApiController`) | `PATCH` and `DELETE` read the entity through the decorator first, so a caller that cannot read an entity cannot change it and gets `404`. |
| `ContractPolicyCheck` | Decides product order and quote creation and patch at action `use` against each referenced offering's own and composed policies; a denial answers `403`. |
| `PolicyCarrier`, `PolicyCarriers`, `PolicyResolution`, `PolicyResolver`, `CompositionCache` | Find the policies an entity carries, plus those of what it is composed of and the catalogs/categories listing it (`ContainerIndex`). Bodies are forwarded opaque and keyed by canonical digest; a null or non-object policy becomes an `UnreadablePolicy`, never "no rule". |
| `PolicyResourceView`, `PolicyResourceViews` | Render a governed entity as the TMF resource the PDP sees. No view for a type denies it. |
| `PolicyDecider`, `PolicyDecisionPoint`, `DecisionCache` | One outcome per entity; the PDP client never errors, a failed call is a decision with source `PDP_FAILURE`. Verdicts are cached in `decisions`. |
| `AccessAuditPublisher`, `AccessAuditSink`, `LoggingAccessAuditSink` | Hand audit records to a sink on one worker, never blocking a decision. The default sink logs one `INFO` line per record; any other `AccessAuditSink` bean replaces it. |

Status codes: a denied read is `404`, a denied order or quote `403`. `max-scan` exhausted, and `max-references` or
`max-contract-offerings` exceeded, answer `400`; a full `max-concurrent-lists` answers `503` with `Retry-After`. The
handlers are in `common/src/main/java/org/fiware/tmforum/common/exception/`.

Two settings are easily confused. `default-decision` only decides an entity that carries no policy
(`PolicyDecider#decide`); it has nothing to do with PDP failure. A PDP call without a verdict (unreachable, timed
out, garbage) is governed by `fail-open` and `mode`: `fail-open: true` permits, `observe` only logs, and under
`enforce` with `fail-open: false` a single `get` hides the entity (`404`), while a list and `ContractPolicyCheck`
throw `PolicyDecisionPointUnavailableException`, answered `503` with `Retry-After` by
`common/.../exception/PolicyDecisionPointUnavailableExceptionHandler`. Reference validation reads such a deny as a
missing reference (`400`), so with the PDP down every write referencing a governed entity fails. Some denials ignore
`fail-open` (an unrenderable entity, a failed container index, a non-subject-only contract policy). See
[ARCHITECTURE.md § Defaults and failure modes](../doc/access-policies/ARCHITECTURE.md#defaults-and-failure-modes).

## Adding a governed type

Governed today: `product-offering`, `product-specification`, `catalog`, `category` and `service-specification`
(`GovernedEntityTypes.ALL`).

1. Implement a `PolicyCarrier` bean for the domain class in the shared-models module that holds it (see
   `ProductOfferingPolicyCarrier`, `ServiceSpecificationPolicyCarrier`), gated on `access-policy.enabled`. It only
   walks the domain object; `entityTypes()` must list the id segment of every subclass.
2. Implement a `PolicyResourceView` next to it, in the module's `*.policyview` package. `PolicyViewCoverageTest`
   fails a module that has a carrier without a view.
3. Add the type to `GovernedEntityTypes.ALL`. `GovernedEntityTypesGuard` fails the boot when a carrier governs an
   unlisted type, and `all-in-one`'s `GovernedEntityTypesContextTest` fails when a listed type has no carrier. A
   third-party carrier is listed in `additional-governed-types` instead, in every module.
4. Every module that loads the carrier needs the carried type's whole class closure at runtime, or the context fails
   with `NoClassDefFoundError` only when the feature is on. `PolicyCarriersStartupTest` in `party-role` and
   `customer-bill-management` guards this.

## What it does not protect

- **Tokens are a deployment obligation.** A request without a valid bearer token is not rejected; it is decided as
  *anonymous*. A policy that permits anonymous reads opens that data to every unauthenticated caller. Every caller
  that does not forward the user's token (UI backends, `contract-management`, the EDC connector, `consent-facade`)
  is decided as anonymous too: under `enforce` it gets `404` for restricted entities, and order activation and
  catalog building break, unless the PAP permits its token or anonymous. This project can name the obligation but not
  enforce it. Tokens must be forwarded, and the API must not be published so that dropping the `Authorization`
  header gains anything a policy did not grant to anonymous.
- **Reads outside an HTTP request pass unfiltered.** With no `ServerRequestContext` (event handlers, the outbox,
  migrators, startup) the decorators delegate undecided.
- **Notifications are not filtered.** `TMForumEventHandler` sends the full created, updated or deleted entity to
  every hub subscription whose query matches, with no policy decision, and registering a hub is not governed. The
  NGSI-LD subscriptions (`NgsiLdEventHandler`) are not filtered either. Restrict `/hub` in front of the API.
- **Only offerings, specifications, catalogs and categories are governed.** Orders, quotes, agreements and inventory
  are not governed by offering policies (ARCHITECTURE open question 4); the contract check only gates creating and
  patching an order or quote. Who may write a catalog or category, and so pass its policy to what it lists, is not
  defined here: restrict it in front of the API.
- **No predicate push-down.** A list is decided entity by entity within `max-scan`, so a deep page into a mostly
  hidden collection answers `400`. No test covers a permitted infrastructure token reading a restricted entity.
