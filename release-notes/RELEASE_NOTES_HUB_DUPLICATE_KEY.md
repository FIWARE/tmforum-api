# Release Notes: hub duplicate detection by registration key

## Overview

`POST /hub` answers `409` when a listener registers a callback that is already registered with the same query.
On Scorpio that check missed, or failed outright, for callbacks holding characters the broker's query language
reads as syntax. The check no longer puts the callback into a storage query: it filters on a derived
**registration key**, the SHA-256 of the callback and the raw query.

## The defect

The duplicate check found the stored hub with a query on its `callback` attribute, i.e. it rendered a
client-supplied URL into the backend's query language as a string literal. Scorpio mis-parses such a literal.
Measured with product-catalog, two identical `POST /hub` calls, expecting `201` then `409`:

| callback holds                             | Scorpio 5.0.3            | Scorpio 6.0.2            | Orion-LD 1.9.0 | PostgreSQL    |
|--------------------------------------------|--------------------------|--------------------------|----------------|---------------|
| plain URLs and `=` `!` `*` `#` `@` `~` `$` | `201` / `409` (correct)  | `201` / `409` (correct)  | `201` / `409`  | `201` / `409` |
| `&` `;` `+` `%`                            | `201` / `201` (duplicate) | `201` / `201` (duplicate) | `201` / `409` | `201` / `409` |
| `(`                                        | `201` / `201` (duplicate) | `400` (cannot register)  | `201` / `409`  | `201` / `409` |
| `)`                                        | `500` (cannot register)  | `500` (cannot register)  | `201` / `409`  | `201` / `409` |
| `,` `'`                                    | `500` (cannot register)  | `201` / `409` (correct)  | `201` / `409`  | `201` / `409` |

**Both Scorpio generations are affected.** 6.0.2 (the newest release - there is no 6.0.3) fixes `,` and `'`,
turns `(` from a silent duplicate into a hard `400`, and still leaves `&` `(` `)` `;` `+` `%` broken: 6 of the
16 callbacks above, against 8 on 5.0.3. Upgrading the broker is therefore not a workaround.

Queried directly, Scorpio returns an empty result for `q=callback=="https://h.example/p&x"` although the entity
is stored verbatim, and on 5.0.3 `500 "could not determine data type of parameter"` for a value holding `,`.

### Is this only a Scorpio bug?

In practice yes - Orion-LD 1.9.0 and 1.13.0 both store and match all sixteen callbacks - but the construct it
breaks on was never guaranteed by NGSI-LD, so the fix is not a Scorpio workaround:

* Up to ETSI GS CIM 009 **v1.7.1**, clause 4.6.4 made `< > " ' = ; ( )` *prohibited in any value*: "the following
  characters are prohibited and shall not be part of any value", and "implementations shall raise an error of type
  BadRequestData". Five of the characters that break Scorpio are in that list.
* **v1.8.1** (2024-03, change 169r1 "Allow forbidden characters") relaxed it to implementation-defined:
  implementations "should decide how to resolve the possible security problems", and "if implementations decide to
  raise an error, the error shall be BadRequestData". Accepting them is still not something a client may rely on.
* In the `q` grammar a string value is `quotedStr = String`, an IETF RFC 8259 JSON string, while `;` (andOp),
  `|` (orOp) and `,` (value separator) are structural. Neither Orion-LD 1.9.0 nor Scorpio 5.0.3 honours a JSON
  escape inside such a value, so an embedded quote cannot be expressed portably at all - see
  `NgsiLdQueryRenderer.STRING_QUERY_SYNTAX`, which rejects those values rather than escaping them.

So any filter on a client-supplied URL is outside what the query language guarantees, whichever broker is
configured. This is also why `query`/`rawQuery` have long been escaped through `ForbiddenCharacterEscaper` before
they reach the broker - the callback was simply never given the same treatment.

A webhook URL with a query string (`?a=1&b=2`) is enough to hit it, so a listener re-registering after a restart
accumulated a hub per restart, and every event was then delivered to it once per copy.

Why no test caught it: every module's `EventSubscriptionApiIT`, which holds the `registerListener409` cases,
carries `@Requires(notEnv = "scorpio")` (added 2023 for [ScorpioBroker issue 456](https://github.com/ScorpioBroker/ScorpioBroker/issues/456),
since closed), so the duplicate check had never run against Scorpio.

## What changed

* **A hub carries a registration key.** `RegistrationKey.of(callback, rawQuery)` is the SHA-256 of a
  length-prefixed canonical form of the two values, as lower-case hex. `TMForumSubscription` stores it as the
  attribute `registrationKey`. It is derived on every read rather than held in a field, so it can never describe
  other values than the ones stored next to it; the read side consumes a stored key and discards it.
* **The duplicate check filters on the key.** `AbstractSubscriptionApiController` queries
  `registrationKey == <hex>`. Hex survives every backend's query language unchanged, so no character of a
  callback can change, break or silently empty the lookup. The hits are still confirmed in Java on `callback`
  *and* `rawQuery`, so that a hash collision cannot reject a registration that is not a duplicate.
* **Scorpio is covered by a test.** The new `HubDuplicateIT` (product-catalog) registers each callback of the
  table above twice on every backend, Scorpio included. The test cluster runs Scorpio 5.0.3 (`k3s/scorpio`);
  6.0.2 was checked by hand, with the fix in place all 16 callbacks answer `201` then `409`.

## Upgrading

* **No configuration change.** The key is written on the next registration of a hub; nothing has to be set.
* **Hubs registered before this version carry no key.** The filter does not find them, so re-registering such a
  hub creates a second one, exactly as before this change. Most listeners re-register themselves, and the copy
  disappears once the old hub is deleted (`DELETE /hub/{id}`) or re-registered. A backfill command is not part of
  this change.
* **Stored hubs grow one attribute.** `registrationKey` is written next to `callback` and `rawQuery`, on the
  broker as an NGSI-LD Property and on PostgreSQL as a top-level document key. Nothing reads it but the duplicate
  check, and `GET` responses are unaffected: the hub's TMForum representation does not carry it.

## Not included

`GET /hub` and `GET /hub/{id}` still do not exist. The TMF 4.1.0 specs in `api/tm-forum/*/api.json` define only
`post /hub` and `delete /hub/{id}`, so registered hubs cannot be listed or read back, and a duplicate that did
slip in can only be found in the storage backend. Adding them is a spec extension, not part of this fix.
