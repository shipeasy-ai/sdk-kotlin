Server-side: render the i18n tags into your document `<head>` with the **public
client key** and the profile. Assumes `configure()` ran at startup — see
[Installation](../../pages/installation.md).

```kotlin
import ai.shipeasy.devtoolsScriptTag
import ai.shipeasy.i18nHeadTags
import ai.shipeasy.i18nScriptTag

// i18nHeadTags(profile = null, hideUntilReady = false):
//   profile        — the locale profile to inline + load, e.g. "{{PROFILE}}"
//                    (default: the profile passed to configure(), else "en:prod")
//   hideUntilReady — hide the page until the loader is ready (default false)
// Inlined strings + loader tag, both for the SAME profile.
val head = i18nHeadTags()

// i18nScriptTag(clientKey = null, profile = null, baseUrl = null, hideUntilReady = false):
//   clientKey — the PUBLIC client key, never the server key
//               (default: the clientKey passed to configure())
//   profile   — the locale profile to hydrate (default: configure()'s profile)
//   baseUrl   — CDN origin override (default: configure()'s cdnBaseUrl)
// The loader tag alone, when you don't want the strings inlined.
val loader = i18nScriptTag()

// devtoolsScriptTag(projectId = null, clientKey = null, baseUrl = null, defer = true)
// Hosted overlay — opens with Shift+Alt+S or ?se=1, and only for a signed-in
// Shipeasy session, so gating it on staff/env is optional.
val devtools = devtoolsScriptTag()
```
