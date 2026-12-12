Render translated copy on the server. Assumes `configure()` ran at startup with
`clientKey` + `profile` — see [Installation](../../pages/installation.md).

```kotlin
import ai.shipeasy.i18nFormat
import ai.shipeasy.t

// t(key, vars = emptyMap(), profile = null):
//   key     — the i18n key, e.g. "checkout.pay_now"
//   vars    — {{var}} values; a numeric "count" picks the plural form
//   profile — e.g. "{{PROFILE}}" (default: configure()'s profile)
// Returns the key itself when the string isn't available. Never throws.
val label = t("checkout.pay_now")
val count = t("questions.count", mapOf("count" to 5), "{{PROFILE}}")

// i18nFormat(profile = null): formatters in the profile's locale
val f = i18nFormat("{{PROFILE}}")
val price = f.currency(10, "EUR")       // currency code is required
val names = f.list(listOf("a", "b"))    // "a and b"
```

In the browser, the client SDK renders the same strings:

```js
// browser, @shipeasy/sdk client
import { t } from "@shipeasy/sdk/client";
t("checkout.pay_now");
```
