package ai.shipeasy.i18n

import ai.shipeasy.Engine
import ai.shipeasy.I18nFeature
import ai.shipeasy.I18nFormat
import ai.shipeasy.Log
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.Wire
import kotlinx.serialization.json.JsonObject

/**
 * The i18n module: server-side `t()` (plurals + ICU messages), `i18nLocale()`,
 * `i18nFormat()`, and the SSR tags `i18nScriptTag()` / `i18nInlineData()` /
 * `i18nHeadTags()`. Fetches a profile's published strings with the PUBLIC
 * client key on first use, then caches them. Server-side only.
 *
 * ```kotlin
 * import ai.shipeasy.i18n.I18nModule
 *
 * configure(apiKey, modules = listOf(I18nModule), clientKey = clientKey, profile = "en:prod")
 * t("email.welcome.subject", "Welcome, {{name}}", mapOf("name" to user.name))
 * ```
 */
object I18nModule : ShipeasyModule("i18n") {
    override fun install(engine: Engine): Any = ServerI18n(engine)
}

/** The i18n module's strings cache for [engine] (test seam), or null when i18n is not configured. */
internal fun i18nLabelsOf(engine: Engine): I18nLabels? = (engine.feature("i18n") as? ServerI18n)?.labels

// Profiles are named `<locale>:<env>` (`ru:prod`, `pt-BR:staging`). Same rule as
// sdk-ts `localeFromProfile` and the CDN loader: a head that isn't a BCP 47-shaped
// tag (a custom `marketing` profile) names no locale.
private val LOCALE_TAG = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

internal fun localeFromProfile(profile: String?): String? {
    val head = (profile ?: "").split(":").first()
    return if (LOCALE_TAG.matches(head)) head else null
}

internal class ServerI18n(private val engine: Engine) : I18nFeature {
    // Server-side i18n strings. Gated on the same master network switch as every
    // other request, and keyed by the PUBLIC client key.
    val labels = I18nLabels(
        enabled = !engine.offline,
        clientKey = engine.clientKey ?: "",
        cdnBase = { engine.cdnBaseFor(null) },
        ttlMillis = engine.i18nCacheTtlSeconds.coerceAtLeast(0) * 1000,
        http = engine.http,
    )

    /**
     * Translate [key] for [profile] (default: the configured profile). Same
     * contract as sdk-ts `i18n.t(key, fallback, vars)` and sdk-ruby
     * `Shipeasy::I18n.t`:
     *
     * - A numeric `count` variable picks a plural form: `key.<category>` for the
     *   locale's CLDR category, then `key.other`, then `key`.
     * - The value is rendered as an ICU message ([I18nMessage]). A missing
     *   variable or a malformed block renders its source text verbatim.
     * - A missing key, or a profile whose strings can't be fetched, renders
     *   [fallback] with the same variables and plural rules; with no fallback,
     *   the key itself.
     * - Test/offline mode or a network-off process returns the key verbatim.
     *   Never throws.
     */
    override fun t(key: String, fallback: String?, vars: Map<String, Any?>, profile: String?): String =
        runCatching {
            // Network off is the render-keys-only mode: the key, uninterpolated,
            // even when a fallback is given (sdk-ruby `render_keys_only`).
            if (engine.offline) return key
            val p = engine.profileFor(profile)
            val blob = labels.fetch(p)
            val locale = localeOf(blob, p)
            val found = blob?.let { b ->
                I18nPlurals.candidateKeys(key, vars, locale).firstOrNull { b.strings.containsKey(it) }
            }
            val value = when {
                found != null -> blob.strings.getValue(found)
                fallback != null -> fallback
                else -> key
            }
            I18nMessage.format(value, vars, locale)
        }.getOrElse {
            Log.warn("t('$key') failed, returning the fallback or key: ${it.message}")
            fallback ?: key
        }

    override fun i18nLocale(profile: String?): String {
        val p = engine.profileFor(profile)
        val blob = runCatching { labels.fetch(p) }.getOrNull()
        return localeOf(blob, p)
    }

    override fun i18nFormat(profile: String?): I18nFormat = I18nFormat { i18nLocale(profile) }

    override fun i18nInlineData(profile: String?): String {
        val blob = runCatching { labels.fetch(engine.profileFor(profile)) }.getOrNull() ?: return ""
        val body = runCatching { Wire.json.encodeToString(JsonObject.serializer(), blob.raw) }.getOrNull() ?: return ""
        return "<script id=\"i18n-data\" type=\"application/json\">${escapeScriptJson(body)}</script>"
    }

    override fun i18nScriptTag(clientKey: String?, profile: String?, baseUrl: String?, hideUntilReady: Boolean): String {
        val base = engine.cdnBaseFor(baseUrl)
        val key = engine.clientKeyFor(clientKey)
        engine.warnMissingTagSetting("i18nScriptTag", "clientKey", key)
        val hide = if (hideUntilReady) " ${engine.attr("data-hide-until-ready", "true")}" else ""
        return "<script src=\"${engine.escapeAttr("$base/sdk/i18n/loader.js")}\" " +
            "${engine.attr("data-key", key)} ${engine.attr("data-profile", engine.profileFor(profile))}$hide></script>"
    }

    /**
     * [i18nInlineData] + [i18nScriptTag], both for the SAME [profile]. The loader
     * re-fetches whatever its `data-profile` names, so a loader left on the
     * configured profile would replace the inlined per-user language with the
     * default one (the sdk-ruby #740 bug).
     */
    override fun i18nHeadTags(profile: String?, hideUntilReady: Boolean): String {
        val inline = i18nInlineData(profile)
        val loader = i18nScriptTag(null, profile, null, hideUntilReady)
        return if (inline.isEmpty()) loader else "$inline\n$loader"
    }

    private fun localeOf(blob: LabelBlob?, profile: String): String =
        blob?.locale ?: localeFromProfile(profile) ?: "en"

    // JSON inside a <script> element: escape the characters that could close the
    // element or open a comment (`</script>`, `<!--`) plus U+2028/2029, which
    // some JS parsers treat as line terminators. All are valid \u escapes in JSON.
    private fun escapeScriptJson(s: String): String {
        val out = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '<' -> out.append("\\u003c")
                '>' -> out.append("\\u003e")
                '&' -> out.append("\\u0026")
                ' ' -> out.append("\\u2028")
                ' ' -> out.append("\\u2029")
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}
