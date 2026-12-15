# Changelog

## 0.27.0 — 2026-12-15

### Modular SDK — start only the modules you use

The SDK is now a small core plus five modules, each in its own package with one
descriptor object:

| Module | Descriptor | Covers |
| --- | --- | --- |
| flags | `ai.shipeasy.flags.FlagsModule` | `getFlag`, `getFlagDetail`, `getConfig`, `getKillswitch`, `overrideFlag` / `overrideConfig` |
| experiments | `ai.shipeasy.experiments.ExperimentsModule` | `universe(name).assign()`, exposures, `overrideExperiment`, sticky bucketing |
| events | `ai.shipeasy.events.EventsModule` | `track()` |
| errors | `ai.shipeasy.errors.ErrorsModule` | `see()` / `seeViolation()` |
| i18n | `ai.shipeasy.i18n.I18nModule` | `t()`, `i18nLocale()`, `i18nFormat()`, the i18n SSR tags |

- `configure`, `configureForTesting`, `configureForOffline` and
  `configureClient` gain an overload that takes
  `modules: List<ShipeasyModule>`:
  `configure(apiKey, modules = listOf(FlagsModule, ErrorsModule))`. Only listed
  modules fetch, poll and answer: `/sdk/flags` is fetched for flags or
  experiments, `/sdk/experiments` only for experiments, and with neither there
  is no fetch and no poll. The native client posts `/sdk/evaluate` only when
  flags or experiments is listed (the two share the one response).
- A read whose module is not configured never throws: it logs one warning per
  module and API, naming the descriptor to add, and returns the not-ready
  default (`getFlag` → default, `universe().assign()` → not enrolled, `track` /
  `see` → nothing sent, `t` → fallback or key, i18n tags → `""`).
  `overrideFlag` / `overrideConfig` / `overrideExperiment` throw
  `IllegalStateException` without their module.
- Unchanged for existing integrations: the calls without `modules` (and the
  public `Engine` constructors and factories) start every module. All public
  types keep their `ai.shipeasy` names, so existing code compiles unchanged.
- Core never names a module class except the barrel list, so a modular
  `configure` never loads the unlisted modules and R8 can drop them.
  `ModuleIsolationTest` checks this with a bytecode scan and a child class
  loader per module.
- New `Engine.moduleNames` / `ShipeasyClient.moduleNames` report what started.
- Internal: `I18nMessage` / `I18nPlurals` / `I18nLabels` moved to
  `ai.shipeasy.i18n`; the evaluator and signed request overrides moved to the
  internal `ai.shipeasy.rules`.
- No bug-reports module: the Kotlin SDK has no public bug / feature intake.

## 0.26.0 — 2026-12-13

### ICU message syntax in `t()`: select, selectordinal, number, date — the cross-renderer subset

`t()` values and fallbacks now render the same ICU MessageFormat subset, with
the same output, as sdk-ts 9.8.0 `i18n.t`, the CDN loader's `window.i18n.t`
and the other server SDKs:

- `{name}` (simple argument), alongside `{{name}}`.
- `{n, number}` with styles `integer` / `percent`.
- `{d, date}` / `{d, time}` with styles `short` / `medium` / `long` / `full`,
  from a `java.time` value, `java.util.Date` / `Calendar`, epoch ms or an
  ISO-8601 string.
- `{n, plural, …}` now takes `offset:k` (`=N` matches the raw value, the
  category the value minus the offset), and `#` is locale-formatted
  (`1,200` / `1.200`).
- `{n, selectordinal, one {#st} two {#nd} few {#rd} other {#th}}`, backed by a
  new built-in CLDR ordinal rule table covering every locale of the cardinal
  table.
- `{g, select, … other {…}}`; a `select` inside a plural keeps the plural's `#`.

One parser (`I18nMessage`) replaces the old `{{var}}` replace-loop and the
ad-hoc plural-block expander. Behaviour changes, all to match the other
renderers: a missing or `null` variable now leaves its placeholder verbatim
(`{{name}}` previously rendered as an empty string for a `null` value), a
whole-number `Double` renders as `2` not `2.0`, numeric strings count as numbers
in plural blocks, variable values are never re-parsed as messages, and a
block with no matching branch and no `other` stays verbatim. Never throws.

`I18nFormat.date()`'s default numeric date now follows CLDR's `yMd` pattern
(Intl's default) for the built-in languages: `5.3.2026` in `de`, `5-3-2026` in
`nl`, `2026/3/5` in `ja` (it was the SHORT pattern with a 4-digit year,
`05.03.2026` in `de`). English and regional variants whose pattern differs keep
the JDK's region-aware SHORT pattern.

The 64 golden vectors (`src/test/resources/i18n-message-vectors.json`, vendored
byte-for-byte from the shipeasy monorepo) all pass.

## 0.25.0 — 2026-12-12

### Server-side i18n: `t()`, plurals, locale-bound formatters, head tags (shipeasy ops #743 / #744 / #740 parity)

The SDK only rendered the loader tag, so SSR pages shipped raw keys until the
browser loader ran. It now has the same i18n surface as sdk-ruby 4.9.1 and
sdk-ts 9.7.0, as top-level functions backed by `configure()`:

- `t(key, fallback = null, vars = emptyMap(), profile = null)` — server-side
  translate, in sdk-ts `i18n.t(key, fallback, vars)` order (plus a
  `t(key, vars, profile = null)` overload for the no-fallback case). Strings
  come from `GET {cdnBaseUrl}/sdk/i18n/strings?profile=…` with the public
  `clientKey`, cached per (key, profile) for the new
  `configure(i18nCacheTtlSeconds = 60)`; a failed refresh keeps the last good
  blob. A missing key or an unfetchable profile renders `fallback` with the same
  variables and plural rules, else returns the key (logged at warn, never
  throws). A numeric `count` picks `key.<category>` → `key.other` → `key` by the locale's
  CLDR cardinal rule (sdk-ruby's table, ported exactly — no ICU4J), then
  `{{var}}` interpolation and ICU `{count, plural, =0 {…} one {# …} other {# …}}`
  expansion. Test/offline mode (and a network-off process) returns the key
  verbatim, even with a fallback.
- `i18nLocale(profile = null)` — the blob's `locale`, else the profile's
  language (`ru` for `ru:prod`), else `en`.
- `i18nFormat(profile = null)` → `I18nFormat` with `date`, `time`, `number`,
  `currency`, `list` and `relative`, bound to that locale (java.text /
  java.time, with built-in list-conjunction and relative-time tables). Never
  throws: a bad date renders `"Invalid Date"`, like sdk-ts.
- `i18nInlineData(profile = null)` — `<script id="i18n-data"
  type="application/json">` with `<`, `>`, `&`, U+2028/2029 escaped.
- `i18nHeadTags(profile = null, hideUntilReady = false)` — inline data + loader
  tag for the SAME profile (the sdk-ruby #740 bug).
- `i18nScriptTag` gains an optional `hideUntilReady` (backward compatible).

## 0.24.0 — 2026-11-21

### Overrides reach APIs on sibling subdomains (shipeasy ops #714)

When the frontend (`app.example.com`) and API (`api.example.com`) differ, the
override cookies are host-only to the frontend. The browser SDK now scopes them
to the registrable domain, and also offers an `X-Shipeasy-Overrides` header
(cookie-header syntax) for token-auth APIs. `AnonIdFilter` reads it, and
`withRequestOverrides` / `withRequestOverridesSuspend` take an optional second
`overridesHeader` argument (backward compatible). The `Cookie` header wins per
cookie name; the same verification and `devOverrides` non-production guards apply.

## 0.23.0 — 2026-11-21

### Server reads honor the signed DevTools override cookie (shipeasy ops #714)

A signed-in DevTools overlay mirrors every override (including the
`?se_gate_x=true` URL state) into a signed `se_ov` cookie, but the server never
looked at it, so server-rendered gates ignored them. `Client(user)` reads now
apply the overrides: `getFlag`/`getFlagDetail` (reason `OVERRIDE`),
`getKillswitch` (whole-switch reads), `getConfig`, and `universe(name).assign()`
(forces the group). Precedence: programmatic `overrideFlag`/`overrideConfig`/
`overrideExperiment` > signed cookie > normal evaluation.

- `AnonIdFilter` verifies the cookie once per request and scopes the overrides
  to it (cleared in the `finally`).
- New `withRequestOverrides(cookieHeader) { ... }` for non-servlet stacks, with a
  `withRequestOverridesSuspend` (suspend) that carries the scope across dispatcher switches
  (`ThreadLocal.asContextElement`).
- Fail closed: needs the `overrideKey`/`overrideKeyId` Shipeasy serves with the
  flags, a valid HMAC signature and an unexpired cookie; anything else is a
  no-op. Unsigned `?se_gate_` URL params remain client-only.
- Opt-in `configure(devOverrides = true)` additionally honors the UNSIGNED
  dev-only `se_ov_dev` cookie (the browser's `?se_gate_` URL state), only in a
  non-production process; ignored with one warning in production. The signed
  cookie wins per name.
- Verifier vendored from the monorepo's `packages/core/src/overrides/cookie.ts`
  (stdlib only, no new dependencies) and checked against the shared fixture.

## 0.22.0 — 2026-11-19

### see() reports carry the browser's request correlation token

`AnonIdFilter` now reads the `X-SE-Correlation` header the browser SDK sends on
every same-origin request, and every `see()` fired while serving that request
carries it as `correlation_id`. Shipeasy joins on it to record the server
exception as the cause of the browser error it produced. Before this no Kotlin
report carried the token, so a client error was never linked to the server
exception behind it. Malformed tokens (anything but `[A-Za-z0-9-]{8,64}`) are
dropped; the token is cleared in the filter's `finally`, next to the anon id.
Non-servlet stacks can set it with `SeeContext.setCorrelationId(...)` /
`SeeContext.clear()`.

- Package metadata: the published POM `url` (core, android and admin) pointed
  at `https://shipeasy.dev`, a domain we do not own that does not resolve. It
  is `https://shipeasy.ai` now.

## 0.21.1 — 2026-07-27

### Docs: where `see()` extras go in the chain

`causesThe(subject)` and `to(outcome)` are two halves of one sentence, so the
docs no longer teach `causesThe(x).extras(map).to(y)` — wedging the debug
payload between the subject and the outcome splits the consequence in half and
is hard to read. That shape is now a documented hard ban.

Kotlin's `to()` returns `Unit`, so extras cannot trail the terminal: pass them
inline as `to(outcome, map)`. Docs, snippet and the bundled skill updated to
match; no behaviour change.

Also corrects `VERSION` in `See.kt`, which still read `0.20.0` after the 0.21.0
release — it is sent as `sdk_version` on every `see()` event.

## 0.21.0 — 2026-07-26

### The SSR bootstrap tag loads `/sdk/runtime.js`

`bootstrapScriptTag` now points at `/sdk/runtime.js` instead of the retired
`/sdk/bootstrap.js`, and emits both marker attributes (`data-se-bootstrap` for
the npm client SDK, `data-se-boot` for the runtime). The `data-*` payload is
unchanged, so this is a drop-in — but the emitted markup differs, so snapshot
tests asserting the old `src` need updating.

`bootstrap.js` did two things beyond relaying attributes: minting the
`__se_anon_id` cookie and publishing `window.__SE_BOOTSTRAP`. The runtime now
does both, and additionally installs a working `window.shipeasy` from the SSR
payload — so an SSR page gets the vanilla-JS API for free, with one request
fewer than before.

**`/sdk/bootstrap.js` no longer exists.** Pages served by an older version of
this SDK will 404 on that tag and lose the anon cookie, so upgrade before the
next deploy.

## 0.20.0 — 2026-07-26

### feat: the SSR tag helpers take every argument from `configure`, plus a devtools tag

- **`i18nScriptTag()` and `bootstrapScriptTag()` now take no required
  arguments.** Each falls back to what `configure` was given — `clientKey` →
  `clientKey`, `profile` / `i18nProfile` → `profile`, `baseUrl` → `cdnBaseUrl`,
  and `bootstrapScriptTag`'s `user` → an anonymous request. Every argument is
  still accepted and an explicit one wins, so a template calls `i18nScriptTag()`
  instead of repeating configuration at each callsite.
- **New `devtoolsScriptTag()`** emits the hosted devtools overlay bundle
  (`se-devtools.js`) with `data-project-id` + `data-client-api-key`, `defer` by
  default (pass `defer = false` to drop it). The overlay opens with
  **Shift+Alt+S** or on any page loaded with `?se=1`. Its arguments are optional
  the same way.
- **New `configure` arguments** feeding those defaults: `clientKey` (the PUBLIC
  client key), `profile`, `projectId`, `cdnBaseUrl` — also on
  `configureForTesting` and `Engine.forTesting`.
- A tag built with a missing key / project id still renders, and the SDK logs a
  warning naming the argument to fill in — once per argument, not once per
  render.
- No behaviour change for existing callsites: an explicitly passed key/profile
  still wins, and the profile fallback is still `"en:prod"` when nothing is
  configured. Mirrors the Ruby SDK 3.7.0, Python 0.21.0, PHP 0.20.0 and Go 0.19.0.

## 0.19.0 — 2026-07-19

### feat: carry the server-identified user on the SSR bootstrap tag

`bootstrapScriptTag` now emits a `data-user` attribute carrying the identified
user's traits (minus `anonymous_id`, dropping nulls) as HTML-escaped JSON with
keys sorted for stable output. The JS browser SDK reads it and adopts identity on
first paint, eliminating the anon→identified flip for a Kotlin-backend +
JS-frontend app. An anonymous request (only `anonymous_id`, or an empty user)
emits no `data-user`. Mirrors `@shipeasy/sdk` 7.9.0 and the Python SDK 0.20.0.
Reference: `experiment-platform/18-identity-bucketing.md`.

## 0.18.1 — 2026-07-19

### fix: honor the gatekeeper `stack` in local gate evaluation

Local gate evaluation now evaluates a gate's ordered gatekeeper `stack` when the
KV blob ships one, matching `@shipeasy/core`'s `evalGatekeeper` and the edge
worker. Previously it read only the flat `rules` + `rolloutPct`, which are a
lossy approximation of a modern gate: a whitelist condition at 100% followed by a
0% public rollout flattens to `rules:[project_id in [...]]`, `rolloutPct:0`,
which the flat path wrongly read as "matches the whitelist **and** is in the 0%
bucket" = never true. Whitelisted callers were incorrectly denied.

Each stack entry is evaluated top-to-bottom; the first `condition` whose rules
match (`pass`: `all`|`any`) **and** whose per-condition rollout bucket hits — or
the first `rollout` bucket that hits — passes the gate. Per-condition rollouts,
`bucketBy`, per-entry salts, and time-based `ramp` interpolation are all honored
(cross-SDK contract: truncating-toward-zero integer division, 64-bit
intermediate). Stack-less gates keep the exact legacy flat behavior. No hash
change, so no re-bucketing.

## 0.18.0 — 2026-07-13

### see(): inline extras on `to(outcome, extras)`

- **`to(outcome, extras)`** — the terminal now accepts the extras inline, e.g.
  `see(e).causesThe("checkout").to("use cached prices", mapOf("order_id" to oid))`.
  It is equivalent to a final `extras(...)` call — it folds over any earlier
  `extras()` (later wins on a repeated key) — so there is no longer an ordering to
  remember. The existing `to("outcome")` form is unchanged (`extras` defaults to
  `null`), so every current call site keeps working.

## 0.17.0 — 2026-07-08

### Exposure fires on read, not on assign (+ `peek` opt-out)

`universe(name).assign()` is now **side-effect free** on the server. The single,
deduped exposure fires on the **first `get()` read** of a param when the unit is
enrolled — reading *is* the exposure — instead of eagerly at `assign()` time. So
you can call `assign()`, inspect `enrolled`/`group`, and branch without ever
logging an exposure until you actually read a param to present the treatment.

- **New `Assignment.peek(field, fallback)`** — the read-only counterpart to
  `get`. It resolves the same **variant override ?? universe default ?? fallback**
  value but **never logs an exposure**. Reach for it when you're inspecting a
  param you aren't presenting.
- **Durable dedup.** The exposure is deduped per process **and** durably per
  `(unit, experiment, group)` server-side, so repeated reads (or a re-run on the
  next request) never double-count.

**BEHAVIOUR CHANGE.** Before 0.17.0 the exposure fired at `assign()`. If you
relied on `assign()` alone recording an exposure, read a param with `get(...)`
at the point you present the treatment (which you already do to render it). This
also means a branch that calls `assign()` but never reads a param no longer logs
a spurious exposure.

### Durable forced-but-gated ID / cohort overrides

The experiment resolver now honours durable **ID overrides** and **cohort/gate
overrides** that are *forced but still gated*: a matched override pins the unit's
group **only if** the unit passes targeting and isn't held out — a forced pin
never leaks the treatment to an untargeted or held-out unit. ID overrides beat
cohort overrides. This rides the experiments blob (no new user-facing SDK API).
Running experiments are byte-identical; the new resolution order rides
`hash_version: 3`.

## 0.16.0 — 2026-07-08

### Environment-derived network & telemetry (egress) defaults

The SDK is now **quiet by default outside production**: when the runtime doesn't
look like production, it makes **no outbound request** (flag/experiment fetch,
poll, `track`, exposure, `see()`, and usage telemetry) until you opt in. So
running an app that embeds the SDK on a dev machine or in CI no longer phones home
unless you ask it to. Two new `configure(...)` / `configureClient(...)` /
`ShipeasyClient` options control this:

- **`isNetworkEnabled: Boolean?`** — the master switch on **all** outbound
  requests. When off the SDK is fully offline: reads return your in-code defaults
  / overrides and nothing is sent.
- **`isTrackingEnabled: Boolean?`** — the usage-telemetry beacon on its own.
  Forced off whenever the network is off. (The legacy `disableTelemetry = true`
  still works and is equivalent to `isTrackingEnabled = false`.)

Both default to `null` ⇒ **on in production, off in every other environment**. An
explicitly-passed `true`/`false` always wins.

**"Is this production?"** is resolved with this precedence: the `shipeasy.env`
**system property**, then the `SHIPEASY_ENV`, `APP_ENV`, `ENV` **environment
variables** (a value of `production`/`prod`, case-insensitive, ⇒ production; any
other present value ⇒ not production); if none is set, fall back to the SDK's own
`env` option, which already defaults to `"prod"` — so a real production deploy
stays on by default while `env = "dev"` stays quiet.

**BEHAVIOUR CHANGE.** Before 0.16.0 the network + telemetry were always on. If you
relied on the SDK reaching the edge from a non-production environment, restore the
old behaviour by either:

- passing `configure(..., isNetworkEnabled = true)` (add `isTrackingEnabled = true`
  if you also want the usage beacon), **or**
- marking the environment as production: `-Dshipeasy.env=production` on the JVM, or
  `export SHIPEASY_ENV=production`.

`configureForTesting` / `configureForOffline` are unaffected — they were already
fully offline.

## 0.15.0 — 2026-07-08

### BREAKING — experiments are now read by universe, not by name

The whole experiment read surface is replaced. A **universe is a mutual-exclusion
pool**: a unit is enrolled in **at most one** experiment in it, so you ask a
universe for an assignment instead of naming an experiment. `getExperiment` and
`logExposure` are **removed** from every surface — `Engine`, the bound
`Client`, and the native `ShipeasyClient`.

```kotlin
// Before (removed):
val exp = flags.getExperiment("checkout_button", mapOf("color" to "red"))
if (exp.inExperiment && (exp.params as? Map<*, *>)?.get("color") == "green") …

// After — server (Client(user)):
val exp = flags.universe("checkout").assign()          // user bound at construction
if (exp.get("button_color") == "green") …

// After — native client (ShipeasyClient):
val exp = shipeasyClient()?.universe("checkout")?.assign()  // device identity is global
```

- **`universe(name).assign(...)`** returns an `Assignment`:
  - `name` — the experiment the unit landed in, or `null` when not enrolled.
  - `group` — the assigned variant, or `null` when not enrolled.
  - `enrolled` — `Boolean` (`== (group != null)`).
  - `get(field, fallback)` — resolves **variant override ?? universe default ??
    fallback**. Works even when not enrolled (you get the universe default),
    because the universe now owns the param schema + defaults.
- On the server `Engine.universe(name).assign(user)` takes the user; the bound
  `Client.universe(name).assign()` takes none (the user is bound at
  construction). The native `ShipeasyClient.universe(name).assign(logExposure =
  true)` reads the cached `/sdk/evaluate` response.
- **Auto-exposure.** `assign()` logs a single exposure when the unit is enrolled
  (server dedups per process; the native client dedups per session). The manual
  `logExposure` primitive is gone — reading *is* the exposure. The native client
  can suppress it with `assign(logExposure = false)`.
- **Mutual exclusion (pooled assignment), per-experiment holdout gates, reserved
  headroom, and universe-default ⊕ variant param merge** are now honoured by the
  local server `Eval`, matching the edge. The SSR bootstrap `evaluate()` payload
  now carries a `universes` defaults map and a `universe` field per experiment.
- `overrideExperiment` (test seam) is unchanged — it still forces a group/params
  for an experiment; the override surfaces through `assign()` when that experiment
  exists in the loaded blob.

## 0.14.0 — 2026-07-08

### Added

- **Native mobile client (`ShipeasyClient`).** A first-class **client-key** SDK
  for Android (and any JVM client app), alongside the existing server-key
  `configure()` / `Client(user)` surface. It holds a **public client key** (safe
  to embed in an app binary — a server key never is), evaluates a single device
  user server-side over `POST /sdk/evaluate`, and caches the returned assignments
  for cheap local reads. Front door:

  ```kotlin
  configureClient(clientKey = "pk_live_…", store = myAnonStore) // once, at launch
  shipeasyClient()?.identify(mapOf("user_id" to "u_123"))       // suspend: evaluate + cache
  val on = shipeasyClient()?.getFlag("new_checkout") ?: false   // cheap cache read
  ```

  `ShipeasyClient` exposes `identify` / `reset` / `refreshAssignments` (suspend),
  the reads `getFlag` / `getConfig` / `getExperiment` / `getKillswitch`, and
  `track` / `logExposure`.

- **Persistent device `anonymous_id` (`AnonStore`).** The client resolves a
  stable anonymous bucketing id once and **persists it across app launches**, so
  a logged-out visitor buckets identically on every cold start (without this a
  fresh UUID per launch silently re-buckets every fractional rollout and
  experiment). The core stays pure-JVM: supply any `AnonStore` (an
  `InMemoryAnonStore` ships for tests). Sticky-bucketing state from the edge is
  persisted and echoed back on each evaluation.

- **New `ai.shipeasy:shipeasy-kotlin-android` artifact.** An Android companion
  that provides `SharedPreferencesAnonStore` and a one-call
  `configureAndroid(context, clientKey)`. The core `shipeasy-kotlin` jar remains
  pure-JVM and Android-free; the Android artifact (built with the Android Gradle
  plugin) is a thin adapter. Server (Ktor/Spring/http4k) users are unaffected.

## 0.13.0 — 2026-07-08

### Added

- **SDK self-monitoring for internal errors.** When one of the SDK's last-resort
  guards (the `runCatching { … }.getOrElse { … }` in `Engine`'s runtime readers —
  `getFlag` / `getFlagDetail` / `getConfig` / `getExperiment` / `getKillswitch`)
  swallows an internal failure — a bug on Shipeasy's side, not the caller's — it
  now also reports that error to Shipeasy's own project so we can track and fix
  SDK bugs across every app the SDK runs in. This is a dedicated, baked-in
  destination (a public client-key ingest credential), entirely separate from
  your `see()` reporting: internal errors never land in your project or Errors
  tab. The report carries only the error itself plus a stable, deduped
  consequence (subject = the guarded operation, e.g. `flags.getFlagDetail`) and
  is fire-and-forget — it can never slow down or break a read. On by default;
  opt out with `disableInternalErrorReporting = true` on `configure(...)`. Always
  off in test/offline mode (`configureForTesting` / `configureForOffline`).

## 0.12.1 — 2026-07-07

### Fixed

- **Default API host now resolves.** The default `baseUrl` pointed at the
  unregistered domain `https://edge.shipeasy.dev`, so every `configure()` fetch
  and every `getFlag`/`getConfig`/`getExperiment`/`track`/`see()` call failed
  with a DNS error unless `baseUrl` was set explicitly. Corrected to the real
  edge origin `https://api.shipeasy.ai` — the host the docs, CLI, and curl
  snippets already use. Explicit `baseUrl` overrides are unaffected.

## 0.12.0 — 2026-07-07

Fail-safe runtime reads + a `logLevel` option (uniform cross-SDK hardening).

### Added

- **`logLevel` option** — a new `LogLevel { SILENT, ERROR, WARN, INFO, DEBUG }`
  enum plus a `logLevel` parameter on `configure(...)` (default `WARN`) and the
  `Engine` constructor. Ordering is `SILENT < ERROR < WARN < INFO < DEBUG`; a
  message at level `L` is emitted iff the configured level is `>= L`. All internal
  diagnostics now flow through a single leveled `Log` helper over the existing
  `java.util.logging.Logger` named `"shipeasy"`; logging never throws.

### Changed

- **Runtime reads are now fail-safe.** `getFlag` / `getFlagDetail` / `getConfig` /
  `getExperiment` / `getKillswitch` and the fire-and-forget `track` / `logExposure`
  / `see()` paths — on both the bound `Client` and the `Engine` — now catch any
  unexpected throwable, log it at `error`, and return the documented safe default
  (flag → your default, config → your default, experiment → not-enrolled/control
  with your params, killswitch → false, track/logExposure → no-op). Setup and
  lifecycle calls (`Client(user)` before `configure`, the override/`onChange`
  package helpers, `configureForOffline` with no source, `Engine.fromFile`) still
  throw on misconfiguration — that guarantee is runtime-read only.

## 0.11.0

Ship the generated OpenAPI **admin** client alongside the flags SDK.

### Added

- **`ai.shipeasy:shipeasy-admin-kotlin`** — a NEW, separate, opt-in artifact
  (source under `./admin`): a generated (OpenAPI, OkHttp4 + Moshi, coroutines)
  client for the Shipeasy **admin** API (flags / experiments / configs / kill
  switches / metrics / errors / ops — full CRUD + reads). It ships as its own
  Maven artifact so this flags SDK (`ai.shipeasy:shipeasy-kotlin`) keeps **zero**
  new runtime deps — consumers opt in with `ai.shipeasy:shipeasy-admin-kotlin`.
  Mirrors the nested `admin` module pattern used by sdk-go/python. Generated via
  `openapi-generator` (see `apps/mobile` → `pnpm gen:clients kotlin`).

## 0.10.0

The uniform SDK DX standard (experiment-platform doc 23). The documented surface
is now exactly `configure()` (+ the test/offline siblings) and the bound
`Client(user)`; the `Engine` stays public but undocumented.

### Added

- **`configureForTesting(...)`** — no api key, zero network; seeds
  flags/configs/experiments overrides and registers the global engine so the bound
  `Client(user)` reads them. **Replaces** prior config (unlike `configure`'s
  first-config-wins) so a test suite can reconfigure between cases.
- **`configureForOffline(snapshot = …, path = …)`** — evaluates the **real** rules
  from an in-memory snapshot or a JSON file, with overrides layered on top; also
  replaces prior config.
- **`configure(..., poll = true)`** — start the background poll internally (you
  never call `init()` yourself); the default is a one-shot fire-and-forget fetch.
- **Top-level package functions** so the docs never name the `Engine`:
  `overrideFlag` / `overrideConfig` / `overrideExperiment` / `clearOverrides`,
  `onChange`, `bootstrapScriptTag`, `i18nScriptTag` — delegating to the global.
- **`ai.shipeasy.SkillInstallerKt`** — the opt-in installer
  (`java -cp shipeasy-kotlin.jar ai.shipeasy.SkillInstallerKt install` / `print`)
  that copies the bundled agent skill (a classpath resource) into a project.

### Changed

- `getKillswitch(name, switchKey)` named-switch semantics: an **unconfigured**
  switch key now falls back to the kill switch's top-level value (cross-SDK
  contract) instead of returning false.
- `README.md` is now **generated** from `docs/` by `tools/GenReadme.java` (which
  also keeps the embedded skill resource in sync); CI enforces it. The docs were
  rewritten Engine-free around `configure()` + `Client`, with new `metrics/track`
  + `ops/see` snippet groups and specific placeholders.

## 0.9.0 (2026-06-27)

- Add `track()`/`logExposure()` to the bound `Client` (experiments are now
  end-to-end Client-only; the `Engine` forms remain for advanced use).
  - `Client.track(event: String, props: Map<String, Any?> = emptyMap())` —
    derives the unit from the bound attribute bag (`user_id`, else
    `anonymous_id`) and forwards to `Engine.track`; a no-op when the bag carries
    no unit.
  - `Client.logExposure(experiment: String)` — same unit derivation; forwards to
    `Engine.logExposure`, which re-evaluates and only emits when the user is
    enrolled.

## 0.8.0 (2026-06-25)

- **BREAKING — `configure()` + user-bound `Client(user)`.** Two-part front door,
  identical across every Shipeasy SDK:
  - The heavyweight class `Client` (HTTP, blob cache, poll timer, overrides,
    telemetry, `see()`) is **renamed to `Engine`**. All factories keep the same
    names on the new type: `Engine.forTesting()`, `Engine.fromSnapshot(...)`,
    `Engine.fromFile(...)`, plus `overrideFlag/Config/Experiment`, `init`,
    `initOnce`, `track`, `getKillswitch`, `see`, sticky/private-attribute support.
  - New package-level `configure(apiKey, attributes? = null, …engineOpts): Engine`
    builds ONE process-global `Engine` (first-config-wins), registers an optional
    `attributes` transform (`(yourUser) -> Map<String, Any?>`; default identity),
    and kicks off the engine's one-shot fetch fire-and-forget. Long-running
    servers can call `configure(...).init()` to also start the background poll.
  - New lightweight `class Client(user: Any?)` — the user-bound handle. It reads
    the global engine (throws `IllegalStateException` if `configure()` was never
    called), runs the `attributes` transform on `user` once at construction,
    merges the request-scoped `__se_anon_id` (same as the per-call path), and
    exposes **no-user-arg** methods: `getFlag(name[, default])`,
    `getFlagDetail(name)`, `getConfig(name[, default])`,
    `getExperiment(name, defaultParams)`, `getKillswitch(name[, switchKey])`. It
    is cheap — it delegates to the engine and never opens its own connection.
  - End-state call: `Client(user).getFlag("name")`.
  - The package-level `see()`/`seeViolation()`/`controlFlowException()`
    default-engine wiring now hooks off `Engine` construction / `configure()` —
    the lightweight `Client` does NOT register as the see() default.
  - **Migration:** rename your `Client(apiKey = …)` to `Engine(apiKey = …)` (or
    switch to `configure(apiKey = …)`), and use the new `Client(user)` for
    per-request evaluation. `Engine.getKillswitch(name, switchKey?)` is new
    (reads the `killswitches` blob).

## 0.7.0 (2026-06-20)

- **SSR bootstrap script-tag helpers.** New `Client.evaluate(user)`
  batch-evaluate (every gate/config/experiment → a `{flags, configs,
  experiments, killswitches}` payload) plus `bootstrapScriptTag` and
  `i18nScriptTag`, which emit the cross-platform declarative `<script>` tags
  carrying the SSR payload as `data-*` attributes. The static `se-bootstrap.js`
  loader hydrates `window.__SE_BOOTSTRAP` and writes the `__se_anon_id` cookie so
  the browser buckets identically to the server. **No SDK key is embedded** in
  the bootstrap tag.

- **`see()` structured error reporting.** New error grammar mirroring
  `@shipeasy/sdk`. Instance methods `client.see(problem)`,
  `client.seeViolation(name)`, `client.controlFlowException(err)`, plus
  package-level `see(...)`, `seeViolation(...)`, `controlFlowException(...)`
  backed by a default client (the last-constructed `Client` registers itself;
  override with `setDefaultClient`). A global call before any client logs a
  warning and is a no-op. The fluent chain `see(e).causesThe(subject)
  .extras(map).to(outcome)` builds a `{type:"error", kind, error_type, message,
  stack?, subject, outcome, extras?, side:"server", env?, sdk_version, ts}`
  event and fire-and-forgets it to `/collect`, exactly like `track()` — `to()`
  is the terminal (idempotent), `causesThe()`/`extras()` are order-independent
  setters before it. `controlFlowException(e).because(reason)` marks the
  throwable expected and reports nothing. Extras are sanitized (≤20 keys,
  200-char string values, null/non-primitive dropped) and private attributes
  are stripped; a per-process spam limiter (30s dedup, 25 cap) bounds chatter.
  No-op in local/offline mode. New `VERSION` constant is the single source of
  the event's `sdk_version`.
- **Private attributes.** New `privateAttributes` client option (a list of
  attribute names). These attributes remain usable for targeting (the server
  evaluates locally, so they never leave for evaluation), but the listed keys are
  stripped from every outbound `track()` properties payload before it is POSTed
  to `/collect`. Matches the LD/Statsig `privateAttributes` contract and the TS
  reference SDK.
- **Manual exposure (`logExposure`).** New `logExposure(userId, experimentName)`.
  The server never auto-logs exposures; call this at the point you actually
  present the treatment. It re-evaluates the experiment and, if the user is
  enrolled, POSTs a single `{type:"exposure", experiment, group, user_id, ts}`
  event to `/collect`. No-op when the user isn't enrolled or in local/offline
  mode.
- **Sticky bucketing.** New `StickyBucketStore` interface (`get(unit)` →
  `Map<String, StickyEntry>?`, `set(unit, exp, entry)`) with `StickyEntry(group,
  salt8)`, plus a built-in thread-safe `InMemoryStickyStore`. Supply a store via
  the `stickyStore` client option (or `Client.fromSnapshot(flags, experiments,
  stickyStore)`). When present, experiment evaluation locks a unit to its
  first-assigned variant: after the holdout and before allocation, a stored entry
  whose `salt8` still matches `experiment.salt.take(8)` skips the allocation gate
  and returns the stored group with no re-pick (so a shrinking allocation or
  reweight keeps enrolled units in place). A fresh pick is persisted; a salt
  mismatch or vanished group re-buckets and overwrites. Absent ⇒ deterministic
  (fully backward compatible). Mirrors the canonical TS impl (doc 20 §2).
- **Experiment `bucketBy`.** Experiment evaluation now honors a per-experiment
  `bucketBy` attribute (e.g. `company_id`) so a whole org can be kept on one
  variant. When set and the user carries a non-empty string (or a number) at
  that attribute, the holdout, allocation, and group hashes all bucket on it;
  otherwise it falls back to `user_id` ?? `anonymous_id` (matching gates). No
  resolvable unit ⇒ not enrolled. Matches the canonical TS/core impl.
- **Flag/config default values.** `getFlag(name, user, default = false)` and
  `getConfig(name, default = null)` gained an optional default. The flag default
  is returned only when the gate cannot be evaluated (client not ready or flag
  not found) — never for a flag that legitimately evaluates to `false`; the
  config default is returned when the key is absent. The existing 2-arg call
  sites stay valid (additive, backward-compatible).
- **Evaluation detail (`getFlagDetail`).** New `FlagDetail(value, reason)` and
  `getFlagDetail(name, user)` report *why* a gate resolved (LaunchDarkly
  `variationDetail` parity) via the `Reason` constants `OVERRIDE`,
  `CLIENT_NOT_READY`, `FLAG_NOT_FOUND`, `OFF`, `RULE_MATCH`, `DEFAULT`. The
  reason is computed at the SDK boundary; the canonical eval is untouched.
  `getFlag` now delegates to `getFlagDetail`.
- **Change listeners (`onChange`).** Subscribe to data-change notifications;
  the listener fires after a background poll brings new data (200, not 304) and
  returns an unsubscribe function. Never fires for the initial `init()` fetch or
  in an offline/local-mode client. Listeners are isolated (try/catch + log).
- **Offline snapshot data source.** `Client.fromSnapshot(flags, experiments)`
  and `Client.fromFile(path)` build a fully offline client (no network;
  `init()`/`initOnce()`/`track()` no-op, telemetry off) seeded with the real
  blobs so evaluations run the canonical eval against the snapshot. Local
  overrides still apply on top.

- **Local-override test utility.** Added `Client.forTesting()` — a no-network,
  no-key client (telemetry off; `init()`/`initOnce()`/`track()` are no-ops) for
  unit tests. New override setters `overrideFlag`, `overrideConfig`,
  `overrideExperiment`, and `clearOverrides` (also usable on a normal client) let
  you seed exact values; an override always wins over fetched state. See the
  "Testing" section of the README.

## 0.3.0

- **Anonymous bucketing (`__se_anon_id`).** Added `AnonIdFilter`, a servlet
  `Filter` that mints the shared `__se_anon_id` first-party cookie for any
  request without one, and `AnonId` framework-agnostic primitives. Gate/
  experiment evaluations now default to the cookie id as `anonymous_id` (via a
  request `ThreadLocal`), so anonymous visitors bucket consistently across
  server renders and the browser with no per-call wiring. `jakarta.servlet-api`
  is a `compileOnly` dependency (your container supplies it at runtime).
  Implements the cross-SDK contract in `18-identity-bucketing.md`.
- **Eval fix (no-unit gate rule).** A request with no `user_id`/`anonymous_id`
  now resolves a fully-rolled (100%) gate as **on** instead of always off; a
  fractional gate is still off until a stable unit exists. Matches the
  TypeScript reference SDK. Targeting rules are still evaluated first.

## 0.2.0

- Per-evaluation usage telemetry (fire-and-forget, on by default).

## 0.1.0

- Initial release: feature flags, configs, experiments, metric tracking.
