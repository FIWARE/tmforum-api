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
  with two local servers: the JWKS origin and a "proxy". Before writing the proxy assertion, check how the netty
  client in use talks to an HTTP proxy for a plain-http target: absolute-form (`GET http://host/jwks`) or a
  `CONNECT host:port` tunnel (netty's `HttpProxyHandler` tunnels). `com.sun.net.httpserver.HttpServer` routes by path
  and never dispatches a `CONNECT` to a `/jwks` context, so the proxy stub is a raw `ServerSocket` (or a root `/`
  context, if absolute-form is confirmed) that counts every request it receives, whatever the method or target, and
  answers it (`200` with the key set for absolute-form, `200 Connection established` plus a relay to the origin for
  `CONNECT`). The cases assert on that count. Cases:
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
- Findings (micronaut-http-client 5.2.17, recorded during step 1):
  - The client talks to an HTTP proxy only via a `CONNECT` tunnel (netty `HttpProxyHandler`), even for plain http.
  - Without any `services.<id>.*` key, a named client uses the default `HttpClientConfiguration` (case 3 holds).
    With one, `ServiceHttpClientConfiguration` copies the default (proxy, timeouts, `ssl`). Any `services.<id>.ssl.*`
    key replaces the copied `ssl` block as a whole, so nothing from `micronaut.http.client.ssl.*` is merged in.
  - Case 2 does not work out of the box. The service inherits the default `proxy-address`, and
    `resolveProxy` builds `new Proxy(DIRECT, address)`, which throws `IllegalArgumentException` on every request.
    Step 1 adds `DirectProxyAddressListener`, a `BeanCreatedEventListener<ServiceHttpClientConfiguration>` that drops
    the inherited address of every service whose type is DIRECT (Java rejects that combination for any service, so
    it covers `jwks` and `pdp`). It lives in access-policy behind `access-policy.enabled`, like every bean there.
    Step 2 removes that gate instead of copying the class: access-policy is on every module's classpath through
    `common`, so the one ungated copy covers `notifications`, `ngsi` and `ngsihealth` too. Moving it down to `common`
    does not work, since access-policy sits below `common` and its own DIRECT tests would lose the listener. Step 2
    adds a disabled-access-policy `notifications` case to `DirectProxyAddressListenerTest`, and step 3 records the
    listener as the only access-policy bean that does work while access-policy is disabled, in `AGENTS.md`.

### Step 2: Named `notifications` client for hub-callback delivery
Files: `common/src/main/java/org/fiware/tmforum/common/notification/NotificationSender.java`,
`common/src/test/java/org/fiware/tmforum/common/notification/NotificationSenderTest.java` (plus a new context test),
`storage-postgresql/src/main/java/org/fiware/tmforum/storage/postgresql/OutboxProperties.java` (Javadoc),
and `README.md` (the `## Storage backends` / event delivery area, or a short new "HTTP clients" subsection).

- Add `public static final String SERVICE_ID = "notifications"` and `SERVICE_PREFIX` to `NotificationSender`.
  Lombok's `@RequiredArgsConstructor` would drop the qualifier, so replace it with an explicit constructor
  `NotificationSender(@Client(id = SERVICE_ID) HttpClient httpClient)`. Keep the file's 4-space indentation and
  its sparse Javadoc: one line on the constructor about why the client is named.
- `NotificationSenderTest` builds the sender with `new NotificationSender(httpClient)`. It keeps compiling with the
  explicit constructor, so no change is needed beyond what the compiler reports.
- Add one test showing that a `micronaut.http.services.notifications.*` setting reaches delivery and not the default
  client. Use the same origin/proxy stubs as step 1 (the proxy counts every request, whatever its method or target)
  with a callback on a local `HttpServer`, and make it parameterized (named proxy versus default proxy plus
  `notifications` DIRECT; the DIRECT case needs `DirectProxyAddressListener`, ungated as step 1's findings say). The test must resolve `NotificationSender` itself (`ctx.getBean(NotificationSender.class)`)
  and assert where its delivery goes, so a dropped `@Client` qualifier or a constructor that falls back to the default
  client fails it. Do not replace this with a client built through `HttpClientRegistry`/`@Client`: that only tests
  Micronaut's routing. If `common`'s full context pulls in too many beans, shrink the context instead (e.g.
  `ApplicationContext.builder()` with only the packages/properties `NotificationSender` needs, or disable unrelated
  beans by property), but still get the sender from it.
- Docs: in the root `README.md`, list the outgoing client ids and what each one reaches: `ngsi` and `ngsihealth`
  (broker), `notifications` (hub callbacks of both notification paths: TMForum events through `TMForumEventHandler`
  on both backends, and the NGSI-LD-forwarded events through `NgsiLdEventHandler` on the brokers) and, with
  access-policy, `pdp` and `jwks`. Say that callback urls are absolute, so
  `micronaut.http.services.notifications.url` has no effect.
- `storage-postgresql/src/main/java/org/fiware/tmforum/storage/postgresql/OutboxProperties.java`: its Javadoc derives
  the `lease` bound from "connect + read timeout of the notification client" with Micronaut's defaults (30s + 10s).
  Name the client there: the timeouts come from `micronaut.http.services.notifications.*` (falling back to
  `micronaut.http.client.*`), and an operator who raises them must raise `tmforum.outbox.lease` so it still exceeds
  ceil(hubs / `DELIVERY_CONCURRENCY`) x (connect + read timeout). Javadoc only, no code change.
- Acceptance: `mvn test -pl common -am` is green. `TMForumEventHandlerTest`, `NgsiLdEventHandlerTest` and the
  storage-postgresql outbox tests still compile (`mvn test -pl storage-postgresql -am -DskipITs`).

### Step 3: Release note and context files
Files: `release-notes/RELEASE_NOTES_HTTP_CLIENT_IDS.md` (new), `README.md` `## Release notes` table, `AGENTS.md`.

- The release note states:
  - What changed: the key-set fetch uses client id `jwks`, and hub delivery of both notification paths (TMForum
    events and NGSI-LD-forwarded events) uses `notifications`.
  - Why: the ticket's DSC scenario, a proxy plus a privately signed verifier certificate together with hubs.
  - The new prefixes, and the rejected `micronaut.http.services.jwks.url(s)/path`.
  - Compatibility: existing `micronaut.http.client.*` settings keep applying to both until a named prefix is set.
    Use the ssl inheritance behaviour verified in step 1. Moving the settings is optional.
  - Outbox coupling (PostgreSQL): raising the connect or read timeout under `micronaut.http.services.notifications.*`
    (or `micronaut.http.client.*`) requires raising `tmforum.outbox.lease` too, per the bound in `OutboxProperties`.
  - A sample env block for the ticket's scenario, e.g. `MICRONAUT_HTTP_SERVICES_JWKS_PROXY_TYPE: HTTP`,
    `MICRONAUT_HTTP_SERVICES_JWKS_PROXY_ADDRESS`, `MICRONAUT_HTTP_SERVICES_JWKS_SSL_INSECURE_TRUST_ALL_CERTIFICATES`
    (or a truststore), and no global `MICRONAUT_HTTP_CLIENT_*` overrides.
- Add a `next` row for the note to the README release-notes table.
- In `AGENTS.md` (Important Files), add one line: outgoing clients are named (`ngsi`, `ngsihealth`, `notifications`,
  `pdp`, `jwks`), and a new outgoing call gets its own id, never the default `@Client`.
  Step agents must not edit `AGENTS.md`, so the step-3 PR leaves it out and hands it to a plan-mode agent through
  `[plan-update]`, together with a second line: `DirectProxyAddressListener` is the only access-policy bean that does work
  while access-policy is disabled (it drops an inherited `proxy-address` for `proxy-type: direct` on the named
  clients of every module). Do not call it the one ungated bean: `AccessPolicyProperties` has no `@Requires` either.
- Acceptance: the docs only. `mvn clean install -DskipTests -DskipITs` still builds.
