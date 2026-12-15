package ai.shipeasy.i18n

import ai.shipeasy.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** One profile's published strings blob (`{ "locale": "ru", "strings": { … } }`). */
internal class LabelBlob(val locale: String?, val strings: Map<String, String>, val raw: JsonObject)

/**
 * Fetches and caches a profile's published strings for server-side [Engine.t] /
 * [Engine.i18nInlineData].
 *
 * Publishing is PROFILE-WIDE: the whole profile is snapshotted into one blob
 * served from `GET {cdn}/sdk/i18n/strings?profile=…` with the PUBLIC client key
 * (same wire contract as sdk-ts `fetchLabelsForSSR` and sdk-ruby `LabelFetcher`).
 *
 * Cached per (client key, profile) for [ttlMillis]: `t()` runs many times per
 * render and must not cost a round trip each time. A failed refresh keeps
 * serving the last good blob (retrying after [FAILURE_RETRY_MS]) — a CDN blip
 * should not flip a translated page back to raw keys — and with nothing cached
 * yields null, logged at warn. Never throws.
 */
internal class I18nLabels(
    private val enabled: Boolean,
    private val clientKey: String,
    private val cdnBase: () -> String,
    private val ttlMillis: Long,
    private val http: HttpClient,
) {
    private class Entry(val blob: LabelBlob?, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val warned = ConcurrentHashMap<String, Boolean>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // Test seams: the HTTP GET (url, clientKey) → body, and the clock.
    internal var httpGet: (String, String) -> String = ::defaultGet
    internal var clock: () -> Long = System::currentTimeMillis

    fun fetch(profile: String): LabelBlob? {
        if (!enabled) {
            // Expected in test/offline mode (t() returning keys is the point
            // there), so info rather than warn.
            if (warned.putIfAbsent("offline", true) == null) {
                Log.info("i18n: the network is off (test/offline mode or isNetworkEnabled = false), so t() returns keys")
            }
            return null
        }
        if (clientKey.isEmpty()) {
            warnOnce("clientKey", "i18n: no clientKey in configure() — strings can't be fetched, so t() returns keys")
            return null
        }
        val key = "$clientKey:$profile"
        val hit = cache[key]
        if (hit != null && clock() < hit.expiresAt) return hit.blob
        val lock = locks.computeIfAbsent(key) { ReentrantLock() }
        // One request per (key, profile) at a time. While a refresh is in flight,
        // other threads keep serving the stale blob instead of queueing on it;
        // only a cold cache makes them wait for the first fetch.
        if (hit?.blob != null) {
            if (!lock.tryLock()) return hit.blob
        } else {
            lock.lock()
        }
        try {
            val cur = cache[key]
            if (cur != null && clock() < cur.expiresAt) return cur.blob
            return try {
                val blob = load(profile)
                cache[key] = Entry(blob, clock() + ttlMillis)
                blob
            } catch (e: Throwable) {
                Log.warn("i18n: failed to fetch labels for profile '$profile': ${e.message}")
                val stale = cur?.blob
                cache[key] = Entry(stale, clock() + minOf(ttlMillis, FAILURE_RETRY_MS))
                stale
            }
        } finally {
            lock.unlock()
        }
    }

    private fun load(profile: String): LabelBlob {
        val url = "${cdnBase()}/sdk/i18n/strings?profile=${URLEncoder.encode(profile, StandardCharsets.UTF_8)}"
        val obj = json.parseToJsonElement(httpGet(url, clientKey)) as? JsonObject
            ?: error("strings blob is not a JSON object")
        val strings = (obj["strings"] as? JsonObject)?.mapValues { (_, v) -> text(v) } ?: emptyMap()
        val locale = (obj["locale"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        return LabelBlob(locale, strings, obj)
    }

    private fun text(v: JsonElement): String = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()

    private fun defaultGet(url: String, key: String): String {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(5))
            .header("X-SDK-Key", key)
            .header("Accept", "application/json")
            .GET()
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() !in 200..299) error("HTTP ${res.statusCode()} fetching $url")
        return res.body()
    }

    private fun warnOnce(id: String, message: String) {
        if (warned.putIfAbsent(id, true) == null) Log.warn(message)
    }

    companion object {
        /** How soon a failed fetch is retried (capped by the TTL). */
        const val FAILURE_RETRY_MS = 5_000L
    }
}
