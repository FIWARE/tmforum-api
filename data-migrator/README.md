# Data-Migrator

Migration tool, to support migration of the data-model between TMForum Version 0.32.1 and the current 1.3.x.

## How it works

The migrator loads the entities, using the old version of
the [ngsi-ld-mapping library](https://github.com/wistefan/ngsi-ld-java-mapping), from ContextBroker A
and then creates them with the current version of the library at ContextBroker B. This allows a minimum downtime
migration, by disabling write access to Broker A(while keeping read access)
and switching over to the new broker once migration is finished.
In order to have both library-versions as part of one application the following structure is used:

* the legacy-loader uses the old version for loading data. The 1.2.11 library ships Micronaut 3 beans, so it is no longer
  part of this build and is built from the last Micronaut 3 release, set in `legacy.loader.ref` in [pom.xml](./pom.xml)
* module [update-writer](./update-writer) to use the new version for writing data
* module [migrator](./migrator) to load both libraries into different classloaders and transfer objects between them

## Build the legacy-loader

The container image builds it automatically. To build the jar locally, check out the release from `legacy.loader.ref` (1.18.3 below) and build it with
JDK 17:

```shell
    git fetch --no-tags https://github.com/FIWARE/tmforum-api tag 1.18.3
    git worktree add /tmp/legacy-loader 1.18.3
    mvn -f /tmp/legacy-loader/pom.xml -pl data-migrator/legacy-loader -am package -DskipTests -DskipITs
```

The jar is written to `/tmp/legacy-loader/data-migrator/legacy-loader/target/legacy-loader-0.1.jar`.

## Limitation: the migrated domain model is pinned to the legacy-loader release

The legacy-loader jar contains the domain classes of `legacy.loader.ref`, and the entities it hands to the
`update-writer` are instances of those classes. `JavaObjectMapper` reads their mapping annotations
(`@AttributeGetter`, `@AttributeSetter`, `@EntityType`, ...), so the migrated data carries the attribute names of
that release and not of the current one.

With `legacy.loader.ref` at `1.18.3` these attributes differ from the current domain model:

| Class                                 | Written as     | Current        |
|---------------------------------------|----------------|----------------|
| `RefEntity.atReferredType`            | `@referredType`| `atReferredType` |
| `RelatedProductOrderItemRef.atReferredType` | `@referredType` | `atReferredType` |
| `TMForumSubscription.query`/`rawQuery`| unescaped      | forbidden characters escaped |

Entities using them have to be fixed up in the target broker after the migration. The list grows with every later
change to a mapping annotation, so check it against the diff between `legacy.loader.ref` and the release you migrate
to before running a migration.

## Run

The migration tool can either be run directly as a jar:

```shell
    java -jar ./migrator/target/migrator-0.1.jar  --help
    java --add-opens java.base/java.lang=ALL-UNNAMED -jar ./migrator/target/migrator-0.1.jar -rB http://localhost:8080 -wB http://localhost:1026 -ll /tmp/legacy-loader/data-migrator/legacy-loader/target/legacy-loader-0.1.jar -uw update-writer/target/update-writer-0.1.jar 
```

Or as a container:
```shell
    docker run --env READ_BROKER="http://my-read-broker.org" --env WRITE_BROKER="http://my-write-broker.org"  quay.io/fiware/tmforum-migrator
```
## postgresql-migrator

[postgresql-migrator](./postgresql-migrator) moves a broker-backed deployment (Orion-LD or Scorpio) onto the PostgreSQL
backend, and back. It also backfills inline references for deployments that stay on the broker. It reads and writes
through the application's own domain model and storage adapters (it depends on `all-in-one`), so the stored documents
come out exactly as the application writes them. The step-by-step procedure is in
[RUNBOOK_POSTGRESQL.md](./RUNBOOK_POSTGRESQL.md).

### Commands

| Command                 | What it does |
|-------------------------|--------------|
| `import`                | Copies every entity from the broker into `tmforum.entity`, keeping `createdAt`/`modifiedAt` and firing no TMForum event. Seeds `version` `0.0.1` on versioned types that have none. `--backfill-references` runs the PostgreSQL backfill right after a successful import. |
| `backfill-references`   | `--target postgresql`: one SQL transaction that fills the absent fields (`name`, `href`, ...) of stored references from their local targets. `--target broker`: the same on the broker, for deployments that stay on NGSI-LD. Only the 81 relationships that were resolved on read before inline references are touched; a field the reference already carries is never replaced. |
| `verify`                | Compares broker and PostgreSQL: counts per type, every top-level attribute, a field-level diff (all entities of small types, a sample otherwise) and the escaping of hub queries. `--direction export` checks an `export` instead of an `import`. |
| `replay`                | Sends captured API requests to the broker-backed and the PostgreSQL-backed deployment and diffs the responses. |
| `export`                | The rollback: copies PostgreSQL back into an empty broker and registers a new NGSI-LD subscription per hub, notifying `--notification-endpoint`. |
| `cleanup-subscriptions` | After the rollback window: deletes the broker subscriptions of the hubs and drops the hubs' `subscription` attribute in PostgreSQL. Needs `--confirm-cutover-final`. |
| `migrate-access-policies` | Moves each offering's and specification's legacy access policy (a term's `accessPolicy`, the `authorizationPolicy` characteristic) to its top-level `accessPolicy` (see [DECISIONS.md AP-11](../doc/access-policies/DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)), on `--storage broker` or `--storage postgresql`, and flags bodies whose visibility or orderability changes. See [below](#migrate-access-policies). |

Every command takes `--dry-run`, prints a report per type and exits non-zero on any failure. `--help` on a command
lists all of its options.

### Common options

| Option                                   | Default                 | Description |
|------------------------------------------|-------------------------|-------------|
| `--broker-url`                           | `http://localhost:1026` | NGSI-LD broker of the broker-backed deployment. |
| `--broker-type`                          | `orion-ld`              | `orion-ld` or `scorpio`. |
| `--tenant`                               | none                    | NGSI-LD tenant, as `general.tenant` of the deployment. |
| `--source-escaped`                       | `true`                  | `general.escape-forbidden-characters` of the broker-backed deployment. |
| `--replace-on-update`                    | none                    | `general.replace-on-update` of the deployment; required by `backfill-references --target broker` on Scorpio. |
| `--pg-host`, `--pg-port`, `--pg-db`      | `localhost`, `5432`, `tmforum` | PostgreSQL; env `POSTGRES_HOST`, `POSTGRES_PORT`, `POSTGRES_DB`. |
| `--pg-user`, `--pg-password`             | `tmforum`               | env `POSTGRES_USER`, `POSTGRES_PASSWORD`. |
| `--types`                                | all mapped types        | `import`, `verify`, `export`: the entity types to handle. |
| `--page-size`                            | `100`                   | Entities per broker request; Orion-LD caps it at 1000. |
| `--resume`                               | off                     | `import`/`export`: continue an interrupted run, skipping ids that are already stored. |
| `--fail-fast`                            | off                     | `import`/`export`: stop at the first failure. |

`micronaut.environments` and `MICRONAUT_ENVIRONMENTS` must not be set: the migrator sets the environments of its
broker and PostgreSQL contexts itself.

### `migrate-access-policies`

The scoped policies were replaced by one plain `accessPolicy` per entity, a top-level schema extension
([tmf-access-policy.json](../extension-schemas/tmf-access-policy.json)) (see [DECISIONS.md AP-11](../doc/access-policies/DECISIONS.md#ap-11--one-plain-access-policy-as-a-schema-extension)). This command moves the legacy bindings there.
It works on one store, so a PostgreSQL-only deployment needs no broker:

```shell
    java -jar postgresql-migrator.jar migrate-access-policies --storage postgresql \
        --schema-location https://schemas.example.org/tmf-access-policy.json \
        --access-policy-config /path/to/the/api/application.yaml            # dry run, the default
    java -jar postgresql-migrator.jar migrate-access-policies --storage broker --broker-url http://orion-ld:1026 \
        --schema-location https://schemas.example.org/tmf-access-policy.json \
        --access-policy-config /path/to/the/api/application.yaml --apply [--remove-legacy]
```

- Run the dry run against the live storage **before** deploying the new API version: it only reads, and its flags
  name the entities whose visibility or orderability changes with the deploy. A successful dry run exits `3` when it
  reports `contract-policy-dropped`, `governs-orders`, `unorderable` or `refused-at-use`, so a rollout pipeline can
  stop on it; `0`
  means no order finding is left, and a failure exits `1` as for every command.
- For every `ProductOffering`, `ProductSpecification` and `ServiceSpecification` it collects the legacy bodies and
  writes the single distinct one, verbatim, as top-level `accessPolicy`, setting `@schemaLocation` to
  `--schema-location` where it is absent. The option is required and has no default: it names the deployment's
  own copy of `tmf-access-policy.json` (or a schema that `allOf`s it), so the stored entities never depend on a
  schema served from outside the deployment
  ([Hosting the schema](../doc/access-policies/README.md#hosting-the-schema)). It skips, and reports,
  an entity with more than one distinct body (`skipped-manual-merge`: it never merges ODRL), one whose top-level
  `accessPolicy` differs (`conflict`; an equal one is `skipped-equal`) and one with a foreign `@schemaLocation`
  (`skipped-custom-schema`: that schema must `allOf` `tmf-access-policy.json`). A term's `contractPolicy` is never
  moved; it is reported as `contract-policy-dropped`, as its rules no longer apply.
- `--remove-legacy` also removes the `authorizationPolicy` characteristic in the same write. A term's
  `accessPolicy` always stays, because `fdsc-edc` still reads it as the EDC access policy. The characteristic list is
  written whole, so freeze writes on specifications while an `--apply --remove-legacy` run is going; a plain
  `--apply` writes only the attributes it adds and needs no freeze. Order activation applies the characteristic to
  the purchased service, so do not pass `--remove-legacy` while it still reads it
  ([upgrade procedure](../doc/access-policies/README.md#upgrading-to-one-plain-access-policy)).
- Flags are reported and never written; see [Report flags](#report-flags).
- A PostgreSQL page that fails to map is read again row by row: an unmappable row is reported as an error by its
  offset, and the rest of the type is still covered.
- `--access-policy-config` is the API's configuration file (YAML or properties); only its
  `access-policy.resource-constraints.*` keys and `access-policy.pdp.matches-action` are read, so the flags expand
  prefixes and `@context`s, and check orderability, exactly as the deployed API does. Without it the defaults apply
  (`matches-action: true`), and the report's header says so.
- Writes go through the storage adapter, so they fire no TMForum event and write no outbox row. On the broker, its
  own NGSI-LD subscriptions are still notified of every write. The command is idempotent: a second `--apply` run
  changes nothing.

#### Report flags

| Flag | Means | What to do |
|------|-------|------------|
| `contract-policy-dropped` | a term carries a `contractPolicy`, which is no longer read; its rules no longer gate orders | write the offering's top-level `accessPolicy` by hand before deploying, with a `use` permission for whoever may order it |
| `governs-orders` | a migrated legacy body now also governs `use` | if the entity should stay orderable, write its top-level `accessPolicy` by hand before deploying (its access rules plus a `use` permission); do not edit the legacy body, which `fdsc-edc` or order activation also reads ([upgrade procedure](../doc/access-policies/README.md#upgrading-to-one-plain-access-policy)) |
| `unorderable` | an existing top-level `accessPolicy` has no `use`-applicable permission | add a `use` permission to it if the entity should stay orderable |
| `refused-at-use` | the order and quote check refuses the body without asking the PDP: with `pdp.matches-action: true` (the default) a `use`-applicable rule or a policy-level key may constrain the resource, with `false` any rule does (a `read` rule's owner clause or `odrl:target` included). Raised for an existing top-level `accessPolicy` and for a migrated body | constrain only the caller's attributes on those rules; a flag on a `read` rule appears only under `matches-action: false`, so set `true` if the PDP matches on action ([POLICY_EXAMPLES § Actions](../doc/access-policies/POLICY_EXAMPLES.md#actions-which-permission-is-evaluated-where)) |
| `hidden-on-deploy` | the body has no `read`-applicable permission (on any binding, catalogs and categories included) | add a `read` permission where the entity should stay visible; for a `use`-only body this matters only under exact action matching at the PDP |
| `previously-unreadable` | the previous release failed closed on this body; it is now sent to the PDP whole | review it: it may permit now |
| `previously-ignored-rules` | the previous release could read the body but dropped some rules at `read` (unscoped, or scoped other than `catalog`); they now reach the PDP at `read` | review them: they may narrow or widen visibility |
| `previously-not-read` | a top-level `accessPolicy` on an offering or specification, a binding the previous release did not read there; it now governs `read` and `use`. Not raised for a copy of a legacy body the entity still carries, as after an earlier `--apply` | review it before deploying |

The two `previously-*` checks of a body replay the previous release's policy reader with its fixed vocabulary:
a missing or ambiguous `odrl:uid`/`@id`, an untrusted remote `@context`, `@vocab`, an uninterpreted or disallowed
key, `odrl:inheritFrom`, a malformed rule and every `dspace:scope` error. The one reason they cannot replay is an
`odrl:uid` shared by different bodies along the entity's composition, which the previous release also failed
closed on.

### Build and run

```shell
    mvn install -pl data-migrator/postgresql-migrator -am -DskipTests -DskipITs
    java -jar data-migrator/postgresql-migrator/target/postgresql-migrator-0.1.jar import --help
```

The image is built with `mvn install -Poci -pl data-migrator/postgresql-migrator -am -DskipTests -DskipITs`; the
arguments after the image name are the command:

```shell
    docker run --env POSTGRES_HOST=postgres.example.org --env POSTGRES_PASSWORD=secret \
        quay.io/fiware/tmforum-postgresql-migrator import --broker-url http://orion-ld:1026 --dry-run
```

### Tests

`mvn test -pl data-migrator/postgresql-migrator` runs the unit tests. The ITs need a broker, so run them with
`-Dbroker=orion-ld` or `-Dbroker=scorpio` (and `-Dcache=in-memory|redis`). `MigrationRehearsalIT` rehearses the
whole runbook with two in-process `all-in-one` servers: import, backfill, verify, replay of
[requests.jsonl](./postgresql-migrator/src/test/resources/replay/requests.jsonl), writes on PostgreSQL, `export`,
then replay again. It also checks that every restored hub owns its NGSI-LD subscription to `--notification-endpoint`
(the broker path's DeleteEvent channel), and that both hubs get a create notification from the restored broker
deployment. That deployment sends the notification in-process from the restored hub entities.

### `replay` capture format

`replay` reads a JSON-lines file, one captured API request per line:

```json
{"method": "GET", "path": "/tmf-api/productCatalogManagement/v4/productOffering?limit=10", "headers": {"Accept": "application/json"}}
{"method": "PATCH", "path": "/tmf-api/productCatalogManagement/v4/productOffering/urn:ngsi-ld:product-offering:1", "headers": {"Content-Type": "application/merge-patch+json"}, "body": {"name": "renamed"}}
```

- `method` and `path` are required; `path` starts with `/` and keeps its query string.
- `headers` is optional and sent as captured, except `Host`, `Content-Length`, `Connection`, `Expect`, `Upgrade`,
  `Transfer-Encoding` (set by the HTTP client) and `Accept-Encoding` (dropped so both deployments answer uncompressed
  and the bodies can be compared as JSON).
- `body` is optional: a JSON string is sent as its text, any other JSON value as JSON.

Each request goes to `--broker-base-url` and `--postgres-base-url`, and the status and JSON bodies are diffed. The diff
ignores object key order, the server host of every absolute `href`, every field but `id` and `href` of a reference to
an `--external-host`, and the JSON pointers in `--ignore` (`*` matches one key or index, `**` any depth; a trailing
`**` drops everything below its parent, which stays as an empty list or object). Lists are compared as sets only for
paths matched by `--unordered-paths`. `POST`, `PUT`, `PATCH` and `DELETE` are skipped unless `--include-writes` is
set, which is meant for rehearsal environments only. The per-request diffs go to `--report`
(default `replay-report.json`), and the command exits non-zero on any difference or failed request.
