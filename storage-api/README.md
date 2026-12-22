# storage-api

The storage-neutral persistence port of the TMForum APIs. Controllers and services in `common` and in the API
modules depend only on the types in `org.fiware.tmforum.storage`. A backend provides an adapter that implements
them. There are two adapters: the PostgreSQL one in
[storage-postgresql](../storage-postgresql/README.md), the default, and the NGSI-LD one in `common`
(`org.fiware.tmforum.common.repository.NgsiLdEntityRepository`), active in the Micronaut environment `orion-ld` or
`scorpio`; see [Storage backends](../README.md#storage-backends). Both backends are permanent, so the port is a public
contract.

The Javadoc of the types is the contract. This file is only a map of it.

## Read/write split

| Interface                 | Purpose                                                                    |
|---------------------------|----------------------------------------------------------------------------|
| `EntityReadRepository`    | `get`, `findEntities`, `findEntitiesPolymorphic` (paged in a `PagedResult`) |
| `EntityWriteRepository`   | `createDomainEntity`, `updateDomainEntity`, `deleteDomainEntity`           |
| `EntityRepository`        | both of the above, what most controllers inject                            |
| `ReferenceReadRepository` | `referenceExists`/`findReference`/`findReferences`, returning `StoredReference` |

Inject the narrowest interface you need. ArchUnit fails the build in three cases. In `common`'s
`StorageBoundaryTest`, code outside the adapter package references one of the four concrete adapter classes, or
a `..rest..` class references `HttpClientResponseException`. In `all-in-one`'s `ControllerStorageBoundaryTest`,
API-module code (outside `common`) references a concrete class of `common.repository` or NGSI-LD types. `common`
itself is not NGSI-free: subscriptions, notifications, mapping and caching use NGSI-LD types on purpose.

NGSI-LD subscriptions (`SubscriptionRepository` in `common`) are broker-only and are not part of the port.

`ReferenceValidationService` checks all references of one list with a single `findReferences` call. Its default
fans out to `findReference`, which is what the NGSI-LD adapter uses. The PostgreSQL adapter overrides it with one
query.

## Errors

An adapter signals every failure as a `StorageException` with a `StorageOperation` (the backend step that failed:
READ, LIST, CREATE, UPDATE, DELETE) and a `StorageErrorReason` (NOT_FOUND, CONFLICT, INVALID_DATA,
PARTIAL_UPDATE, UNAVAILABLE, UNKNOWN). The one exception is `get` for a class the backend cannot persist: it throws
`IllegalArgumentException` synchronously, which renders as a 400, so do not wrap it. `common` renders the HTTP
response at the call site or in `StorageExceptionHandler`. The cause is kept for logging only, and the response
depends on (operation, reason) alone.

## References

A reference (a `RefEntity` and its subclasses, any relationship target) is stored inline as the writer sent it,
the extra fields of subclasses included, and returned exactly as written. No adapter resolves a reference on read:
a field the writer omitted stays absent, and creating, renaming or deleting the target changes nothing. List order
is not part of the rule (NGSI-LD does not define the order of attribute instances), but every written entry comes
back once. An update replaces only the reference attributes it carries. One exception: customer-bill
`FinancialAccountRef.accountBalance` is not stored yet and reads back absent. Its encoding is an open decision, and
the guard test in `all-in-one` exempts that getter by name until it is made.

The contract cases `createdReferencesRoundTripIntact`, `updateKeepsUntouchedReferences` and
`getDoesNotResolveReferences` pin this. An adapter has to supply a `ReferenceFixture` through `referenceFixture()`
to run them; ticket 6 has to pass them. On Orion-LD in append mode an update merges a carried reference list into
the stored one by datasetId (`KnownDeviation.REFERENCE_LIST_UPDATE_MERGES`).

`StoredReference.version` is the target's current version label. It is `''` unless the stored type is in
`VersionedEntity.VERSIONED_TYPES`, on every adapter, so an extension property called `version` on any other type is
ignored. `ReferenceValidationService` uses it for the pin rule: a reference with a non-empty `version` resolves only
when it equals the target's current version exactly, and one without a version resolves whatever the target's
version is. A pinned reference to a target whose version is `''` is rejected.

## Update semantics

`updateDomainEntity` writes only the attributes the entity carries. Null fields stay untouched, and an emptied list is
cleared (it reads back absent or empty). A carried empty object keeps the stored one, and extension values,
empty ones included, read back as sent (`KnownDeviation.EMPTIED_EXTENSION_LIST_READS_BACK_EXPANDED` on Orion-LD). A
carried list replaces the stored one; on Orion-LD in append mode the broker
merges it by datasetId instead (see the `updateDomainEntity` Javadoc). An absent id fails with NOT_FOUND and operation
UPDATE. The NGSI-LD replace mode reports READ instead, which renders differently; ticket 6 has to decide this open
parity question (see the `updateDomainEntity` Javadoc). The update never creates the entity and never completes
silently.

The list methods take an `EntityQuery` (`org.fiware.tmforum.storage.query`): a backend-neutral filter tree and sort
keys, which each adapter renders into its own query language.

## Adding an adapter

1. Depend on `storage-api` and `common`, nothing else from this build.
2. Implement `EntityRepository` and `ReferenceReadRepository`, and throw `StorageException` on every failure,
   except the synchronous `IllegalArgumentException` of `get` described under *Errors*.
3. Run the contract against the live backend: depend on the `storage-api` test-jar (`<type>test-jar</type>`,
   scope `test`), then extend `AbstractEntityRepositoryContractTest` and
   `AbstractReferenceReadRepositoryContractTest`, and supply a `ReferenceFixture` through `referenceFixture()`.
   `product-catalog`'s `NgsiLd*ContractIT` show how. A backend that cannot meet a rule yet declares it in
   `knownDeviations()`. The affected cases then assert today's behaviour, so a fix fails the case instead of
   passing silently.
4. Annotate both beans with `@StorageAdapter` and select them through `@Requires` alone (`env = postgresql` for
   the PostgreSQL adapter, `notEnv = postgresql` for the broker adapter), so exactly one adapter of each interface
   is in the context. An adapter is never `@Primary`. A decorator is `@Primary`, injects
   `@StorageAdapter EntityRepository` (or `ReferenceReadRepository`), never names an adapter class and does not
   carry the qualifier itself; `@Replaces` does not work, as it hides the adapter from the decorator too.
   NGSI-LD subscriptions are not part of the port: the `SubscriptionRepository` (`NgsiLdSubscriptionRepository`)
   is broker-only, and the subscription controllers take it as optional, so a backend without a broker needs none.

The known deviations of the NGSI-LD adapter are listed in `KnownDeviation` and in the port Javadoc.
