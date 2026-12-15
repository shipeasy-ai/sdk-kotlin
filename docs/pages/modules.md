# Modules — load only what you use

The SDK is one small core plus five modules, each in its own package. List the
modules you use in the one configure call and nothing else runs: no flag
evaluator in an errors-only service, no `/sdk/flags` fetch or poll when you only
report errors, no strings fetch unless you translate. The JVM never loads an
unlisted module's classes, and on Android R8 can drop them.

```kotlin
import ai.shipeasy.configure
import ai.shipeasy.Client
import ai.shipeasy.see
import ai.shipeasy.errors.ErrorsModule
import ai.shipeasy.flags.FlagsModule

configure(
    apiKey = System.getenv("SHIPEASY_SERVER_KEY"), // SERVER key
    modules = listOf(FlagsModule, ErrorsModule),     // the modules to start
)
```

Reads do not change: `Client(user)` and the package-level functions (`see`,
`t`, `overrideFlag`, …) stay in `ai.shipeasy` and work exactly as before. From
Java, pass `List.of(FlagsModule.INSTANCE, ErrorsModule.INSTANCE)`.

## The five modules

| Module | Descriptor | Covers | Fetches |
| --- | --- | --- | --- |
| flags | `ai.shipeasy.flags.FlagsModule` | `getFlag`, `getFlagDetail`, `getConfig`, `getKillswitch`, `overrideFlag` / `overrideConfig` | `/sdk/flags` |
| experiments | `ai.shipeasy.experiments.ExperimentsModule` | `universe(name).assign()`, exposures, `overrideExperiment`, sticky bucketing | `/sdk/experiments` and `/sdk/flags` (targeting and holdout gates) |
| events | `ai.shipeasy.events.EventsModule` | `track()` | nothing (`/collect` when you track) |
| errors | `ai.shipeasy.errors.ErrorsModule` | `see()` / `seeViolation()` reporting | nothing (`/collect` when you report) |
| i18n | `ai.shipeasy.i18n.I18nModule` | `t()`, `i18nLocale()`, `i18nFormat()`, `i18nScriptTag()` / `i18nInlineData()` / `i18nHeadTags()` | the profile's strings, on first use |

There is no bug-reports module in Kotlin: the SDK has no public bug / feature
intake.

**Core** is what every module builds on: `configure()` and its
`configureForTesting()` / `configureForOffline()` siblings, `Client(user)`, the
`attributes` transform and anonymous id (`AnonIdFilter`, `AnonId`), logging,
usage telemetry, the network switch, the `/collect` transport, `onChange`,
`clearOverrides`, `bootstrapScriptTag`, `devtoolsScriptTag`,
`withRequestOverrides`, and the SDK's own error reporting. It holds no feature
logic.

`flags` and `experiments` share one internal rules store and evaluator, so
listing both costs one `/sdk/flags` fetch, not two. Listing
`ExperimentsModule` alone does not answer `getFlag` — that still needs
`FlagsModule`. With neither listed, the SDK fetches and polls nothing.

## Calling a module you did not configure

Reads never throw. The call logs **one** warning per module and API, naming the
descriptor to add, and returns the same default as a client that has not
fetched yet:

| Call | Without its module |
| --- | --- |
| `getFlag(name, default)` | `default` (`false`) |
| `getFlagDetail(name)` | `FlagDetail(false, "CLIENT_NOT_READY")` |
| `getConfig(name, default)` | `default` (`null`) |
| `getKillswitch(name)` | `false` |
| `universe(name).assign()` | a not-enrolled `Assignment` (`get` returns your fallback) |
| `track(...)` | nothing sent |
| `see(e)...` / `seeViolation(...)` | a no-op chain, nothing sent |
| `t(key, fallback)` | `fallback`, else the key |
| `i18nLocale()` | `"en"` |
| `i18nScriptTag()` / `i18nInlineData()` / `i18nHeadTags()` | `""` |

Test helpers are the exception: `overrideFlag`, `overrideConfig` and
`overrideExperiment` **throw** `IllegalStateException` when their module is not
configured, because an override that silently does nothing hides a broken test.

`modules = emptyList()` starts the core alone, on purpose, and stays quiet.

## The calls without a `modules` list start everything

`configure(apiKey)` with no `modules` argument still starts every module, so
every existing integration keeps working without a change:

```kotlin
configure(apiKey = System.getenv("SHIPEASY_SERVER_KEY")) // every module
```

The same holds for `configureForTesting()`, `configureForOffline()` and
`configureClient()`. Only the overloads that take `modules` name fewer modules,
which is why an app that always passes `modules` never loads the others.

## Native Android client

`configureClient` takes the same list. `FlagsModule` and `ExperimentsModule`
share one `POST /sdk/evaluate`; with neither listed the client never makes it.
`EventsModule` adds `track()`. Errors and i18n are server-side only and are
ignored by the client.

```kotlin
import ai.shipeasy.configureClient
import ai.shipeasy.android.SharedPreferencesAnonStore
import ai.shipeasy.flags.FlagsModule

configureClient(
    clientKey = BuildConfig.SHIPEASY_CLIENT_KEY,  // PUBLIC client key
    modules = listOf(FlagsModule),
    store = SharedPreferencesAnonStore(context),  // persists the device anonymous id
)
```

`configureAndroid(context, clientKey)` still starts every client module.

## Third-party dependencies

The core needs `kotlinx-serialization-json` and `kotlinx-coroutines-core`;
no module adds a dependency of its own. `jakarta.servlet-api` (for
`AnonIdFilter`) stays `compileOnly`.

## Tests

`configureForTesting(modules = …)` and `configureForOffline(modules = …)` take
the same list. Omit it to seed every module; pass it to test code that runs with
fewer:

```kotlin
configureForTesting(
    modules = listOf(FlagsModule),        // the modules the code under test reads
    flags = mapOf("{{FLAG_KEY}}" to true), // seeding flags needs FlagsModule
)
```
