# tmforum-api

## Overview
FIWARE implementation of the TMForum APIs. Each TMForum API is a Micronaut service that stores its resources as NGSI-LD entities in a context broker (Orion-LD or Scorpio).

## Tech Stack
- Language: Java 25 (`jdk.version`/`release.version` in the root `pom.xml`)
- Build: Maven multi-module. The parent is `io.micronaut.platform:micronaut-parent` 5.2.3, and the same version is in the `micronaut.version` property.
- Framework: Micronaut 5, Project Reactor (`Mono`/`Flux` everywhere), Jackson 3 (`tools.jackson.*`, annotations stay `com.fasterxml.jackson.annotation`) through `micronaut-jackson-databind` (no serde), `micronaut-validation`, Lombok, MapStruct.
- NGSI-LD: `io.github.wistefan:ngsi-ld-java-mapping` (1.6.33). It ships `EntitiesApiClient`/`SubscriptionsApiClient` (`org.fiware.ngsi.api`, client id `ngsi`), `EntityVOMapper`, `JavaObjectMapper` and its own Jackson-3 beans (`CacheSerdeableObjectMapper`, `EscapeCleaningJsonFactory`).
- Codegen: `openapi-generator-maven-plugin` 7.20.0 with the `io.kokuwa.micronaut:micronaut-openapi-codegen` 4.5.1 generator (`generatorName=micronaut`).
- Test: JUnit Jupiter 6.1.3 (BOM-managed; `@ParameterizedClass` available), Mockito, Micronaut Test (`@MicronautTest`), K3S through `io.kokuwa.maven:k3s-maven-plugin`.
- Images: jib (`oci` profile), base image `registry.access.redhat.com/ubi9/openjdk-25-runtime`.

## Project Structure
```
pom.xml                    root: versions, codegen config (pluginManagement), profiles oci/dev/conformance-test, k3s IT setup
api/tm-forum/<module>/     OpenAPI specs fed to the generator
common/                    shared base code (all modules depend on it)
  .../common/repository/   TmForumRepository, NgsiLdBaseRepository (@Cacheable etc.)
  .../common/rest/         AbstractApiController and subscription/hub controllers
  .../common/caching/      ClientTrackingRedisCache (extends lettuce RedisCache), EntityIdKeyGenerator
  .../common/filter/       PaginationFilter, ForwardedForFilter (@Filter/HttpServerFilter), BrokerRequestLoggingFilter (HttpClientFilter)
  .../common/exception/    ExceptionHandler implementations
  .../common/health/       readiness/liveness indicators (@Client(id="ngsihealth"))
  .../common/mapping/      UnknownPreservingBase (VO base class), FieldCleaningSerializer and TmForumMappingModule (Jackson 3 modules)
  .../common/querying/     QueryParser (TMForum filter -> storage-neutral EntityQuery), NgsiLdQueryRenderer (-> NGSI-LD q/orderBy), SubscriptionQueryResolver (in-memory hub filter)
  .../common/validation/   ReferenceValidationService (referential integrity on create/update), ReferencedEntity
  .../common/test/         AbstractApiIT, TestServerHostConfigurer, FirstMatchConfigContextBuilder (test helpers in main code)
storage-api/               backend-neutral storage port (EntityRepository, EntityReadRepository, ReferenceReadRepository, StoredReference);
                           src/test/.../contract/ holds abstract contract tests (AbstractEntityRepositoryContractTest, EntityFixture) that each adapter extends
access-policy/             optional per-entity access control (doc/access-policies/), below common (enforcer `below-common`:
                           only storage-api allowed); AccessPolicyProperties (`access-policy.*`), AccessPolicyConfigurationGuard;
                           every bean gated by `@Requires(property = "access-policy.enabled", value = "true")`;
                           Subject (identity, claims, expiresAt, credentialFingerprint), PolicyDecisionPoint (never errors),
                           AccessDecision; PolicyEnforcingEntityRepository (port decorator) + PageRefill (list refill within
                           max-scan, total-count exact|omit|upstream); test-jar exports StubPolicyDecisionPoint (request counter, per uid+identity rules);
                           common depends on access-policy, so every module has it on the classpath;
                           PolicyCarrier<T> SPI (impls in product-/service-shared-models) + PolicyCarriers registry,
                           ScopedPolicyResolution (uid keying, conflicting-uid -> UnreadablePolicy), DecisionCache
                           (cache `decisions`, declared in every application-{in-memory,redis}.yaml, main and test)
                           PolicyResourceView<T> renders a governed type for the PDP (one per type, related views fail the
                           boot); views live in product-/service-shared-models next to the carriers (`*.policyview`), no view = denied
*-shared-models/           domain classes shared between API modules; product-shared-models also holds `Catalog`
                           under its old package `productcatalog.domain` (like `ServiceSpecification` in service-shared-models)
<api-module>/              21 API modules, e.g. product-catalog, party-catalog, customer-management
  src/main/java/.../Application.java   Micronaut.run + @Factory
  src/main/resources/application*.yaml profiles: orion-ld|scorpio, in-memory|redis
all-in-one/                one app containing all APIs (24 codegen executions)
ui/                        read-only browser for all-in-one; Node server + static page, jib-only, no Java
data-migrator/             update-writer, migrator (picocli, separate classloaders); legacy-loader (old mapping lib 1.2.11) is NOT in this build, it is built from the frozen tag in `legacy.loader.ref`
                           postgresql-migrator (ticket 91): broker -> PostgreSQL import/backfill/verify CLI, depends on all-in-one, two ApplicationContexts (broker env + postgresql env)
extension-schemas/         hosted JSON schemas for @schemaLocation extensions (e.g. related-party-extension.json)
k3s/                       manifests for orion-ld, scorpio, minio, schema-provider used by ITs/dev
.github/workflows/         CI (Java 25; check.yml still on 11)
```

## Build & Test
```bash
mvn clean install -DskipTests -DskipITs                  # full build
mvn test                                                 # unit tests (*Test.java)
mvn test -pl product-catalog -Dtest=ProductOfferingTest  # one unit test class
mvn integration-test -pl product-catalog                 # ITs (*IT.java); starts K3S + broker automatically
mvn integration-test -pl product-catalog -Dit.test=ProductOfferingApiIT -DskipTests
mvn integration-test -Dbroker=scorpio -Dcache=redis      # broker: orion-ld|scorpio, cache: in-memory|redis
mvn install -Pdev                                        # persistent dev cluster, broker on localhost:1026; cleanup: mvn clean k3s:rm -Pdev
mvn install -Poci -DskipTests -DskipITs                  # images (quay.io/fiware/tmforum-<module>)
mvn clean install -Pconformance-test --projects common,mapping,<MODULE> -DskipTests -DskipITs
mvn spotbugs:spotbugs
cd ui && npm run gen-catalog                             # regenerate ui catalog.js after API/resource/TYPE_* changes
```
Use `-pl common -am` or `-pl <module> -am` to build just the parts you need.

## Key Conventions
- Generated code (controllers, `*VO` models, example builders, test interfaces) lives in `target/`. Never edit it. Extend the generated interfaces in `src/main/java`.
- Everything is reactive: repositories and controllers return `Mono`/`Flux`.
- Domain ↔ VO mapping uses MapStruct mappers next to the domain classes. Referential integrity goes through `ReferenceValidationService`, and extension validation through `@schemaLocation`.
- Unknown JSON fields: `ValidatingDeserializer` rejects them with 400 on any VO that has `@schemaLocation` and none set. `BaseMapper` copies them to `Entity.additionalProperties` (and back) only when `@schemaLocation` is set, and on read it reshapes them to that schema (`coerceToSchema`). IT schemas are keys of the `schema-provider` ConfigMap in `k3s/schema-provider/static-fileserver.yaml`, served at `http://localhost:3000/schemas/<key>`.
- Versions are root-pom properties named `version.<groupId>.<artifactId>`. Micronaut artifacts are BOM-managed and carry no explicit version.
- Jackson 3: the `ObjectMapper` is immutable. Customizations are `JacksonModule` beans (e.g. `TmForumMappingModule`, `FieldCleaningModule`), never a `BeanCreatedEventListener` on the mapper. Durations in `application.yaml` need a unit (`30s`), a unit-less value is silently dropped.
- Doc density is sparse. Some non-obvious public methods in `common` have a short Javadoc. Many public methods and most module classes have none. Match the file you edit. Indentation mixes tabs and spaces by file, so keep the file's style.
- `mapping.strictRelationships` (ngsi-ld-java-mapping) defaults to `true`, which fails the read of an unresolvable relationship without `fromProperties = true`. `common`'s `StrictRelationshipsDefault` sets it to `false` unless a deployment configures it, so such a target reads back id-only; every module's main and test `application.yaml` carries the block explicitly, and a new module should too.
- Storage adapters (ticket 180): every adapter bean carries `@StorageAdapter` (`storage-api`, a `jakarta.inject.Qualifier`) and is selected by `@Requires` alone (Postgres `env = postgresql`, NGSI-LD `notEnv = postgresql`), never `@Primary`. A port decorator is `@Primary`, injects `@StorageAdapter EntityRepository`, and never names an adapter class (ArchUnit forbids it). `@Replaces` cannot be used for this, because it hides the adapter from the decorator.
- Logging: SLF4J 2 + logback, one plain-pattern `common/src/main/resources/logback.xml`, no JSON encoder, no OTEL dependency (the agent is attached at runtime). ITs capture logs with a logback `ListAppender` (e.g. `AccessPolicyCompositionIT`). In `access-policy`, `mode` (and similar switches) are read per call so ITs flip them on the `AccessPolicyProperties` bean.
- `ContractPolicyCheck` (access-policy) decides an order/quote write at `use` through `OfferingContractCheck` (product-shared-models). Ticket 221 changes its PDP resource from the caller-written order to the offering and removes the subject-side refusal (see `IMPLEMENTATION_PLAN.md`). `ResourceConstraintDetector` also decides whether `DecisionKey` includes the resource, so it stays.
- `getCheckingMono` in the ordering/quote controllers wraps every error into `400 INVALID_RELATIONSHIP`; a check answering another status must be chained outside it.
- Tests (139 `*IT.java`): `*Test.java` are unit tests (JUnit5/Mockito). `*IT.java` extend `AbstractApiIT` and use `@MicronautTest(packages=...)`. Use parameterized tests where possible.

## Important Files
- `pom.xml`: Micronaut parent/version, all version properties, openapi-generator `configOptions` (`useGenericResponse`, `supportAsync`, `serdeable=false`, `modelBaseClass=...UnknownPreservingBase`), jib base image (only in `oci`'s `pluginManagement`: a module gets an image only if it declares jib, so library modules need nothing), k3s IT wiring (`-Dmicronaut.environments=${cache},${broker}`).
- `common/pom.xml`: Micronaut, redis-lettuce, micrometer-prometheus, jackson deps (`tools.jackson.core:jackson-databind` plus `com.fasterxml.jackson.core:jackson-annotations`).
- `*/src/main/resources/application*.yaml`: `micronaut.http.services.ngsi.*`, `micronaut.codec.json.additional-types`, `micronaut.caches.*`, `redis.caches.*.value-serializer`, `jackson.*`, `endpoints.*`.
- `data-migrator/*/src/main/java/**/{UpdateWriter,LegacyLoader}.java`: build their own `ApplicationContext`.
- `common/.../repository/{TmForumRepository,NgsiLdBaseRepository,BrokerBackedReferencesRepository}.java`: the concrete NGSI-LD storage, the NGSI-LD adapter behind the `storage-api` port; `product-catalog/.../storage/NgsiLdEntityRepositoryContractIT` runs the port contract against it.
- `common/.../rest/AbstractApiController.java`: the only place TMForum events are fired (after `create`/`patch`, fire-and-forget through `TMForumEventHandler`).
- `common/.../test/AbstractApiIT.java`: per-test cleanup goes through the broker's `EntitiesApiClient`; every API IT passes one to its constructor.
- `common/.../test/{StorageTags,RequiresQueryTranslation,RequiresHubSupport,BrokerOnly}.java` gate ITs per backend (`-Dbroker=postgresql` excludes `not-on-postgresql`).
- Two notification paths: TMForum (`TMForumEventHandler`, both backends; on PostgreSQL fed by the outbox) and NGSI-LD (`NgsiLdEventHandler`, `SubscriptionRepository`, `POST /callback` on `AbstractSubscriptionApiController`, broker-only). Broker-only beans carry `@Requires(notEnv = CommonConstants.POSTGRESQL_ENVIRONMENT)`.
- `ReferenceReadRepository` (`storage-api`) is a second port, besides `EntityRepository`. Its only consumer is `ReferenceValidationService`, which makes one bulk `findReferences` call per reference list. `PolicyEnforcingEntityRepository` does not see these reads. Its adapters are `BrokerBackedReferencesRepository` and `PostgresReferencesRepository`, both `@StorageAdapter`. Version pins exist only on `ProductSpecificationRef`, `CategoryRef`, `ProductOfferingPriceRef` and `ConstraintRef`.
- `findEntities` with a `query` is called outside list endpoints by `TMForumEventHandler.getSubscriptions` and `AbstractSubscriptionApiController` (duplicate hub check).
- The duplicate hub check filters on `TMForumSubscription`'s derived `registrationKey` (`RegistrationKey`, SHA-256 hex of callback + rawQuery), never on the callback: Scorpio mis-parses a callback holding `& ( ) ; , ' + %` inside a `q` literal and then misses the stored hub (5.0.3 all eight; 6.0.2 still `& ( ) ; + %`). `HubDuplicateIT` covers it on every backend; the per-module `EventSubscriptionApiIT` still carries `@Requires(notEnv = "scorpio")`.
- `storage-postgresql/src/main/resources/db/migration/tmforum/V1__entity.sql`: `tmforum.entity` with the versioning columns (`version`, `revision`, `is_current`, PK `(id, version)`, `entity_current_idx`); ticket 93 fills `version` and checks `*Ref` versions in `ReferenceValidationService`, but superseded versions are never kept (`revision` 1, `is_current` true).
- `PostgresEntityRepository.importDomainEntity(entity, createdAt, updatedAt)`: migration insert, keeps broker timestamps, writes no outbox row. `VersionedEntity.VERSIONED_TYPES` lists 25 stored types (18 classes plus subclasses).
- Relationship setters that resolved on read before ticket 88 (83, `fromProperties = false`): `git grep "@AttributeSetter.*RELATIONSHIP" 9570e548`.
- Storage backend selection: the Micronaut env (`postgresql`, `orion-ld`, `scorpio`). With no backend env, `TmForumApplication.run` adds `postgresql`, so the broker beans gated `notEnv = postgresql` are NOT active and the app starts on the configured PostgreSQL database; `StorageBackendValidator` logs a WARN naming the defaulted backend, and aborts the start when broker settings are configured next to it. A broker deployment must name `orion-ld` or `scorpio` in `MICRONAUT_ENVIRONMENTS`. `conformance-test/api.yaml` names `orion-ld` in `MICRONAUT_ENVIRONMENTS`.
- `doc/access-policies/`: the access-policy design (README, ARCHITECTURE, DECISIONS AP-1..AP-11, USE_CASES, POLICY_EXAMPLES, POLICY_ROUND_TRIP with the policy accessor paths).
- Module graph for shared models: `service-shared-models` and `product-shared-models` depend on `common` (provided), and product on service. `customer-bill-management` is the only `product-shared-models` consumer without `service-shared-models`.
- `release-notes/RELEASE_NOTES_*.md`: one file per feature/ticket; README `## Release notes` links only some of them.
- `IMPLEMENTATION_PLAN.md`: the current ticket's plan, when one exists.
