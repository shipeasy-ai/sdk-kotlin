Render translated copy on the server. Assumes `configure()` ran at startup with
`clientKey` + `profile` — see [Installation](../../pages/installation.md).

```kotlin
import ai.shipeasy.i18nFormat
import ai.shipeasy.t

// t(key, fallback = null, vars = emptyMap(), profile = null):
//   key      — the i18n key, e.g. "checkout.pay_now"
//   fallback — copy to render when the key isn't published (default: the key)
//   vars     — message variables; a numeric "count" picks the plural form
//   profile  — e.g. "{{PROFILE}}" (default: configure()'s profile)
// Test mode returns the key. Never throws.
val label = t("checkout.pay_now", "Pay now")
val count = t("questions.count", "{{count}} questions", mapOf("count" to 5), "{{PROFILE}}")

// t(key, vars, profile = null) — no fallback, variables second
val greeting = t("cart.greeting", mapOf("name" to "Sam"))

// Values and fallbacks are ICU messages: {name}, {n, number}, {d, date},
// {n, plural, …}, {n, selectordinal, …}, {g, select, …}. A missing variable
// or malformed block renders its source text verbatim.
val reply = t("reply", "{g, select, female {She} male {He} other {They}} replied on {d, date}",
    mapOf("g" to "female", "d" to java.time.Instant.now()))
val place = t("place", "{n, selectordinal, one {#st} two {#nd} few {#rd} other {#th}}", mapOf("n" to 22))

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
