# Implementation Plan: TMForum - Access Policies - 19 - The access audit log

## Overview
Add AP-18 (UC-11) to the `access-policy` module. An `AccessAuditPublisher` writes one structured record per access
decision to an `AccessAuditSink`. The default sink is a dedicated SLF4J logger with key-value pairs that OTLP can pick
up. Emission is asynchronous, so the decision and the response never wait on it. The records come from the get gate,
the reference gate and the contract check. A list writes one summary record by default, and per-entity records only
when the operator asks for them. `AccessPolicyAuditIT` in `product-catalog` proves record content, that `observe`
produces the same records as `enforce`, that a bad sink is harmless, and that list volume stays bounded.

### Decisions the ticket leaves open (fixed here, every step follows them)
- **Reasons.** These follow `doc/access-policies/TICKETS.md` § AP-18, not the older ticket text. There is no
  "bypassed" reason, because AP-09 removed bypass. A new enum `AccessAuditReason` maps 1:1 from
  `AccessDecision.Source`:
  - `POLICY` → `POLICY`
  - `PDP_FAILURE` → `PDP_UNAVAILABLE`
  - `UNREADABLE_POLICY` → `POLICY_UNREADABLE`
  - `ENTITY_UNRENDERABLE` → `ENTITY_UNRENDERABLE`
  - `DEFAULT` → `DEFAULT_DECISION`
- **The record says what was decided, not what happened to the response.** It carries no `mode` field, and the
  deployment's mode is known from its configuration. Each decision point publishes the record *before* it enforces,
  so an enforced `503` or `403` still leaves its record.
- **What `observe` and `enforce` share, and what they do not.** The guarantee is per decision: the record for the
  same entity, scope and subject is identical in both modes, except for `timestamp` (and the generated request id
  when no header supplies one). The *set* of decisions a request makes can differ, for two reasons:
  - **Paged lists.** `enforce` refills through `PageRefill`, overfetching and scanning until `limit` permitted items
    are found. `observe` decides only the one page the delegate returns, because it must not change the body or
    spend refill PDP calls. So the `ListSummary` counts and the number of per-entity list records differ between the
    modes. With `offset` 0 every entity `observe` decides is also decided by `enforce` (its first window starts at
    storage offset 0 and is at least `limit` long). With a non-zero `offset` the two scans index different storage
    positions, because `enforce`'s offset counts permitted items.
  - **Cascades after a would-be denial.** In `enforce` a denied catalog read ends the request's work on that entity:
    `gated` returns empty, so reference validation fails or `ContractPolicyCheck`'s read yields nothing. `observe`
    admits the entity and goes on, so it can make further decisions (the contract check, nested references) that
    `enforce` never makes, and publishes their records.

  `ARCHITECTURE.md` § Audit and UC-11 state this, so an operator comparing an `observe` log with a later `enforce` log
  compares records per entity, not per request.
- **Audit off costs nothing.** While `audit.enabled` is false no record is built, not just none published. Every
  decision point asks `AccessAuditPublisher.isEnabled()` (a per-call read of the property) before it calls the record
  factory, so `AccessAuditRequestId` is never resolved and the request is never locked. A list uses
  `ListAudit.DISABLED`, a no-op instance whose `record` returns `false` and whose `undecided`/`publishSummary` do
  nothing, so no counters or maps are updated per entity. The result of the `isEnabled()` check is also what
  `admits(..., audited)` receives on the get path, so the observe line and the record are decided by the same read.
- **Request id.** A request id is resolved once per request and cached as a request attribute, so every record of a
  request shares it. Resolution order:
  1. the `X-Request-ID` header, if it matches a safe pattern (`[A-Za-z0-9._:-]`, at most 128 characters);
  2. the trace id of a valid W3C `traceparent` (32 lowercase hex characters, not all zeros);
  3. a random UUID.

  A header value that fails validation is ignored, which prevents log injection.
- **No secrets.** A record holds the subject's identity, or `anonymous`, and nothing else from the subject. It never
  holds the token, the claims or the credential fingerprint.
  - The `detail` field carries `AccessDecision.reason()` only for the sources whose text this module writes:
    `PDP_FAILURE` (see the comment on `PolicyDecisionPoint.reasonOf`), `UNREADABLE_POLICY` and `ENTITY_UNRENDERABLE`.
  - For `POLICY` the detail is omitted, because the PDP's reason may echo presented claims. `ContractPolicyCheck`
    already handles it this way.
  - `path` is `request.getPath()` without the query string, because a filter may name what is being probed for.
- **Structured log.** No new dependency is added.
  - `LoggingAccessAuditSink` logs at `INFO` on the logger `org.fiware.tmforum.accesspolicy.audit` through the SLF4J 2
    fluent API: `atInfo().addKeyValue("audit.<field>", …)`.
  - It adds a readable message for the plain console pattern.
  - The OTEL Java agent exports the key-value pairs as log attributes when it runs with
    `otel.instrumentation.logback-appender.experimental.capture-key-value-pair-attributes=true`. The docs say so.
- **Toggling at runtime.** `audit.enabled` and `audit.list-detail` are read on every call, as `mode` already is, so
  ITs can toggle them on the properties bean. `audit.queue-capacity` is read once, at bean creation.
- **Observe `INFO` lines.** An `OBSERVED_DENIAL` or `OBSERVED_CONTRACT_DENIAL` line is suppressed only when a
  per-entity audit record is published for that same decision, because only then would it duplicate the record.
  `ARCHITECTURE.md` § Audit already calls these lines the stopgap until the audit lands.
  - The get gate, the reference gate and the contract check always publish a record, so with the audit on their
    line is dropped.
  - A list publishes a per-entity record only under `list-detail: denied|all`. Under the default `summary` the
    observe line of each listed would-be denial stays, so the denied ids remain findable. To get those ids as audit
    records, set `list-detail: denied`.
- **Metrics.** Dropped and failed audit records are counted in Micrometer, following `CompositionCache`'s
  `@Nullable MeterRegistry` pattern. The metric is `tmforum.access-policy.audit.records` with tag
  `outcome=dropped|failed`. An operator can alert on it when the audit has to be complete.

## Steps

### Step 1: Audit record, publisher, logging sink and configuration
Add the building blocks in `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/`. Nothing calls them yet.

**New types:**
- `AccessAuditReason`: the enum above, plus a static `of(AccessDecision.Source)`.
- `AccessAuditRecord`: a sealed interface with two records.
  - `Decision`: `timestamp` (`Instant`), `permitted` (boolean), `reason` (`AccessAuditReason`), `detail` (nullable,
    filled per the "No secrets" rule), `policyUid` (nullable), `scope` (`PolicyScope.value()`: `catalog` or
    `contract.negotiation`), `resourceType`, `resourceId` (nullable when the id is unusable), `subject` (identity or
    `anonymous`), `method`, `path`, `requestId`, `writtenType`, `writtenId`. `method`, `path` and `requestId` are
    null when no request exists, as for a contract check outside a request.
    - `writtenType`/`writtenId` name the order or quote being written. They are filled only on
      `contract.negotiation` records and are null otherwise. `resourceType`/`resourceId` remain the offering whose
      policy was evaluated.
    - On a `contract.negotiation` record with reason `ENTITY_UNRENDERABLE`, the entity that could not be rendered is
      the written one (`renderer.renderTmf(tmfResource)`), not the offering. The `detail` text says so, and the docs
      state it.
  - `ListSummary`: `timestamp`, `scope`, `resourceTypes`, `subject`, `method`, `path`, `requestId`, `decided`,
    `permitted`, `denied`, `undecided`, `deniedByReason` (`Map<AccessAuditReason, Long>`), `deniedByPolicy`
    (`Map<String, Long>`, capped at a named constant `MAX_SUMMARY_POLICIES = 10` distinct uids), `policiesTruncated`
    (boolean) and `outcome` (`COMPLETED | FAILED | CANCELLED`).
    - `undecided` counts the returned items that no decision was made for. It is only non-zero in `observe`, where
      `observed(...)` decides at most `max-scan` items of the page and skips the page entirely when there is no
      list slot (`ListCapacityExceededException`). An observe impact count is complete only when `undecided == 0`.
  - The decision record gets a static factory taking `(AccessDecision, PolicyScope, String type, URI id, Subject,
    HttpRequest<?> request /* nullable */)`, plus an overload that adds `writtenType`/`writtenId` for the contract
    check. It applies the detail rule and calls `AccessAuditRequestId`, so the redaction logic lives in exactly one
    place.
- `AccessAuditRequestId`: `static String of(HttpRequest<?>)` implements the resolution order above. It caches the
  result under a request attribute named after the class, synchronizing on the request as
  `PolicyEnforcingReferenceReadRepository.overBudget` does. Header names, the pattern, the maximum length and the
  traceparent layout are named constants.
- `AccessAuditSink`: an interface with `void write(AccessAuditRecord record)`, the extension point for other sinks.
  It may block or throw, and the publisher isolates both.
- `LoggingAccessAuditSink`: `@Singleton`, gated by `@Requires(property = ENABLED_PROPERTY, value = "true")`. It writes
  the fluent SLF4J event described above, with a key per field and the summary maps flattened to
  `audit.deniedByReason.<REASON>` and `audit.deniedByPolicy.<uid>`, or rendered as one string; pick one. The logger
  name and the key prefix are public constants, because the IT and the docs use them.
- `AccessAuditPublisher`: `@Singleton`, gated like every other bean of the module. It exists whenever the feature is
  on and does nothing while `audit.enabled` is false.
  - `isEnabled()` (public) reads `audit.enabled` per call. Callers check it before they build a record (see "Audit
    off costs nothing").
  - `publish(AccessAuditRecord)` also returns at once when the audit is disabled, which covers a toggle between the
    check and the publish. Otherwise it `offer`s the record to an
    `ArrayBlockingQueue` of `audit.queue-capacity` and never blocks.
  - A full queue drops the record and increments a dropped counter. A `WARN` with the number dropped since the last
    one is logged at most once per `DROP_WARN_INTERVAL` (a named constant, e.g. 60 s).
  - One daemon worker thread, named `access-audit`, takes records and calls `sink.write`. It is started lazily on the
    first enabled publish.
  - The worker catches every `RuntimeException` from the sink and counts it, with a `WARN` rate-limited the same way,
    then carries on with the next record.
  - `@PreDestroy` stops the worker after draining for at most `SHUTDOWN_DRAIN_TIMEOUT`.
  - It takes a `@Nullable MeterRegistry`, as `CompositionCache` does. Each drop and each sink failure increments
    `Counter.builder(AUDIT_RECORDS_METRIC).tag(OUTCOME_TAG, "dropped"|"failed")`, with
    `AUDIT_RECORDS_METRIC = "tmforum.access-policy.audit.records"` and the tag values as public constants. Without a
    registry, only the internal counters move.
  - The class exposes `droppedCount()` and `failedCount()` (package-private) for tests.

**Configuration:**
- In `AccessPolicyProperties.Audit` (which keeps `enabled = false`), add:
  - `listDetail`: a new enum `ListDetail { SUMMARY, DENIED, ALL }`, default `SUMMARY`. It controls which per-entity
    records a list emits in addition to its summary.
  - `queueCapacity`: an `int`, default `DEFAULT_AUDIT_QUEUE_CAPACITY = 10_000`.
  - A one-line Javadoc on each, in the style of the class.
- In `AccessPolicyConfigurationGuard`:
  - add `typedKey("audit.list-detail", ListDetail.class)` and `typedKey("audit.queue-capacity", Integer.class)` to
    `TYPED_KEYS`;
  - add `PREFIX + ".audit.queue-capacity"` to `POSITIVE_KEYS`.

**Tests** (in `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/`, parameterized where possible):
- `AccessAuditReasonTest`: `@EnumSource(AccessDecision.Source.class)`. Every source maps, and no two sources map to
  the same reason.
- `AccessAuditRecordTest`, parameterized over sources:
  - `detail` is present only for the module-written sources;
  - no field contains the token, a claim value or the fingerprint (build a `Subject` with `TestTokens` or
    `Subject.of`);
  - an anonymous subject renders as `anonymous`;
  - the path carries no query string;
  - `writtenType`/`writtenId` are set only through the contract overload.
- `AccessAuditRequestIdTest`, `@MethodSource` cases:
  - a valid `X-Request-ID` is used;
  - an `X-Request-ID` with CR/LF, spaces or more than 128 characters falls through;
  - a valid `traceparent` gives its trace id;
  - a malformed or all-zero traceparent falls through;
  - with neither header, a UUID is generated;
  - a second call on the same request returns the same id.
- `AccessAuditPublisherTest`:
  - with `audit.enabled` false, the sink is never called and no thread is started;
  - records reach the sink in order;
  - a sink blocked on a latch with capacity 1: N publishes return within a small bound and `droppedCount() == N - 1`
    (the record held by the worker is not counted);
  - a throwing sink: later records are still delivered and `failedCount()` counts the failures;
  - with a `SimpleMeterRegistry`, the `dropped` and `failed` counters match `droppedCount()`/`failedCount()`. With a
    null registry, nothing fails;
  - `@PreDestroy` drains the queue.
- `LoggingAccessAuditSinkTest`: attach a logback `ListAppender` to the audit logger, as in `AccessPolicyCompositionIT`.
  Assert the key-value pairs of both record kinds, and that neither the message nor any pair contains the token.
- Extend `AccessPolicyPropertiesTest` and the guard test: the new defaults bind, an invalid `list-detail` fails the
  boot with the enum hint, and `queue-capacity: 0` fails.

**Acceptance:** `mvn test -pl access-policy -am` passes, and no production class calls the publisher yet.

### Step 2: Publish a record from the get gate, the reference gate and the contract check
Wire the publisher into every single-entity decision point. Lists stay unaudited until Step 3.

**`PolicyEnforcingEntityRepository`:**
- Inject `AccessAuditPublisher`.
- In `gated(request, id, entityClass, failOnOutage)`, read `boolean audited = publisher.isEnabled()` once. When it is
  true, publish `AccessAuditRecord.decision(decision, PolicyScope.CATALOG, type, id, subject, request)` for every
  decision, permit or deny. When it is false, build nothing. This runs before `failOnPdpOutage` and `admits`, so an
  enforced outage still leaves its record.
- `admits(...)` gains a boolean `audited` parameter: whether a per-entity record was published for this decision.
  It logs `OBSERVED_DENIAL` only when `audited` is false. `gated` passes its `audited`. Until Step 3, the list path
  passes `false`. `admits` keeps its enforce/observe semantics and does not publish, because
  the list path in Step 3 must aggregate instead.
- Add a package-private `audit(HttpRequest<?> request, AccessDecision decision, String type, URI id, Subject subject)`
  that the reference gate calls. It returns at once, building nothing, while `publisher.isEnabled()` is false.

**`PolicyEnforcingReferenceReadRepository.admitsUndecidable`:** call `entityDecorator.audit(request, …)` with the
`ENTITY_UNRENDERABLE` decision before `admits`. Readable references are already audited, because `readable` goes
through `gated`.

**`ContractPolicyCheck`:**
- Inject the publisher.
- In `enforce(decision, id, resourceType, resourceId, subject)`, when `publisher.isEnabled()`, publish a
  `CONTRACT_NEGOTIATION` record for every decision, permit or deny, before the observe/throw branch. Pass the request captured in `contractCheckFor`, which
  may be empty.
- The record's resource is the referenced offering (`id`, type from `PolicyEnforcingEntityRepository.resourceType`).
  The written order or quote goes into `writtenType`/`writtenId` (the `resourceType`/`resourceId` that `enforce`
  already receives). For `ENTITY_UNRENDERABLE`, the detail names the written resource as the unrenderable one.
- Log `OBSERVED_CONTRACT_DENIAL` only while the audit is off (the same `isEnabled()` read), because a record is
  always published here otherwise.
- The catalog read the check makes through `gatedOrUnavailable` is already audited as a `catalog` record.

**Tests:**
- Update the constructors in `PolicyEnforcingEntityRepositoryTest`, `ContainerQueryCountTest`,
  `PolicyEnforcingReferenceReadRepositoryTest` and `ContractPolicyCheckTest`. Pass a publisher with a recording sink
  through a small shared test helper in `access-policy/src/test`.
- Add parameterized cases, `@ParameterizedTest` over `Mode` × decision kind (permit / policy deny / PDP failure /
  unreadable / unrenderable / default):
  - exactly one record per get or contract decision, and the same record (minus `timestamp`) in `observe` and
    `enforce`;
  - the enforced `PolicyDecisionPointUnavailableException` and `ContractPolicyDeniedException` still occur, with their
    record already published;
  - the observe `INFO` line appears only with the audit off;
  - a contract record carries the written order's type and id in `writtenType`/`writtenId`. An unrenderable order
    yields `ENTITY_UNRENDERABLE` with a detail naming the written resource.
- Ungoverned classes and reads outside a request publish nothing.
- With the audit off, the record factory is never called: pass a request mock and verify that no attribute is read
  or set on it, so `AccessAuditRequestId` never ran.

**Acceptance:** `mvn test -pl access-policy` passes, and with `audit.enabled` false the behaviour and the logs are
unchanged. Also run `mvn test -pl product-catalog,product-ordering-management,quote -am -DskipITs`, so the shared-model
and controller modules still compile.

### Step 3: List volume control: one summary per list, per-entity records on request
Audit `findEntities` / `findEntitiesPolymorphic` without one record per scanned entity.

**New package-private `ListAudit`** in `access-policy`, created once per list call in
`PolicyEnforcingEntityRepository.list(...)` on the request thread:
- It holds the request, subject, method, path, scope `catalog`, and the requested type(s): the class simple name, or
  the `types` string for the polymorphic case.
- `record(AccessDecision decision, String type, URI id)` is thread-safe, because `PageRefill.admitted` decides with
  `flatMapSequential` at `DECISION_CONCURRENCY`. Use `LongAdder` and a `ConcurrentHashMap`. It:
  - increments the decided, permitted and denied counters;
  - on a deny, increments `deniedByReason`, and `deniedByPolicy` for a non-null uid, until `MAX_SUMMARY_POLICIES`
    distinct uids are held. Past that it only sets `policiesTruncated`;
  - publishes a per-entity `Decision` record when `audit.list-detail` (read per call) is `ALL`, or is `DENIED` and the
    decision denies;
  - returns whether it published a per-entity record. `admit` passes that as `admits(..., audited)`, so the observe
    `OBSERVED_DENIAL` line of a listed entity is suppressed only when that entity got its own record. Under the
    default `summary`, the line stays.
- `undecided(long count)` adds to the `undecided` counter.
- `publishSummary(outcome)` publishes one `ListSummary` exactly once, guarded by an `AtomicBoolean`.

**Wiring in `PolicyEnforcingEntityRepository`:**
- `admit(entity, method, subject, unusable)` gains the `ListAudit` and calls `listAudit.record(...)` for every
  outcome: the unusable-id `ENTITY_UNRENDERABLE` deny with a null id, and every PDP-decided entity. The call happens
  before `failOnPdpOutage`/`admits`.
- `list(...)` publishes the summary alongside `warnUnusable`:
  - `COMPLETED` in `doOnSuccess`;
  - `FAILED` in `doOnError`, covering a `503` outage, a `400` scan-budget error and `ListCapacityExceededException`;
  - `CANCELLED` in `doOnCancel`.
- The summary is emitted in both modes. In `observe` it covers the one page `observed(...)` decided.
  `observed(...)` gets the `ListAudit` and reports items it does not decide as `undecided`:
  - `items.size() - decided` past `max-scan`, where `OBSERVE_PARTIAL_LOG` is logged;
  - all `items.size()` when `ListCapacityExceededException` is swallowed, where `OBSERVE_UNDECIDED_LOG` is logged.

  The outcome stays `COMPLETED`, because the response did complete, and `undecided` explains the gap.
- No summary is published when there is no request or when the type is ungoverned: those paths already return
  before `list`. The audit-off path does reach `list`, so `list` picks `publisher.isEnabled() ? new ListAudit(...) :
  ListAudit.DISABLED` once per call. The no-op instance updates nothing and publishes nothing, so with the audit off
  a list does no per-entity audit work.

**Tests:**
- `ListAuditTest`:
  - concurrent `record` calls from many threads sum correctly;
  - the policy cap sets `policiesTruncated`;
  - the summary is published once even if both error and cancel fire;
  - parameterized over `ListDetail` × permit/deny, the per-entity records are emitted exactly per the table above.
- `PolicyEnforcingEntityRepositoryTest`, parameterized over `ListDetail` and `Mode`:
  - a refilled list over a stub adapter of N entities with K denied emits exactly one summary, with
    `decided`/`denied`/`deniedByPolicy` matching the scan, and 0, K or `decided` per-entity records;
  - an enforced PDP outage emits a `FAILED` summary;
  - an unpaged list (`limit == null`) gives identical records in `observe` and `enforce`;
  - a paged list (`offset` 0, `limit` smaller than the collection, some denied) under `list-detail: all` in both
    modes: every entity `observe` decides is also decided by `enforce`, its per-entity record is equal minus
    `timestamp`, and `enforce` decides at least as many entities. This pins the documented per-decision guarantee
    and the expected difference in the summary counts;
  - with the audit off, `list` uses `ListAudit.DISABLED`: the sink receives nothing and the request id is never
    resolved;
  - in `observe`, a page longer than `max-scan` gives `undecided == items - max-scan`. With the list slots exhausted
    (capacity 0, or a held slot), the summary is `COMPLETED` with `decided == 0` and `undecided == items`;
  - parameterized over `ListDetail` with the audit on and off, in `observe`: the `OBSERVED_DENIAL` line of a listed
    denial appears exactly when no per-entity record was published for it (audit off, or `summary`).

**Acceptance:** `mvn test -pl access-policy` passes, and with the default `summary` setting a list of any size
publishes exactly one record.

### Step 4: `AccessPolicyAuditIT`, documentation and AGENTS.md
**Test sink.** Add `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/RecordingAccessAuditSink.java`.
- It is a `@Singleton` that `@Replaces(LoggingAccessAuditSink.class)`, gated by
  `@Requires(property = "test.access-audit.recording-sink", value = "true")`. Keep the property outside the
  `access-policy.*` prefix, so the guard is not involved and other ITs keep the real sink.
- It records into a thread-safe list and has a switchable `Behaviour { RECORD, SLOW, FAIL }`. `SLOW` sleeps for a
  named duration, e.g. 2 s, per record, and `FAIL` throws.
- It offers `await(count, timeout)` for polling, because emission is asynchronous.
- Do **not** put it in the `access-policy` test-jar: a bean definition there would be on every consumer's test
  classpath.

**`AccessPolicyAuditIT`** in `product-catalog/src/test/java/org/fiware/tmforum/productcatalog/`.
- It follows `AccessPolicyOwnerExemptionIT` and `AccessPolicySubjectResolutionIT`: `@MicronautTest(packages = …,
  contextBuilder = FirstMatchConfigContextBuilder.class)`, `@Property` `access-policy.enabled=true`,
  `access-policy.audit.enabled=true` and the test-sink property, and `AccessPolicyTestSupport` with the stub PDP and
  tokens.
- It switches `mode` and `audit.list-detail` on the `AccessPolicyProperties` bean per test, and invalidates the
  decision cache where `AccessPolicySubjectResolutionIT` does.
- Runs on every storage backend.
- Parameterized cases:
  1. **Record content, enforce vs observe** (`@EnumSource(Mode.class)` × permitted/denied caller, sending a known
     `X-Request-ID`): `GET /productOffering/{id}` of the UC-1 offering produces exactly one record with:
     - `permitted`, `reason=POLICY`, the policy uid `UC1_ACCESS_POLICY_UID`, scope `catalog`, type `ProductOffering`
       and the id;
     - the subject DID, method `GET`, the path without the query, and the sent request id;
     - no field containing the token or any claim value.

     In `observe`, the denied caller gets `200` with a body equal to the permitted caller's, and the record equals the
     `enforce` record except for `timestamp`.
  2. **Reasons**: no policy → `DEFAULT_DECISION`, and the PDP unreachable → `PDP_UNAVAILABLE`, with `detail` and no
     `POLICY` reason. Simulate the outage the way existing ITs do (check `AccessPolicyDefaultsIT` and
     `AccessPolicyScanBudgetIT`, or point a fresh stub at a closed port).
  3. **List volume** (`@EnumSource(ListDetail.class)` × `@EnumSource(Mode.class)`): create e.g. 12 offerings, half
     denied to the caller, and list them with `offset` 0 and `limit` 5. Under `SUMMARY` exactly one `ListSummary`
     arrives (wait, then assert no more arrive), with counts matching the scanned set of that mode: the refilled scan
     in `enforce`, the delegate's 5-item page in `observe`. `DENIED` adds one record per denied scanned entity, and
     `ALL` one per decided entity.
  3a. **List records across modes** (`list-detail: all`): run the same list in both modes. The ids `observe` decided
     are a subset of those `enforce` decided, and for each of them the two records are equal except for `timestamp`
     and `requestId`.
  4. **Bad sink** (`@EnumSource` `SLOW`, `FAIL`): a get and a list answer the same status and body as under `RECORD`,
     and the get completes well under the sink delay. Assert a bound of a named constant, not wall-clock equality.
  5. **Request id**: without the header, every record of one request (list with `ALL`) shares one generated id.
  6. **Audit off**: with `audit.enabled` toggled to false, no record arrives.
- Reference gate (optional if cheap): a `POST /productOffering` referencing a hidden `productSpecification`
  (fixtures from `AccessPolicyReferenceValidationIT`) leaves a `catalog` deny record with method `POST`.

**Docs** (`doc/access-policies/`):
- `ARCHITECTURE.md` § Audit: the record fields, the reason mapping, the summary vs per-entity volume control, the
  request-id resolution, the redaction rules, the logger name and the OTEL agent setting. It also covers:
  - `writtenType`/`writtenId` on contract records, and what `ENTITY_UNRENDERABLE` means there;
  - `undecided` on the summary;
  - the `tmforum.access-policy.audit.records{outcome=dropped|failed}` metric;
  - that finding which listed entity was hidden needs `list-detail: denied`. Under `summary` only the observe
    `INFO` line names it;
  - the observe/enforce guarantee: equal records per decision, but a different set of decisions on paged lists and
    after a would-be denial, with the reasons from the decision above. UC-11 repeats it;
  - that with the audit off no record is built and a list uses no audit state.
- `ARCHITECTURE.md` § Configuration YAML: `audit.list-detail` and `audit.queue-capacity`, with comments.
- `ARCHITECTURE.md` module tree: add `AccessAuditRecord`, `AccessAuditSink`, `LoggingAccessAuditSink`, `ListAudit` and
  `AccessAuditRequestId`.
- Note in UC-11 and TICKETS that an observe `INFO` line is suppressed only when a per-entity record replaces it.
  UC-11's "one audit record per denied entity" flow on a list needs `list-detail: denied`.

**`AGENTS.md`:** extend the `access-policy/` entry with one line: the audit publisher and sink, `audit.*` keys, and
summary-per-list.
_Deferred: step agents may not edit `AGENTS.md`, so this line goes in on the plan branch (`[plan-update]`)._

**Acceptance:** `mvn integration-test -pl product-catalog -Dit.test=AccessPolicyAuditIT -DskipTests` passes on the
default backend (orion-ld, in-memory), and the existing `AccessPolicy*IT` still pass.
