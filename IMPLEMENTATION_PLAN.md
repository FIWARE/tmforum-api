# Implementation Plan: [TMF] The access-policy JWKS fetch shares the default http client with the hub notifications

## Overview
`HttpJwkSetProvider` (access-policy) and `NotificationSender` (common) both inject the unnamed default Micronaut
`HttpClient`. Any proxy, truststore or timeout a deployment sets for the key-set fetch therefore also applies to
hub-callback delivery. Each of them gets its own client id (`jwks`, `notifications`), so
`micronaut.http.services.<id>.*` can configure one without touching the other. This follows the existing named
clients `pdp`, `ngsi` and `ngsihealth`.

## Steps

### Step 1: Named `jwks` client for the key-set fetch
Files: `access-policy/src/main/java/org/fiware/tmforum/accesspolicy/HttpJwkSetProvider.java`,
`AccessPolicyConfigurationGuard.java`, tests in `access-policy/src/test/java/org/fiware/tmforum/accesspolicy/`,
`access-policy/README.md`, `doc/access-policies/ARCHITECTURE.md` (config block around line 1273).

- In `HttpJwkSetProvider`, add `static final String SERVICE_ID = "jwks"` and
  `static final String SERVICE_PREFIX = "micronaut.http.services." + SERVICE_ID`, following
  `PolicyDecisionPoint.SERVICE_ID`/`SERVICE_PREFIX`. Inject `@Client(id = SERVICE_ID) HttpClient`.
  `jwt.jwks-uri` stays absolute and is used as it is now, so the request does not change.
- The request uri is absolute, so `micronaut.http.services.jwks.url`, `.urls` and `.path` would be silently ignored.
  `AccessPolicyConfigurationGuard` rejects them while enabled, with a message that points at `jwt.jwks-uri`. This
  follows how it already treats leftover or conflicting PDP keys. Add the matching cases to the guard's existing
  parameterized test.
- Tests: add a parameterized test, either in `HttpJwkSetProviderHttpTest` or in a new
  `HttpJwkSetProviderClientTest`. It starts `ApplicationContext.run(config)` like `resolvesAgainstTheFetchedKeys`,
  with two local `com.sun.net.httpserver.HttpServer`s: the JWKS origin and a "proxy". The proxy is a plain HTTP
  server that receives absolute-form requests and counts hits on `/jwks`. Cases:
  1. `micronaut.http.services.jwks.proxy-type=http` plus `proxy-address` set to the proxy: the fetch goes through
     the proxy.
  2. The default client is proxied (`micronaut.http.client.proxy-*`) and `micronaut.http.services.jwks.proxy-type=direct`:
     the fetch reaches the origin and the proxy sees nothing. This is the ticket's scenario.
  3. Only `micronaut.http.client.proxy-*` is set and there is no `jwks` service config: the fetch still uses the
     default settings. This checks backward compatibility.
  If case 3 fails, record the actual Micronaut fallback behaviour and stop. Do not work around it silently.
- Also confirm, by reading the source of the `micronaut-http-client` version in use, whether
  `micronaut.http.client.ssl.*` still applies to a named client once any `micronaut.http.services.jwks.*` key exists
  (`ServiceHttpClientConfiguration` and `ServiceSslClientConfiguration`). The docs must state the real behaviour.
- Docs: add a row for `micronaut.http.services.jwks.*` to the `access-policy/README.md` config table, next to
  `jwt.jwks-uri`. It carries proxy, ssl and timeouts for the key-set fetch only. `url`, `urls` and `path` are
  rejected. Without the prefix, `micronaut.http.client.*` applies as before. Add one comment line in the
  ARCHITECTURE.md config sample.
- Acceptance: `mvn test -pl access-policy -am` is green, and no other bean in access-policy injects the default
  client.

### Step 2: Named `notifications` client for hub-callback delivery
Files: `common/src/main/java/org/fiware/tmforum/common/notification/NotificationSender.java`,
`common/src/test/java/org/fiware/tmforum/common/notification/NotificationSenderTest.java` (plus a new context test),
and `README.md` (the `## Storage backends` / event delivery area, or a short new "HTTP clients" subsection).

- Add `public static final String SERVICE_ID = "notifications"` and `SERVICE_PREFIX` to `NotificationSender`.
  Lombok's `@RequiredArgsConstructor` would drop the qualifier, so replace it with an explicit constructor
  `NotificationSender(@Client(id = SERVICE_ID) HttpClient httpClient)`. Keep the file's 4-space indentation and
  its sparse Javadoc: one line on the constructor about why the client is named.
- `NotificationSenderTest` builds the sender with `new NotificationSender(httpClient)`. It keeps compiling with the
  explicit constructor, so no change is needed beyond what the compiler reports.
- Add one test showing that a `micronaut.http.services.notifications.*` setting reaches delivery and not the default
  client. Use the same local-server/proxy pattern as step 1 with a callback on a local `HttpServer`, and make it
  parameterized (named proxy versus default proxy plus `notifications` DIRECT). Build a minimal `ApplicationContext`
  and get `NotificationSender` from it. If starting `common`'s context pulls in too many beans, build the client
  through `HttpClientRegistry`/`@Client` in a small `@MicronautTest` like `ServerWiringRegressionTest`.
- Docs: in the root `README.md`, list the outgoing client ids and what each one reaches: `ngsi` and `ngsihealth`
  (broker), `notifications` (TMForum hub callbacks, both backends) and, with access-policy, `pdp` and `jwks`. Say that
  callback urls are absolute, so `micronaut.http.services.notifications.url` has no effect.
- Acceptance: `mvn test -pl common -am` is green. `TMForumEventHandlerTest`, `NgsiLdEventHandlerTest` and the
  storage-postgresql outbox tests still compile (`mvn test -pl storage-postgresql -am -DskipITs`).

### Step 3: Release note and context files
Files: `release-notes/RELEASE_NOTES_HTTP_CLIENT_IDS.md` (new), `README.md` `## Release notes` table, `AGENTS.md`.

- The release note states:
  - What changed: the key-set fetch uses client id `jwks` and hub delivery uses `notifications`.
  - Why: the ticket's DSC scenario, a proxy plus a privately signed verifier certificate together with hubs.
  - The new prefixes, and the rejected `micronaut.http.services.jwks.url(s)/path`.
  - Compatibility: existing `micronaut.http.client.*` settings keep applying to both until a named prefix is set.
    Use the ssl inheritance behaviour verified in step 1. Moving the settings is optional.
  - A sample env block for the ticket's scenario, e.g. `MICRONAUT_HTTP_SERVICES_JWKS_PROXY_TYPE: HTTP`,
    `MICRONAUT_HTTP_SERVICES_JWKS_PROXY_ADDRESS`, `MICRONAUT_HTTP_SERVICES_JWKS_SSL_INSECURE_TRUST_ALL_CERTIFICATES`
    (or a truststore), and no global `MICRONAUT_HTTP_CLIENT_*` overrides.
- Add a `next` row for the note to the README release-notes table.
- In `AGENTS.md` (Important Files), add one line: outgoing clients are named (`ngsi`, `ngsihealth`, `notifications`,
  `pdp`, `jwks`), and a new outgoing call gets its own id, never the default `@Client`.
- Acceptance: the docs only. `mvn clean install -DskipTests -DskipITs` still builds.
