# Implementation Plan: TMForum - Access Policies - 12 - The decorator is still a storage adapter

## Overview
Run the `storage-api` entity-port contract (`AbstractEntityRepositoryContractTest`) against
`PolicyEnforcingEntityRepository` in two configurations, `access-policy.enabled=false` (transparent adapter) and
`access-policy.enabled=true` with a permit-all `StubPolicyDecisionPoint`, on Orion-LD, Scorpio and PostgreSQL.
The goal is that a later ticket (AP-12 list filtering in particular) cannot break the port contract without a test
failing. This is test code only. No production class changes unless step 4 finds a real deviation.

Facts the steps rely on (verified on `access-policy`):
- The decorator filters only `get`, and only when `ServerRequestContext.currentRequest()` is present on the
  **calling** thread and `PolicyCarriers.isGoverned(entityClass)`. A plain repository call in a test passes straight
  through, so the feature-on run must issue every port call inside a request carrying a `Subject`
  (`SubjectResolutionFilter.SUBJECT_ATTR`).
- `Catalog`/`Category` (the contract's main fixtures) are not governed. `ProductOffering` is governed through
  `ProductOfferingPolicyCarrier`, but it consults the PDP only if a `productOfferingTerm` carries an `accessPolicy` or
  `contractPolicy` extension (`UnmappedProperty`). Otherwise the decision is `default-decision` (ALLOW) with no PDP
  call. `ProductOfferingReferenceFixture` carries no term today.
- `DecisionKey.of` hashes policy, scope, action and subject (identity, credential fingerprint), and the resource only
  when the policy constrains it. The UC-1 policy constrains only the subject, so its decision is cached per subject,
  not per entity.
- Only ProductOffering, ProductSpecification and ServiceSpecification are governed. Every list case of the contract
  base runs on ungoverned types.
- JUnit is 6.1.3 (Micronaut platform 5.2.3 BOM), so `@ParameterizedClass`,
  `@BeforeParameterizedClassInvocation` and `@AfterParameterizedClassInvocation` are available.
- `AccessPolicyWiringIT` already builds a context per flag value with `FirstMatchConfigContextBuilder` and dummy
  `access-policy.jwt.jwks-uri`/`jwt.issuer`/`pdp.url`. Copy that shape.
- Failsafe sets `-Dmicronaut.environments=${cache},${broker}` and excludes `not-on-${broker}`. An IT without
  `@BrokerOnly`/`@PostgresqlOnly` runs on every storage, and the active storage is read from the environment names.

## Steps

### Step 1: Shared per-storage contract deviations
Move the deviation logic from `NgsiLdEntityRepositoryContractIT.knownDeviations()` into a package-private helper, so
the new IT and the NGSI-LD IT declare the same set.

- New `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/storage/StorageContractDeviations.java`:
  `final` class, private constructor, one static method
  `Set<KnownDeviation> of(Collection<String> activeEnvironments, boolean replaceOnUpdate)`.
  - `postgresql` active (`PostgresStorage.ENVIRONMENT`, or `CommonConstants.POSTGRESQL_ENVIRONMENT`, whichever
    product-catalog's tests already import): empty set, matching `PostgresEntityRepositoryContractIT`.
  - Otherwise: exactly today's NGSI-LD logic (base three, then the Scorpio set or the Orion-LD set, plus the three
    append-mode deviations when `!replaceOnUpdate`). Move the `"orion-ld"` constant with it.
  - It is a pure function of plain values, so it gets a unit test without a context.
- `NgsiLdEntityRepositoryContractIT.knownDeviations()` becomes
  `StorageContractDeviations.of(environment.getActiveNames(), generalProperties.isReplaceOnUpdate())`.
  `PostgresEntityRepositoryContractIT` is left unchanged, because it pins its environment and declares none.
- New `StorageContractDeviationsTest` (surefire): a `@ParameterizedTest` with `@MethodSource` over
  (environments, replaceOnUpdate) → expected set. Cover postgresql, orion-ld in append and replace mode, and scorpio.
  The expected sets are today's, so this step does not change behaviour.
- Javadoc: one line on the class (the deviations of the storage the IT profile selects).

Acceptance: `mvn test -pl product-catalog -Dtest=StorageContractDeviationsTest` passes. `NgsiLdEntityRepositoryContractIT`
compiles and declares the same set as before.

### Step 2: Test helpers for the feature-on run (request scope, policy-carrying fixture)
Two package-private test classes in `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/storage/`.

- `InRequestEntityRepository implements EntityRepository` wraps a delegate and a `Subject`. Every one of the seven port
  methods (the default `findEntities(offset, limit, entityType, ...)` included, the decorator overrides it) runs
  `ServerRequestContext.with(request, () -> delegate.<method>(...))`, where
  `request = HttpRequest.GET(<named constant path>).setAttribute(SubjectResolutionFilter.SUBJECT_ATTR, subject)`.
  The decorator reads the request at assembly time on the calling thread, so the `Supplier` overload is enough and no
  Reactor context propagation is needed. Build the request once per instance. Both configurations use the wrapper, so
  off and on run the identical call path. Javadoc: one line on why (the decorator checks only in-request reads).
- `PolicyCarryingOfferingReferenceFixture implements ReferenceFixture<ProductOffering>` delegates to
  `ProductOfferingReferenceFixture` (composition, since that class is package-private in the same package) and adds
  one `ProductOfferingTerm` to `newEntity` and `withOneReferenceReplaced`. The term's `additionalProperties` holds an
  `UnmappedProperty` named `ProductOfferingPolicyCarrier.ACCESS_POLICY` whose value is the `accessPolicy` node of
  `src/test/resources/access-policy/uc1-product-offering-term.json`, converted to a `Map` (the
  `AccessPolicyTestSupport.createOwnedSpecification` pattern). Pass the `ObjectMapper` in through the constructor.
  Every other method is a plain delegation. `references()` stays limited to category/channel, so the reference
  cases still compare only references. The fixture also exposes the policy uid as a constant for step 3.
- Unit test `InRequestEntityRepositoryTest` (Mockito, surefire): a `@ParameterizedTest` over the port methods asserts
  that `ServerRequestContext.currentRequest()` is present inside the delegate call and carries the `Subject`, and that
  the delegate's publisher is returned unchanged.

Acceptance: `mvn test -pl product-catalog -Dtest=InRequestEntityRepositoryTest` passes. Nothing uses the fixture yet,
so it only has to compile.

### Step 3: `PolicyEnforcingEntityRepositoryContractIT`, parameterized over the feature flag
New `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/storage/PolicyEnforcingEntityRepositoryContractIT.java`,
extending `AbstractEntityRepositoryContractTest<Catalog, Category>`.

- Shape: `@ParameterizedClass(name = "access-policy.enabled={0}")` with `@ValueSource(booleans = {false, true})` and an
  `@Parameter boolean enabled` field. No `@MicronautTest`, no `@BrokerOnly`/`@PostgresqlOnly`, so it runs on every
  storage.
- `@BeforeParameterizedClassInvocation static void start(boolean enabled)` starts
  `StubPolicyDecisionPoint.start().defaultAnswer(true)` (permit-all, started in both runs so the off run can assert
  zero calls). It then builds the context with `new FirstMatchConfigContextBuilder().packages("org.fiware.tmforum.productcatalog")`
  and properties `access-policy.enabled=<enabled>`, plus, when enabled, `access-policy.pdp.url=<stub url>` and dummy
  `access-policy.jwt.jwks-uri`/`jwt.issuer` (named constants, as in `AccessPolicyWiringIT`; the guard only checks
  syntax). `micronaut.environments` comes from the failsafe argLine. Keep the context and stub in static fields.
  `@AfterParameterizedClassInvocation` closes both.
- Overrides:
  - `repository()`: `new InRequestEntityRepository(context.getBean(EntityRepository.class), SUBJECT)`, where `SUBJECT`
    is a fixed `Subject.of(identity, claims, expiresAt, token)` built from named constants.
  - `fixture()`/`otherFixture()`/`queryFixtures()`: same as `NgsiLdEntityRepositoryContractIT` (`CatalogFixture`,
    `CategoryFixture`, `ProductOfferingPriceQueryFixture`, `SubscriptionQueryFixture`).
  - `referenceFixture()`: `Optional.of(new PolicyCarryingOfferingReferenceFixture(objectMapper))`, so
    `createdReferencesRoundTripIntact`, `updateKeepsUntouchedReferences` and `getDoesNotResolveReferences` read a
    governed, policy-carrying entity through `decide()`, the decision cache and the PDP.
  - `knownDeviations()`: `StorageContractDeviations.of(environment.getActiveNames(),
    generalProperties.isReplaceOnUpdate())` from the context's beans. Declare nothing decorator-specific up front.
  - `isClientQueryError`: `failure instanceof QueryException`.
- Extra cases:
  - `repositoryUnderTestMatchesTheFlag`: off means the injected bean is the
    `Qualifiers.byStereotype(StorageAdapter.class)` bean. On means it is a `PolicyEnforcingEntityRepository` whose
    `getDelegate()` is that adapter. Without this check, a wiring regression would pass silently as "transparent".
  - `getOfAPolicyCarryingOfferingConsultsThePdpOnlyWhenEnabled`: create an offering from the reference fixture,
    `get` it through a wrapper with its **own** `Subject` (identity and token suffixed with a fresh UUID), and assert
    that it is returned (permit-all). Compare the stub's `requestCount()` before and after: at least one call when
    enabled, none when disabled. This proves the on run is not vacuous. A fresh entity id is not enough: `DecisionKey`
    adds the resource only when `ResourceConstraintDetector.constrainsResource(policy)` holds, and the UC-1 policy
    constrains only the subject (`vc:country`). With the shared `SUBJECT`, a reference case that ran earlier leaves
    the decision cached for `decision-ttl` (60s, and across contexts with `-Dcache=redis`), so the delta would be 0
    depending on test order. Say this in a one-line comment at the `Subject`. Register the id for the base class's
    cleanup, or delete it in a `finally`.
  - Empty-page cases on the governed type. The base list cases run only on `Catalog`/`Category` and the query
    fixtures, none of which is governed (only ProductOffering, ProductSpecification and ServiceSpecification have a
    `PolicyCarrier`), and a refilling `findEntities` (AP-12) will pass ungoverned types straight through, as `get`
    does today. So the rule "always emits a page, an empty one when nothing matches or the offset is past the last
    match" (`EntityReadRepository.findEntities` Javadoc) needs its own cases on `ProductOffering`. One
    `@ParameterizedTest` with `@MethodSource` over (list call, empty-result case), four rows:
    - list call: `findEntities(offset, limit, ProductOffering.class, null, ids, ProductOffering.TYPE_PRODUCT_OFFERING)`
      and `findEntitiesPolymorphic(offset, limit, ProductOffering.TYPE_PRODUCT_OFFERING, null, ids, t -> ProductOffering.class)`;
    - empty-result case: (a) offset past the last match: create one policy-carrying offering from the reference
      fixture, pass its id as `ids` and an offset of 1 (named constant); (b) no match: `ids` set to one fresh,
      never-stored offering id (`urn:ngsi-ld:product-offering:<UUID>`).
    Each row asserts a non-null `PagedResult` with empty items, through `repository()`, in both flag values. Restricting
    by `ids` keeps the result independent of other data in the broker. Today these pass trivially because list calls
    pass through; after AP-12 they guard the rule. Add a one-line comment on the case naming the rule as the one a
    refilling list filter is most likely to break. Clean up the created offering as above.
- If `@ParameterizedClass` with `@BeforeParameterizedClassInvocation` fails under failsafe, fall back to an abstract
  `PolicyEnforcingEntityRepositoryContractIT` and two `@MicronautTest(contextBuilder = FirstMatchConfigContextBuilder.class)`
  subclasses (`...ContractIT$Disabled`/`$Enabled` as static nested classes, or two top-level classes) set with
  `@Property` and `TestPropertyProvider` for the stub URL. Record the reason in the class Javadoc.

Acceptance: `mvn integration-test -pl product-catalog -Dit.test=PolicyEnforcingEntityRepositoryContractIT -DskipTests`
is green on the default profile (orion-ld, in-memory), for both parameter values.

### Step 4: Run on all three storages, declare deviations, update docs
- Build once with `mvn install -pl product-catalog -am -DskipTests -DskipITs`. Then run, for each
  `-Dbroker=orion-ld`, `-Dbroker=scorpio` and `-Dbroker=postgresql`:
  `mvn integration-test -pl product-catalog -Dbroker=<b> -Dit.test='PolicyEnforcingEntityRepositoryContractIT,NgsiLdEntityRepositoryContractIT,PostgresEntityRepositoryContractIT' -DskipTests`
  (the last two as a baseline: a case that fails for the adapter is not the decorator's).
- A case that fails only for the decorator is a genuine decorator deviation. Add a `KnownDeviation` constant in
  `storage-api/src/test/java/org/fiware/tmforum/storage/contract/KnownDeviation.java` with a 1-3 line Javadoc (what,
  where observed, which ticket fixes it). Add the matching branch in the affected base case, so that it asserts
  today's behaviour, and include the constant in the decorator IT's `knownDeviations()` only when `enabled`. Never use
  `@Disabled`/`assumeTrue` to skip it. None is expected: every list and write call passes straight through today.
- `AGENTS.md` (handed to a plan-mode agent, since step agents must not edit it): under Important Files, add one line
  naming `PolicyEnforcingEntityRepositoryContractIT` (runs the port contract through the decorator, off and on, every
  storage; ITs must call it inside a request for the decorator to act) and `StorageContractDeviations`. Update the IT
  count in Key Conventions from 73 to 124 (`git ls-files '*IT.java' | wc -l`).
- `doc/access-policies/TICKETS.md` AP-10: change it only if a deviation was declared (name it there).

Acceptance: the decorator IT is green on all three storages for both flag values. Any deviation is declared in
`KnownDeviation`, not skipped. `mvn test -pl product-catalog,storage-api` is green.

Result (2026-12-01): no deviation. The decorator IT ran 200 tests per storage (100 per flag value), 0 failures, on
`orion-ld`, `scorpio` and `postgresql`; the NGSI-LD (94) and Postgres (95) adapter baselines were green as well.
`KnownDeviation` and TICKETS.md AP-10 stay unchanged. IT runs in this container need
`-Dk3s.serviceCidr=10.200.0.0/16 -Dk3s.clusterDns=10.200.0.10 -Dk3s.clusterCidr=10.201.0.0/16`, and the build
`-Dk3s.skip=true`, because `install` applies the storage-postgresql test cluster even with `-DskipITs`.
