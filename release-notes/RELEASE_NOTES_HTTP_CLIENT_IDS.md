# Release Notes: separate http clients for the key-set fetch and hub delivery

## Overview

The access-policy key-set fetch (`access-policy.jwt.jwks-uri`) and the hub-callback delivery both used Micronaut's
unnamed default http client. A proxy, truststore or timeout set for one of them therefore applied to the other as
well. Each now has its own client id, so `micronaut.http.services.<id>.*` configures one without touching the other.
They join the existing named clients `ngsi`, `ngsihealth` and `pdp`. The full table is in the README section
[Outgoing HTTP clients](../README.md#outgoing-http-clients).

## Why

In a Data Space Connector deployment, the verifier publishing the token signing keys is often reachable only through
a proxy and serves a certificate signed by a private CA. With one shared client, the only way to reach it was
`micronaut.http.client.proxy-*` plus `micronaut.http.client.ssl.*`. Every hub callback then went through that proxy
and trusted that CA too: callbacks outside the proxy's reach failed, and a trust-all setting meant for the verifier
disabled certificate checks for every listener.

## What changed

| Client id       | Used by                                                                                                                                                 | Prefix                                    |
|-----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------|
| `jwks`          | the key-set fetch of access-policy (`HttpJwkSetProvider`)                                                                                                | `micronaut.http.services.jwks.*`          |
| `notifications` | hub delivery of both notification paths: TMForum events (`TMForumEventHandler`, both backends) and the NGSI-LD-forwarded events (`NgsiLdEventHandler`, broker backends only) | `micronaut.http.services.notifications.*` |

* **Endpoint keys are rejected for `jwks`.** The fetch sends the absolute `jwt.jwks-uri` as it is, so
  `micronaut.http.services.jwks.url`, `.urls` and `.path` would be ignored silently. While access-policy is enabled,
  any of them fails the boot with a message pointing at `access-policy.jwt.jwks-uri`. For `notifications` the
  callback urls are absolute too, so a `url` there has no effect.
* **`proxy-type: direct` works on every named client.** A named service copies the default `proxy-address`, and
  Micronaut then fails every request with a DIRECT proxy that carries an address. `DirectProxyAddressListener` drops
  the inherited address, so `micronaut.http.services.<id>.proxy-type: direct` opts a client out of a proxy set on
  the default client. It applies to every named client of every module (`jwks`, `pdp`, `notifications`, `ngsi`,
  `ngsihealth`), whether or not access-policy is enabled.

## Compatibility

* **No configuration change is needed.** While no key exists under `micronaut.http.services.jwks.*` or
  `micronaut.http.services.notifications.*`, that client uses `micronaut.http.client.*` exactly as before. Moving
  the settings to the named prefixes is optional.
* **Inheritance once a named key is set.** The service copies the default settings (proxy, timeouts, ssl) and
  overrides them key by key, with one exception: a single `micronaut.http.services.<id>.ssl.*` key replaces the
  whole default `ssl` block. Nothing from `micronaut.http.client.ssl.*` is merged into it, so repeat every ssl key
  the client still needs.
* **Proxy credentials are inherited.** A service that sets its own `proxy-address` still copies the default
  `proxy-username`/`proxy-password`; set or override those as well.

## Outbox lease (PostgreSQL)

On PostgreSQL, TMForum events are delivered from the outbox, and `tmforum.outbox.lease` (default `10m`) must exceed
the time a batch may take: ceil(hubs / delivery concurrency) x (connect + read timeout) of the `notifications`
client, for the most hubs any one event reaches. Hubs are delivered 16 at a time. At Micronaut's defaults
(30s + 10s), 100 hubs take 7 x 40s = 280s, and the default lease covers up to 224 hubs per event (14 x 40s = 560s).
One event can reach up to 10,000 hubs (100 pages of 100), which takes 625 x 40s, about 7h. A deployment with more
than 224 hubs on one event must raise `tmforum.outbox.lease` to match. Raising the connect or read timeout under
`micronaut.http.services.notifications.*`, or under `micronaut.http.client.*` while no `notifications` key is set,
means raising `tmforum.outbox.lease` too. Otherwise another instance claims the rows again while they are still
being delivered. The bound is documented on
[OutboxProperties](../storage-postgresql/src/main/java/org/fiware/tmforum/storage/postgresql/OutboxProperties.java).

## Example

Key set behind a proxy with a privately signed certificate, hubs delivered directly. Leave every
`MICRONAUT_HTTP_CLIENT_*` override unset, so the `notifications` client keeps Micronaut's defaults:

```yaml
env:
  ACCESS_POLICY_ENABLED: "true"            # plus the PDP and jwt settings of access-policy/README.md
  ACCESS_POLICY_JWT_JWKS_URI: https://verifier.example.org/.well-known/jwks
  MICRONAUT_HTTP_SERVICES_JWKS_PROXY_TYPE: HTTP
  MICRONAUT_HTTP_SERVICES_JWKS_PROXY_ADDRESS: proxy.example.org:3128
  # trust the private CA ...
  MICRONAUT_HTTP_SERVICES_JWKS_SSL_TRUST_STORE_PATH: file:/etc/verifier/truststore.p12
  MICRONAUT_HTTP_SERVICES_JWKS_SSL_TRUST_STORE_PASSWORD: changeit
  MICRONAUT_HTTP_SERVICES_JWKS_SSL_TRUST_STORE_TYPE: PKCS12
  # ... or, for tests only, skip the certificate check of the key-set fetch alone
  # MICRONAUT_HTTP_SERVICES_JWKS_SSL_INSECURE_TRUST_ALL_CERTIFICATES: "true"
```

If a deployment already routes everything through `MICRONAUT_HTTP_CLIENT_PROXY_*` and only the hubs must bypass it,
set `MICRONAUT_HTTP_SERVICES_NOTIFICATIONS_PROXY_TYPE: DIRECT` instead.
