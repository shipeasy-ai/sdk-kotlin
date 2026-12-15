package ai.shipeasy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Native mobile client for Android (and any JVM client app).
 *
 * The [configure] / [Client] front door is the SERVER SDK: it holds a **server**
 * key, pulls the raw rules blobs (`GET /sdk/flags` + `/sdk/experiments`) and
 * evaluates locally. That is wrong for a shipped app — a server key must never be
 * embedded in an app binary, and the edge forbids client keys from those blob
 * routes (they are server-key only).
 *
 * [ShipeasyClient] is the CLIENT SDK for that case. It holds a **public client
 * key** (safe to ship), evaluates a single device user server-side over
 * `POST /sdk/evaluate`, and caches the returned assignments. Reads are cheap
 * local lookups. Crucially it persists the device's `anonymous_id` (via
 * [AnonStore]) so a logged-out visitor buckets **identically across app
 * launches** — without persistence a fresh UUID every cold start silently
 * re-buckets every fractional rollout and experiment.
 *
 * On Android, back [AnonStore] with SharedPreferences via the
 * `ai.shipeasy:shipeasy-kotlin-android` artifact (`SharedPreferencesAnonStore` /
 * `configureAndroid(context, clientKey)`), which resolves the persistence for
 * you.
 *
 * ```kotlin
 * configureClient(clientKey = "pk_live_…", store = myAnonStore) // once, at launch
 * shipeasyClient()?.identify(mapOf("user_id" to "u_123"))       // suspend: evaluate + cache
 * val on = shipeasyClient()?.getFlag("new_checkout") ?: false   // cheap cache read
 * ```
 */

/**
 * Persistent, platform-scoped storage for the device's stable anonymous
 * bucketing id (the cross-SDK `__se_anon_id`). Must survive app launches, or a
 * logged-out user re-buckets every fractional rollout on every cold start.
 * `get`/`set` are synchronous and best-effort — a slow or throwing backing store
 * must degrade gracefully, never crash a read.
 *
 * Android apps use `SharedPreferencesAnonStore` from the
 * `ai.shipeasy:shipeasy-kotlin-android` artifact; provide your own to back the id
 * with EncryptedSharedPreferences, DataStore, or a test map.
 */
interface AnonStore {
    /** The stored value for [key], or null when absent/unreadable. */
    fun get(key: String): String?

    /** Persist [value] under [key]. Best-effort — failures must be swallowed. */
    fun set(key: String, value: String)
}

/** In-memory [AnonStore] for tests and no-persistence fallbacks. */
class InMemoryAnonStore(seed: Map<String, String> = emptyMap()) : AnonStore {
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>(seed)
    override fun get(key: String): String? = map[key]
    override fun set(key: String, value: String) { map[key] = value }
}

/**
 * Transport seam: `(path, requestBody) -> (statusCode, responseBody)`. Defaults
 * to a real `java.net.http` POST; tests inject a stub so the suite is hermetic.
 */
typealias ClientTransport = (path: String, body: ByteArray) -> Pair<Int, ByteArray>

/**
 * The native mobile client handle. Holds a public client key, one device user,
 * and the cached assignments from the last `POST /sdk/evaluate`. Build once per
 * app via [configureClient]; read it back with [shipeasyClient]. Reads are
 * blocking cache lookups (safe on any thread); [identify] is `suspend` (it does
 * the network round-trip on [Dispatchers.IO]).
 *
 * The client is modular like the server: flags and experiments read one shared
 * `/sdk/evaluate` result (fetched only when at least one of them is
 * configured), events sends `track()`. A read whose module is missing logs one
 * warning and returns its default.
 */
class ShipeasyClient internal constructor(
    private val clientKey: String,
    modules: List<ShipeasyModule>,
    baseUrl: String? = null,
    private val env: String = "prod",
    private val store: AnonStore = InMemoryAnonStore(),
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    // Master network switch. null ⇒ environment-derived (ON in production, OFF in
    // dev/CI/test — see [Env.isProductionEnv]): the client stays fully offline
    // (reads served from cache/defaults, nothing sent) outside production unless
    // you opt in. Pass `true`/`false` to force it.
    isNetworkEnabled: Boolean? = null,
    // Usage-telemetry switch. null ⇒ environment-derived (same inference). Forced
    // off whenever the network is off; `disableTelemetry = true` still forces off.
    isTrackingEnabled: Boolean? = null,
    private val privateAttributes: List<String> = emptyList(),
    private val transport: ClientTransport? = null,
) {
    private val baseUrl: String = (baseUrl ?: "https://api.shipeasy.ai").trimEnd('/')
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Master network gate — resolved once. Honour an explicit isNetworkEnabled,
    // else default to prod-on (see [Env.isProductionEnv]). When offline the client
    // makes no network call: identify()/refresh()/track() are no-ops and reads are
    // served from cache / defaults.
    private val networkEnabled: Boolean = isNetworkEnabled ?: Env.isProductionEnv(env)
    private val offline: Boolean = !networkEnabled

    // Whether the per-eval usage beacon may fire. Off whenever the network is off;
    // else honour an explicit isTrackingEnabled (or the legacy disableTelemetry),
    // else default to prod-on (quiet outside production).
    private val trackingEnabled: Boolean =
        networkEnabled && !disableTelemetry && (isTrackingEnabled ?: Env.isProductionEnv(env))

    internal val telemetry = Telemetry(
        endpoint = telemetryUrl ?: "https://t.shipeasy.ai",
        sdkKey = clientKey,
        side = "client",
        env = env,
        disabled = !trackingEnabled,
        http = http,
    )

    /** The stable, persisted anonymous bucketing id — resolved once at construction. */
    val anonymousId: String

    @Volatile private var userId: String? = null
    @Volatile private var userAttributes: Map<String, Any?> = emptyMap()
    @Volatile private var sticky: Map<String, Any?> = emptyMap()

    /** True once an `/sdk/evaluate` response has been applied. */
    @Volatile internal var ready = false
        private set

    /** The signed-in user id bound by [identify], or null. */
    internal val boundUserId: String? get() = userId

    private val missing = MissingModuleWarnings("configureClient")
    private val features: Map<String, Any>

    init {
        // Resolve the stable device anon id: adopt the persisted one if valid,
        // else mint a fresh UUID and write it back for the next launch. This is
        // the whole point of the client SDK — bucketing stability across launches.
        val existing = store.get(ANON_KEY)
        anonymousId = if (isValidAnon(existing)) {
            existing!!
        } else {
            val minted = UUID.randomUUID().toString()
            runCatching { store.set(ANON_KEY, minted) }
            minted
        }
        // Restore persisted sticky state so a cold start keeps enrolled units pinned.
        runCatching {
            store.get(STICKY_KEY)?.let { raw ->
                sticky = Wire.decodeObject(raw) ?: emptyMap()
            }
        }
        val installed = LinkedHashMap<String, Any>()
        for (m in modules) {
            if (installed.containsKey(m.name)) continue
            val part = m.installClient(this)
            if (part == null) {
                Log.info("${m.name} has no ShipeasyClient part; ignored by configureClient")
                continue
            }
            installed[m.name] = part
        }
        features = installed
    }

    private val flags: ClientFlagsFeature? get() = features[ModuleNames.FLAGS] as ClientFlagsFeature?
    private val experiments: ClientExperimentsFeature? get() = features[ModuleNames.EXPERIMENTS] as ClientExperimentsFeature?
    private val events: ClientEventsFeature? get() = features[ModuleNames.EVENTS] as ClientEventsFeature?

    /** Names of the modules this client started, in configure order. */
    val moduleNames: Set<String> get() = features.keys

    // ---- Identity ----

    /**
     * Bind the current device user and refresh assignments over the network.
     * The persisted [anonymousId] is always attached, so a signed-in user stays
     * tied to the same device identity. Call at launch (with an empty map for a
     * logged-out visitor), on login, and whenever targeting attributes change.
     */
    suspend fun identify(user: Map<String, Any?> = emptyMap()) {
        userAttributes = user
        user["user_id"]?.toString()?.takeIf { it.isNotEmpty() }?.let { userId = it }
        refresh()
        userId?.let { uid ->
            send(mapOf("type" to "identify", "user_id" to uid, "anonymous_id" to anonymousId, "ts" to now()))
        }
    }

    /** Clear the signed-in user (logout) but keep the stable device id, then re-evaluate anonymously. */
    suspend fun reset() {
        userId = null
        userAttributes = emptyMap()
        refresh()
    }

    /** Re-evaluate for the currently-bound user without changing identity. */
    suspend fun refreshAssignments() = refresh()

    // ---- Reads (served from the cached evaluate response by the modules) ----

    /** The bound gate value, or [default] when not yet evaluated, absent, or no flags module. Never throws. */
    @JvmOverloads
    fun getFlag(name: String, default: Boolean = false): Boolean =
        flags?.getFlag(name, default) ?: run { missing.warn(ModuleNames.FLAGS, "getFlag()"); default }

    /** The bound dynamic config value, or [default] when absent or no flags module. Never throws. */
    @JvmOverloads
    fun getConfig(name: String, default: Any? = null): Any? {
        val f = flags ?: run {
            missing.warn(ModuleNames.FLAGS, "getConfig()")
            return default
        }
        return f.getConfig(name, default)
    }

    /**
     * Assign the device user within a universe: `universe("checkout").assign()`. A
     * universe is a mutual-exclusion pool, so the unit lands in ≤1 experiment; the
     * returned [Assignment] exposes `.group` / `.get(field, fallback)` and
     * auto-logs one exposure when enrolled (pass `logExposure = false` to suppress).
     * An un-enrolled unit still resolves `get()` to the universe defaults. This is
     * the sole experiment read path — there is no `getExperiment`. Never throws.
     */
    fun universe(name: String): ClientUniverseHandle = ClientUniverseHandle(name)

    /** Reusable per-universe handle reading the cached `/sdk/evaluate` response. */
    inner class ClientUniverseHandle internal constructor(private val universeName: String) {
        @JvmOverloads
        fun assign(logExposure: Boolean = true): Assignment =
            experiments?.assign(universeName, logExposure) ?: run {
                missing.warn(ModuleNames.EXPERIMENTS, "universe(name).assign()")
                Assignment(null, null, emptyMap())
            }
    }

    /** Whether killswitch [name] (optionally a named per-key override) is engaged. Never throws. */
    @JvmOverloads
    fun getKillswitch(name: String, switchKey: String? = null): Boolean =
        flags?.getKillswitch(name, switchKey) ?: run { missing.warn(ModuleNames.FLAGS, "getKillswitch()"); false }

    // ---- Events ----

    /** Record a conversion event for the bound user. Private attrs stripped. Fire-and-forget. Needs the events module. */
    @JvmOverloads
    fun track(event: String, props: Map<String, Any?> = emptyMap()) {
        val e = events ?: return missing.warn(ModuleNames.EVENTS, "track()")
        e.track(event, props)
    }

    // ---- Internals ----

    private fun evaluateUser(): Map<String, Any?> = buildMap {
        putAll(userAttributes)
        put("anonymous_id", anonymousId)
        userId?.let { put("user_id", it) }
    }

    internal fun stripPrivate(props: Map<String, Any?>): Map<String, Any?> =
        if (privateAttributes.isEmpty()) props else props.filterKeys { it !in privateAttributes }

    /**
     * POST `/sdk/evaluate` for the bound user and hand the response to the flags /
     * experiments modules. Skipped when neither is configured. Never throws into
     * caller code.
     */
    private suspend fun refresh() {
        if (offline) return // fully offline: reads stay on cache / defaults
        val consumers = features.values.filterIsInstance<EvaluateConsumer>()
        if (consumers.isEmpty()) return // no module reads /sdk/evaluate
        runCatching {
            val body = buildMap<String, Any?> {
                put("user", evaluateUser())
                if (privateAttributes.isNotEmpty()) put("private_attributes", privateAttributes)
                if (sticky.isNotEmpty()) put("sticky", sticky)
            }
            val bytes = Wire.encodeBytes(body)
            val path = "/sdk/evaluate?env=" + URLEncoder.encode(env, StandardCharsets.UTF_8)
            val (status, respBytes) = withContext(Dispatchers.IO) { doPost(path, bytes) }
            if (status != 200) {
                Log.warn("shipeasy: /sdk/evaluate returned HTTP $status")
                return
            }
            val root = Wire.decodeObject(String(respBytes, StandardCharsets.UTF_8)) ?: return
            for (c in consumers) c.apply(root)
            applySticky(root)
            ready = true
        }.onFailure { Log.warn("shipeasy: /sdk/evaluate failed: ${it.message}") }
    }

    // Persist the edge's sticky state so a cold start keeps enrolled units pinned;
    // it rides back on the next /sdk/evaluate request.
    @Suppress("UNCHECKED_CAST")
    private fun applySticky(root: Map<String, Any?>) {
        (root["sticky"] as? Map<String, Any?>)?.let { s ->
            sticky = s
            runCatching { store.set(STICKY_KEY, Wire.encode(s)) }
        }
    }

    /** Fire-and-forget one event to `/collect` with the client key. No-op offline. */
    internal fun send(event: Map<String, Any?>) {
        if (offline) return
        val body = Wire.collectBody(event)
        scope.launch { runCatching { doPost("/collect", body) } }
    }

    private fun doPost(path: String, body: ByteArray): Pair<Int, ByteArray> {
        transport?.let { return it(path, body) }
        val contentType = if (path.startsWith("/collect")) "text/plain" else "application/json"
        val req = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(10))
            .header("X-SDK-Key", clientKey)
            .header("Content-Type", contentType)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
        return res.statusCode() to res.body()
    }

    private fun now(): Long = System.currentTimeMillis()

    internal companion object {
        const val ANON_KEY = "__se_anon_id"
        const val STICKY_KEY = "__se_sticky"
        private val ANON_RE = Regex("^[A-Za-z0-9_-]{1,64}$")
        fun isValidAnon(v: String?): Boolean = v != null && ANON_RE.matches(v)

        fun truthy(v: Any?): Boolean = when (v) {
            is Boolean -> v
            is Number -> v.toInt() == 1
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            else -> false
        }
    }
}

// ---- Package-global native-client front door ----

private val clientRef = AtomicReference<ShipeasyClient?>(null)
private val clientConfigureScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

/**
 * Configure the process-global native [ShipeasyClient] (every module started)
 * and kick off an initial anonymous evaluation so flags resolve before an
 * explicit [ShipeasyClient.identify]. To load only the modules you use, pass a
 * `modules` list (the overload below).
 *
 * First-config-wins. Call once at app launch with your **public client key**
 * (never a server key — a server key must never ship in an app binary). Supply an
 * [store] to persist the device `anonymous_id` across launches (on Android use
 * `SharedPreferencesAnonStore` from `ai.shipeasy:shipeasy-kotlin-android`).
 */
@JvmOverloads
fun configureClient(
    clientKey: String,
    store: AnonStore = InMemoryAnonStore(),
    baseUrl: String? = null,
    env: String = "prod",
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    // Master network switch. null ⇒ environment-derived (ON in production, OFF in
    // dev/CI/test): the client stays offline outside production unless you opt in.
    isNetworkEnabled: Boolean? = null,
    // Usage-telemetry switch. null ⇒ environment-derived (same inference).
    isTrackingEnabled: Boolean? = null,
    privateAttributes: List<String> = emptyList(),
): ShipeasyClient = configureClientWith(
    AllModules.list(), clientKey, store, baseUrl, env, disableTelemetry, telemetryUrl,
    isNetworkEnabled, isTrackingEnabled, privateAttributes,
)

/**
 * [configureClient] starting only [modules] (`FlagsModule`, `ExperimentsModule`,
 * `EventsModule`; errors and i18n have no client part). Flags and experiments
 * share one `/sdk/evaluate` call; with neither listed the client never makes it.
 *
 * ```kotlin
 * configureClient(clientKey = "pk_live_…", modules = listOf(FlagsModule), store = myAnonStore)
 * ```
 */
@JvmOverloads
fun configureClient(
    clientKey: String,
    modules: List<ShipeasyModule>,
    store: AnonStore = InMemoryAnonStore(),
    baseUrl: String? = null,
    env: String = "prod",
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    isNetworkEnabled: Boolean? = null,
    isTrackingEnabled: Boolean? = null,
    privateAttributes: List<String> = emptyList(),
): ShipeasyClient = configureClientWith(
    modules, clientKey, store, baseUrl, env, disableTelemetry, telemetryUrl,
    isNetworkEnabled, isTrackingEnabled, privateAttributes,
)

private fun configureClientWith(
    modules: List<ShipeasyModule>,
    clientKey: String,
    store: AnonStore,
    baseUrl: String?,
    env: String,
    disableTelemetry: Boolean,
    telemetryUrl: String?,
    isNetworkEnabled: Boolean?,
    isTrackingEnabled: Boolean?,
    privateAttributes: List<String>,
): ShipeasyClient {
    clientRef.get()?.let { return it }
    val client = ShipeasyClient(
        clientKey = clientKey,
        modules = modules,
        baseUrl = baseUrl,
        env = env,
        store = store,
        disableTelemetry = disableTelemetry,
        telemetryUrl = telemetryUrl,
        isNetworkEnabled = isNetworkEnabled,
        isTrackingEnabled = isTrackingEnabled,
        privateAttributes = privateAttributes,
    )
    if (clientRef.compareAndSet(null, client)) {
        clientConfigureScope.launch { runCatching { client.identify(emptyMap()) } }
        return client
    }
    return clientRef.get()!!
}

/** The client built by [configureClient], or null if not yet configured. */
fun shipeasyClient(): ShipeasyClient? = clientRef.get()

/** Test seam: drop the global client so a fresh [configureClient] takes effect. */
internal fun resetClientForTests() { clientRef.set(null) }

/**
 * Test seam: build a [ShipeasyClient] with an injected [transport] (no real
 * network) and install it as the global. Not part of the public surface.
 */
internal fun installClientForTests(
    modules: List<ShipeasyModule>,
    clientKey: String = "pk_test",
    store: AnonStore = InMemoryAnonStore(),
    env: String = "prod",
    privateAttributes: List<String> = emptyList(),
    transport: ClientTransport,
): ShipeasyClient {
    val client = ShipeasyClient(
        clientKey = clientKey,
        modules = modules,
        env = env,
        store = store,
        disableTelemetry = true,
        privateAttributes = privateAttributes,
        transport = transport,
    )
    clientRef.set(client)
    return client
}
