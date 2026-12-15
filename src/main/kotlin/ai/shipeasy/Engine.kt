package ai.shipeasy

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Result of [Engine.getFlagDetail]: the gate value plus the reason for it. */
data class FlagDetail(val value: Boolean, val reason: String)

/**
 * Stable reason codes returned in [FlagDetail.reason] (LaunchDarkly
 * variationDetail parity). String constants so the value is forward-compatible
 * if new reasons are added.
 */
object Reason {
    /** Client not initialized yet — no rules blob loaded. */
    const val CLIENT_NOT_READY = "CLIENT_NOT_READY"

    /** The gate name isn't present in the loaded blob. */
    const val FLAG_NOT_FOUND = "FLAG_NOT_FOUND"

    /** Gate present but disabled or killed (enabled=false / killswitch=true). */
    const val OFF = "OFF"

    /** A local override supplied the value (telemetry skipped). */
    const val OVERRIDE = "OVERRIDE"

    /** The gate evaluated true (rules + rollout passed). */
    const val RULE_MATCH = "RULE_MATCH"

    /** The gate evaluated false (rules or rollout did not pass). */
    const val DEFAULT = "DEFAULT"
}

/** A minimal HTTP response the fetch seam returns (status, body, header lookup). */
internal class WireResponse(val status: Int, val body: ByteArray, val header: (String) -> String?)

/**
 * The SDK core: owns the API key, the HTTP client and `/collect` transport, the
 * network switch, telemetry, internal error reporting, the module registry and
 * the fetch / poll lifecycle. Construct ONE per process — typically via the
 * package-level [configure], which builds it and stores it as the global engine
 * backing the lightweight user-bound [Client]. (Renamed from `Client` in 0.8.0;
 * the name `Client` is now the bound handle.)
 *
 * Feature logic lives in the modules (`ai.shipeasy.flags`, `.experiments`,
 * `.events`, `.errors`, `.i18n`); each read here delegates to its module by
 * name. A read whose module is not configured logs one warning and returns its
 * not-ready default. The public constructors start every module.
 */
class Engine internal constructor(
    modules: List<ShipeasyModule>,
    private val apiKey: String,
    baseUrl: String? = null,
    env: String = "prod",
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    // Master network switch — the single gate on ALL outbound requests (flag /
    // experiment fetch, poll, track(), exposure, see(), AND usage telemetry).
    // null ⇒ environment-derived (see [Env.isProductionEnv]): ON in production,
    // OFF everywhere else, so a dev/CI run never phones home unless it opts in.
    // Pass `true`/`false` to force it. [localMode] always forces it off.
    isNetworkEnabled: Boolean? = null,
    // Usage-telemetry switch (the per-evaluation beacon). null ⇒ environment-
    // derived (same inference as [isNetworkEnabled]). Forced off whenever the
    // network is off. `disableTelemetry = true` still forces it off (back-compat).
    isTrackingEnabled: Boolean? = null,
    // Attribute names usable for targeting but never persisted in analytics
    // (LD/Statsig `privateAttributes`). The server evaluates locally, so private
    // attrs never leave for evaluation at all; the only egress is `/collect`, and
    // the listed keys are stripped from every outbound `track()` payload.
    private val privateAttributes: List<String> = emptyList(),
    // Sticky-bucketing store (doc 20 §2), read by the experiments module. When
    // provided, assignment locks a unit to its first-assigned variant. Absent ⇒
    // deterministic. Built-in: [InMemoryStickyStore].
    internal val stickyStore: StickyBucketStore? = null,
    // SDK log verbosity (SILENT < ERROR < WARN < INFO < DEBUG). Sets the level on
    // the shared [Log] helper so every SDK diagnostic is gated. Default WARN.
    private val logLevel: LogLevel = LogLevel.WARN,
    // Opt out of the internal self-monitoring channel — the fire-and-forget
    // report to Shipeasy's OWN project when a runtime reader's last-resort guard
    // swallows an SDK-internal ("on our end") error. Default OFF (reporting ON);
    // always off in localMode. Distinct from [disableTelemetry] (per-eval usage)
    // and the customer-facing see() path. See InternalReport.kt.
    private val disableInternalErrorReporting: Boolean = false,
    // Local (no-network) test mode. Set only via [forTesting]; init/initOnce/
    // track become no-ops and the client never reaches the network.
    internal val localMode: Boolean = false,
    // SSR tag defaults. The tag helpers ([i18nScriptTag] / [bootstrapScriptTag] /
    // [devtoolsScriptTag]) take every argument from here unless the callsite
    // passes one. [clientKey] is the PUBLIC client key — never the server key,
    // which must not reach a browser.
    internal val clientKey: String? = null,
    internal val profile: String? = null,
    private val projectId: String? = null,
    private val cdnBaseUrl: String? = null,
    // Opt-in: honor the UNSIGNED `se_ov_dev` URL-override cookie on server reads.
    // Active only when this is true AND the process is non-production (see
    // [devOverridesActive]); never in production. Default off.
    devOverrides: Boolean = false,
    // How long a fetched i18n strings blob is reused by [t] / [i18nInlineData]
    // before it is re-fetched. 0 disables the cache (every call fetches).
    internal val i18nCacheTtlSeconds: Long = 60,
) : AutoCloseable {

    /**
     * Build an engine with EVERY module started (the full barrel). Prefer
     * [configure]; this constructor stays for advanced / back-compat use.
     */
    constructor(
        apiKey: String,
        baseUrl: String? = null,
        env: String = "prod",
        disableTelemetry: Boolean = false,
        telemetryUrl: String? = null,
        isNetworkEnabled: Boolean? = null,
        isTrackingEnabled: Boolean? = null,
        privateAttributes: List<String> = emptyList(),
        stickyStore: StickyBucketStore? = null,
        logLevel: LogLevel = LogLevel.WARN,
        disableInternalErrorReporting: Boolean = false,
        localMode: Boolean = false,
        clientKey: String? = null,
        profile: String? = null,
        projectId: String? = null,
        cdnBaseUrl: String? = null,
        devOverrides: Boolean = false,
        i18nCacheTtlSeconds: Long = 60,
    ) : this(
        AllModules.list(), apiKey, baseUrl, env, disableTelemetry, telemetryUrl, isNetworkEnabled,
        isTrackingEnabled, privateAttributes, stickyStore, logLevel, disableInternalErrorReporting, localMode,
        clientKey, profile, projectId, cdnBaseUrl, devOverrides, i18nCacheTtlSeconds,
    )

    // Missing-setting warnings already logged, keyed "helper.setting": a tag
    // helper runs on every render and one misconfiguration must not log a line
    // per request.
    private val warnedTagSettings = ConcurrentHashMap<String, Boolean>()
    private val baseUrl: String = (baseUrl ?: "https://api.shipeasy.ai").trimEnd('/')
    internal val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    // Deployment env, tagged onto see() error events (telemetry already carries
    // it separately on its own beacon path).
    internal val env: String = env

    // Master network gate — resolved once at construction. localMode always forces
    // offline; otherwise honour an explicit isNetworkEnabled, else default to
    // prod-on (see [Env.isProductionEnv]). `offline` is the "no network at all"
    // state every fetch / track / see / poll / telemetry path keys on.
    private val networkEnabled: Boolean =
        if (localMode) false else (isNetworkEnabled ?: Env.isProductionEnv(env))
    internal val offline: Boolean = !networkEnabled

    // Whether the per-eval usage telemetry beacon may fire. Off whenever the
    // network is off; else honour an explicit isTrackingEnabled (or the legacy
    // disableTelemetry), else default to prod-on (quiet outside production).
    private val trackingEnabled: Boolean =
        networkEnabled && !disableTelemetry && (isTrackingEnabled ?: Env.isProductionEnv(env))

    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Injectable seam for the see() /collect POST (errors module). Defaults to a
    // fire-and-forget POST on the IO scope. Same-package [internal] so tests can
    // capture the wire body synchronously without a real network.
    internal var seeSender: (ByteArray) -> Unit = { body ->
        scope.launch {
            runCatching { post("/collect", body) }
                .onFailure { Log.warn("see() send failed: ${it.message}") }
        }
    }

    // Injectable seam for the track() / exposure /collect POST (events and
    // experiments modules). Mirrors [seeSender].
    internal var eventSender: (ByteArray) -> Unit = { body ->
        scope.launch {
            runCatching { post("/collect", body) }
                .onFailure { Log.warn("event send failed: ${it.message}") }
        }
    }

    // Injectable seam for the blob GETs (`/sdk/flags`, `/sdk/experiments`) the
    // modules' data sources issue. Tests install a recording stub.
    internal var httpGetter: (path: String, etag: String?) -> WireResponse = { path, etag ->
        val b = HttpRequest.newBuilder(URI.create(this.baseUrl + path))
            .timeout(Duration.ofSeconds(10))
            .header("X-SDK-Key", apiKey)
            .GET()
        if (etag != null) b.header("If-None-Match", etag)
        val res = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
        WireResponse(res.statusCode(), res.body()) { name -> res.headers().firstValue(name).orElse(null) }
    }

    // Per-evaluation usage telemetry. Default is environment-derived (ON in
    // production, OFF outside it — see [trackingEnabled]). See Telemetry.kt.
    internal val telemetry = Telemetry(
        telemetryUrl ?: "https://t.shipeasy.ai", apiKey, "server", env, !trackingEnabled, http,
    )

    @Volatile internal var pollIntervalSec = 30

    // internal (not private) so same-module tests can mark a network-built engine
    // ready without a fetch (ConfigureClientTest); never exposed to consumers.
    @Volatile internal var initialized = false
    private var pollJob: Job? = null

    // Change listeners. Fire after a background-poll fetch returns NEW data
    // (200, not 304) — never on the initial init() fetch, never in localMode.
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    // Whether `se_ov_dev` is honored: opted in AND non-production (test/offline
    // engines count as non-production). Mutable only so configureFor* can opt in.
    @Volatile internal var devOverrides: Boolean = devOverrides
        set(value) { field = value; warnIfDevOverridesInProduction() }

    internal val devOverridesActive: Boolean
        get() = devOverrides && (localMode || !Env.isProductionEnv(env))

    private val devWarned = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun warnIfDevOverridesInProduction() {
        if (devOverrides && !devOverridesActive && devWarned.compareAndSet(false, true)) {
            Log.warn("devOverrides is enabled but this process looks like production; the se_ov_dev cookie is ignored")
        }
    }

    // ---- Module registry ----

    // State the modules share without naming each other (the flags/experiments
    // rules store lives under ModuleNames.RULES).
    internal val shared = ConcurrentHashMap<String, Any>()

    // Data sources the lifecycle refreshes; empty ⇒ no fetch and no poll.
    internal val refreshables = CopyOnWriteArrayList<Refreshable>()

    private val missing = MissingModuleWarnings("configure")

    private val features: Map<String, Any>

    init {
        warnIfDevOverridesInProduction()
        // Apply the configured verbosity to the shared leveled logger before any
        // diagnostic can fire (last constructed wins, same as the default engine).
        Log.setLevel(logLevel)
        // Wire the internal self-monitoring channel: SDK-internal errors swallowed
        // by the runtime readers' last-resort guards get reported to Shipeasy's
        // own project. Forced off in localMode (test/offline) and when the caller
        // opts out via disableInternalErrorReporting.
        InternalReport.setContext(
            side = "server",
            sdkVersion = VERSION,
            enabled = !disableInternalErrorReporting && !offline,
        )
        val installed = LinkedHashMap<String, Any>()
        for (m in modules) {
            if (installed.containsKey(m.name)) continue
            installed[m.name] = m.install(this)
        }
        features = installed
        // Register as the default engine backing the package-level see() funcs
        // (last constructed wins — the server-SDK analog of TS's shipeasy({key})).
        setDefaultClient(this)
    }

    /** Names of the modules this engine started, in configure order. */
    val moduleNames: Set<String> get() = features.keys

    internal val rules: RulesHost? get() = shared[ModuleNames.RULES] as RulesHost?
    private val flags: FlagsFeature? get() = features[ModuleNames.FLAGS] as FlagsFeature?
    private val experiments: ExperimentsFeature? get() = features[ModuleNames.EXPERIMENTS] as ExperimentsFeature?
    private val events: EventsFeature? get() = features[ModuleNames.EVENTS] as EventsFeature?
    private val errors: ErrorsFeature? get() = features[ModuleNames.ERRORS] as ErrorsFeature?
    private val i18n: I18nFeature? get() = features[ModuleNames.I18N] as I18nFeature?

    /** The installed module part named [name] (test seam). */
    internal fun feature(name: String): Any? = features[name]

    // ---- Lifecycle ----

    suspend fun init() {
        if (offline) return
        fetchAll()
        initialized = true
        // Nothing to poll when no configured module fetches (errors / events / i18n only).
        if (refreshables.isEmpty()) return
        pollJob = scope.launch {
            while (isActive) {
                delay(pollIntervalSec * 1000L)
                runCatching {
                    // Only a background poll that brought NEW data (200, not 304)
                    // counts as a change — the initial init() fetch above never
                    // notifies, and 304s leave the blobs untouched.
                    if (fetchAll()) notifyChange()
                }.onFailure { Log.warn("poll failed: ${it.message}") }
            }
        }
    }

    suspend fun initOnce() {
        if (offline) return
        if (initialized) return
        fetchAll()
        initialized = true
    }

    override fun close() { scope.cancel() }

    /** Refresh every configured data source; true if any brought new data. */
    private suspend fun fetchAll(): Boolean = withContext(Dispatchers.IO) {
        var changed = false
        for (r in refreshables) if (r.refresh()) changed = true
        changed
    }

    // ---- Overrides (test helpers: throw when their module is missing) ----

    /** Seed a local override for a flag. Wins over the fetched blob in [getFlag]. Needs the flags module. */
    fun overrideFlag(name: String, value: Boolean) {
        (flags ?: throw missing.error(ModuleNames.FLAGS, "overrideFlag()")).overrideFlag(name, value)
    }

    /** Seed a local override for a config value (may be null). Needs the flags module. */
    fun overrideConfig(name: String, value: Any?) {
        (flags ?: throw missing.error(ModuleNames.FLAGS, "overrideConfig()")).overrideConfig(name, value)
    }

    /**
     * Seed a local override for an experiment: `universe(...).assign()` then
     * enrols the unit in [group] with [params]. Needs the experiments module.
     */
    fun overrideExperiment(name: String, group: String, params: Any?) {
        (experiments ?: throw missing.error(ModuleNames.EXPERIMENTS, "overrideExperiment()"))
            .overrideExperiment(name, group, params)
    }

    /** Clear every local override (flags, configs, experiments) of the configured modules. */
    fun clearOverrides() {
        flags?.clearOverrides()
        experiments?.clearOverrides()
    }

    // ---- Reads (delegate to the module; missing module ⇒ warn once + default) ----

    /**
     * Evaluate a gate and report WHY (value + reason). A local override
     * short-circuits BEFORE telemetry; otherwise exactly one "gate" beacon is
     * emitted. Without the flags module: `FlagDetail(false, CLIENT_NOT_READY)`.
     */
    fun getFlagDetail(name: String, user: Map<String, Any?>): FlagDetail =
        flags?.getFlagDetail(name, user) ?: run {
            missing.warn(ModuleNames.FLAGS, "getFlagDetail()")
            FlagDetail(false, Reason.CLIENT_NOT_READY)
        }

    /**
     * Read a feature gate. With [default] it is returned ONLY when the gate
     * cannot be evaluated (client not initialized, flag not found, or the flags
     * module is not configured) — never for a gate that legitimately evaluates
     * to false.
     */
    fun getFlag(name: String, user: Map<String, Any?>, default: Boolean = false): Boolean =
        flags?.getFlag(name, user, default) ?: run {
            missing.warn(ModuleNames.FLAGS, "getFlag()")
            default
        }

    /**
     * Read a dynamic config value. [default] is returned when the config key is
     * absent (no override and not present in the loaded blob) or the flags
     * module is not configured. A `null` override is honoured and wins.
     */
    fun getConfig(name: String, default: Any? = null): Any? {
        val f = flags ?: run {
            missing.warn(ModuleNames.FLAGS, "getConfig()")
            return default
        }
        return f.getConfig(name, default)
    }

    /**
     * Assign [user] within [universeName]. A universe is a mutual-exclusion pool,
     * so a unit lands in **at most one** experiment; the returned [Assignment]
     * exposes the variant + resolved params and auto-logs a single exposure when
     * enrolled. An un-enrolled unit still resolves `get()` to the universe
     * defaults. Never throws. Without the experiments module: not enrolled.
     */
    fun assignUniverse(universeName: String, user: Map<String, Any?>): Assignment =
        experiments?.assignUniverse(universeName, user) ?: run {
            missing.warn(ModuleNames.EXPERIMENTS, "universe(name).assign()")
            Assignment(null, null, emptyMap())
        }

    /**
     * The universe-first experiment read entry point:
     * `engine.universe("checkout").assign(user)`. See [assignUniverse].
     */
    fun universe(name: String): UniverseHandle = UniverseHandle(name)

    /** Reusable per-universe handle whose [assign] delegates to [assignUniverse]. */
    inner class UniverseHandle internal constructor(private val universeName: String) {
        fun assign(user: Map<String, Any?>): Assignment = assignUniverse(universeName, user)
    }

    /**
     * Read a killswitch. Without [switchKey], true when the whole killswitch is
     * killed; with it, true when that per-key switch is on. Unknown killswitches
     * — or no flags module — return false.
     */
    fun getKillswitch(name: String, switchKey: String? = null): Boolean =
        flags?.getKillswitch(name, switchKey) ?: run {
            missing.warn(ModuleNames.FLAGS, "getKillswitch()")
            false
        }

    /**
     * Batch-evaluate every loaded gate, config and experiment for [user] into a
     * bootstrap payload (`{flags, configs, experiments, killswitches, universes}`)
     * keyed to match the browser SDK's `window.__SE_BOOTSTRAP` shape. Only the
     * configured modules contribute. No telemetry.
     */
    fun evaluate(user: Map<String, Any?>): Map<String, Any?> {
        val u = withAnonId(user)
        val outFlags = LinkedHashMap<String, Any?>()
        val outConfigs = LinkedHashMap<String, Any?>()
        val outExps = LinkedHashMap<String, Any?>()
        val outUniverses = LinkedHashMap<String, Any?>()
        flags?.bootstrap(u, outFlags, outConfigs)
        experiments?.bootstrap(u, outExps, outUniverses)
        return linkedMapOf(
            "flags" to outFlags,
            "configs" to outConfigs,
            "experiments" to outExps,
            "killswitches" to LinkedHashMap<String, Any?>(),
            "universes" to outUniverses,
        )
    }

    // ---- Events ----

    /** Record a metric event for [userId]. Fire-and-forget. Needs the events module. */
    fun track(userId: String, eventName: String, properties: Map<String, Any?>? = null) {
        val e = events ?: return missing.warn(ModuleNames.EVENTS, "track()")
        e.track(userId, eventName, properties)
    }

    // ---- see() structured error reporting (errors module) ----

    /**
     * Report a caught throwable (or thrown non-throwable). Fire-and-forget; never
     * blocks or throws into the request path. Terminate with `to(outcome)`.
     * Without the errors module: a no-op chain.
     */
    fun see(problem: Any?): SeeChain =
        errors?.see(problem) ?: run {
            missing.warn(ModuleNames.ERRORS, "see()")
            SeeChain(problem) { }
        }

    /**
     * Report a non-exception problem. The name is a stable fingerprint key — put
     * variable data in `extras()`, never in the name.
     */
    fun seeViolation(name: String): SeeChain =
        errors?.see(Violation(name)) ?: run {
            missing.warn(ModuleNames.ERRORS, "seeViolation()")
            SeeChain(Violation(name)) { }
        }

    /** Mark an exception as expected control flow — reports nothing. */
    fun controlFlowException(err: Throwable): ControlFlowChain = ControlFlowChain(err)

    // ---- i18n (i18n module) ----

    /**
     * Translate [key] for [profile] (default: the configured profile) on the
     * server — sdk-ts `i18n.t(key, fallback, vars)` parity. See the package-level
     * [ai.shipeasy.t]. Without the i18n module: [fallback], else the key.
     */
    @JvmOverloads
    fun t(
        key: String,
        fallback: String? = null,
        vars: Map<String, Any?> = emptyMap(),
        profile: String? = null,
    ): String =
        i18n?.t(key, fallback, vars, profile) ?: run {
            missing.warn(ModuleNames.I18N, "t()")
            fallback ?: key
        }

    /** [t] without a fallback, variables first: `t("q.count", mapOf("count" to 5))`. */
    @JvmOverloads
    fun t(key: String, vars: Map<String, Any?>, profile: String? = null): String =
        t(key, null, vars, profile)

    /**
     * BCP 47 locale for [profile]: the published blob's `locale`, else the
     * profile's language (`ru` for `ru:prod`), else `en`.
     */
    @JvmOverloads
    fun i18nLocale(profile: String? = null): String =
        i18n?.i18nLocale(profile) ?: run {
            missing.warn(ModuleNames.I18N, "i18nLocale()")
            "en"
        }

    /** Date / time / number / currency / list / relative-time formatters bound to [i18nLocale]. */
    @JvmOverloads
    fun i18nFormat(profile: String? = null): I18nFormat =
        i18n?.i18nFormat(profile) ?: run {
            missing.warn(ModuleNames.I18N, "i18nFormat()")
            I18nFormat { "en" }
        }

    /** `<script id="i18n-data">` inlining [profile]'s strings. Empty when unavailable. */
    @JvmOverloads
    fun i18nInlineData(profile: String? = null): String =
        i18n?.i18nInlineData(profile) ?: run {
            missing.warn(ModuleNames.I18N, "i18nInlineData()")
            ""
        }

    /** [i18nInlineData] + [i18nScriptTag] for the document `<head>`, for the SAME [profile]. */
    @JvmOverloads
    fun i18nHeadTags(profile: String? = null, hideUntilReady: Boolean = false): String =
        i18n?.i18nHeadTags(profile, hideUntilReady) ?: run {
            missing.warn(ModuleNames.I18N, "i18nHeadTags()")
            ""
        }

    /**
     * Return the i18n loader `<script>` tag (PUBLIC client key). Every argument is
     * OPTIONAL and falls back to what `configure` set. Without the i18n module: "".
     */
    @JvmOverloads
    fun i18nScriptTag(
        clientKey: String? = null,
        profile: String? = null,
        baseUrl: String? = null,
        hideUntilReady: Boolean = false,
    ): String =
        i18n?.i18nScriptTag(clientKey, profile, baseUrl, hideUntilReady) ?: run {
            missing.warn(ModuleNames.I18N, "i18nScriptTag()")
            ""
        }

    // ---- SSR tags (core) ----

    /**
     * Return the cross-platform SSR bootstrap `<script>` tag for a request:
     * /sdk/runtime.js reads its `data-*` attributes, installs `window.shipeasy`,
     * republishes `window.__SE_BOOTSTRAP` for the npm client SDK and writes the
     * anon cookie. No SDK key is embedded — the server key must never reach the
     * browser.
     */
    @JvmOverloads
    fun bootstrapScriptTag(
        user: Map<String, Any?> = emptyMap(),
        anonId: String? = null,
        i18nProfile: String? = null,
        baseUrl: String? = null,
    ): String {
        val payload = evaluate(user)
        val base = cdnBaseFor(baseUrl)
        val profile = profileFor(i18nProfile)
        val attrs = StringBuilder("data-se-bootstrap data-se-boot ")
        attrs.append(attr("data-flags", jsonStr(payload["flags"]))).append(' ')
        attrs.append(attr("data-configs", jsonStr(payload["configs"]))).append(' ')
        attrs.append(attr("data-experiments", jsonStr(payload["experiments"]))).append(' ')
        attrs.append(attr("data-killswitches", jsonStr(payload["killswitches"]))).append(' ')
        attrs.append(attr("data-i18n-profile", profile)).append(' ')
        attrs.append(attr("data-api-url", base))
        if (!anonId.isNullOrEmpty()) attrs.append(' ').append(attr("data-anon-id", anonId))
        // Carry the server-identified user so the browser SDK adopts identity on
        // first paint, killing the anon→identified flip. See
        // experiment-platform/18-identity-bucketing.md.
        val identity = identityAttrs(user)
        if (identity != null) attrs.append(' ').append(attr("data-user", identity))
        return "<script src=\"${escapeAttr("$base/sdk/runtime.js")}\" $attrs></script>"
    }

    /**
     * JSON of the user's identity traits with `anonymous_id` and null values
     * dropped, keys sorted for stable output — or null when nothing identifying
     * remains (an anonymous request emits no `data-user`).
     */
    private fun identityAttrs(user: Map<String, Any?>?): String? {
        if (user.isNullOrEmpty()) return null
        val traits = user.entries
            .filter { it.key != "anonymous_id" && it.value != null }
            .sortedBy { it.key }
            .associateTo(LinkedHashMap()) { it.key to it.value }
        if (traits.isEmpty()) return null
        return jsonStr(traits)
    }

    /**
     * Return the devtools overlay `<script>` tag. `se-devtools.js` is a hosted,
     * self-executing bundle that reads the project and the PUBLIC client key off
     * the tag. Every argument is OPTIONAL and falls back to what `configure` set.
     * [defer] (default true) keeps the overlay off the critical rendering path.
     */
    @JvmOverloads
    fun devtoolsScriptTag(
        projectId: String? = null,
        clientKey: String? = null,
        baseUrl: String? = null,
        defer: Boolean = true,
    ): String {
        val base = cdnBaseFor(baseUrl)
        val pid = if (projectId.isNullOrEmpty()) (this.projectId ?: "") else projectId
        val key = clientKeyFor(clientKey)
        warnMissingTagSetting("devtoolsScriptTag", "projectId", pid)
        warnMissingTagSetting("devtoolsScriptTag", "clientKey", key)
        val attrs = StringBuilder(attr("data-project-id", pid))
        attrs.append(' ').append(attr("data-client-api-key", key))
        if (defer) attrs.append(" defer")
        return "<script src=\"${escapeAttr("$base/se-devtools.js")}\" $attrs></script>"
    }

    // ---- Shared helpers the modules use ----

    /** CDN origin for a tag: the per-call override, else the configured base, else the default. */
    internal fun cdnBaseFor(override: String?): String {
        val chosen = if (override.isNullOrEmpty()) cdnBaseUrl else override
        return (if (chosen.isNullOrEmpty()) DEFAULT_CDN_BASE else chosen).trimEnd('/')
    }

    /** i18n profile a tag carries: the per-call override, else configured, else the default. */
    internal fun profileFor(override: String?): String =
        if (!override.isNullOrEmpty()) override
        else if (!profile.isNullOrEmpty()) profile
        else "en:prod"

    /** The PUBLIC client key a tag carries. */
    internal fun clientKeyFor(override: String?): String =
        if (!override.isNullOrEmpty()) override else (clientKey ?: "")

    /**
     * A tag built with no key / project id is not an error — it renders, and the
     * browser bundle reports what it needs — but it is never what the caller
     * wanted. Logged once per (helper, setting).
     */
    internal fun warnMissingTagSetting(fnName: String, setting: String, value: String) {
        if (value.isNotEmpty()) return
        if (warnedTagSettings.putIfAbsent("$fnName.$setting", true) != null) return
        Log.warn("$fnName(): no $setting — pass it, or set $setting in configure(); the tag will render without it")
    }

    private fun jsonStr(v: Any?): String = runCatching { Wire.encode(v) }.getOrDefault("{}")

    internal fun attr(name: String, value: String): String = "$name=\"${escapeAttr(value)}\""

    internal fun escapeAttr(v: String): String =
        v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;")

    /**
     * Drop caller-marked private attributes from an outbound props bag. A no-op
     * when no private attributes are configured or the bag is empty.
     */
    internal fun stripPrivate(properties: Map<String, Any?>?): Map<String, Any?>? {
        if (properties == null || privateAttributes.isEmpty()) return properties
        return properties.filterKeys { it !in privateAttributes }
    }

    /**
     * Default `anonymous_id` to the request's `__se_anon_id` (resolved by
     * [AnonIdFilter]) when the caller passed no explicit unit. A caller-supplied
     * `user_id`/`anonymous_id` always wins; a no-op when no filter ran.
     */
    internal fun withAnonId(user: Map<String, Any?>): Map<String, Any?> {
        val hasUnit = !user["user_id"]?.toString().isNullOrEmpty() ||
            !user["anonymous_id"]?.toString().isNullOrEmpty()
        val anon = AnonId.current()
        return if (!hasUnit && anon != null) user + ("anonymous_id" to anon) else user
    }

    private fun post(path: String, body: ByteArray) {
        val req = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(10))
            .header("X-SDK-Key", apiKey)
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        val res = http.send(req, HttpResponse.BodyHandlers.discarding())
        if (res.statusCode() >= 400) error("POST $path: ${res.statusCode()}")
    }

    // ---- Change listeners ----

    /**
     * Subscribe to data-change notifications. The listener fires after a
     * background poll fetch returns NEW data (200, not 304). Never fires in
     * localMode (no polling), for the initial [init] fetch, or when no configured
     * module fetches anything. Returns an unsubscribe function.
     */
    fun onChange(listener: () -> Unit): () -> Unit {
        changeListeners.add(listener)
        return { changeListeners.remove(listener) }
    }

    private fun notifyChange() {
        for (l in changeListeners) {
            runCatching { l() }.onFailure { Log.warn("onChange listener threw: ${it.message}") }
        }
    }

    /**
     * Test-only seam: simulate a background poll that brought NEW data — replace
     * the cached blobs and fire change listeners, exactly as the poll loop does
     * on a 200. A no-op for the blobs when neither flags nor experiments is
     * configured.
     */
    internal fun applyDataForTest(
        flags: Map<String, Any?>? = rules?.flagsBlob,
        experiments: Map<String, Any?>? = rules?.experimentsBlob,
    ) {
        rules?.seed(flags, experiments)
        notifyChange()
    }

    companion object {
        /**
         * CDN origin serving the static loader scripts (`/sdk/runtime.js`,
         * `/sdk/i18n/loader.js`) — distinct from the edge API the blobs come from.
         */
        internal const val DEFAULT_CDN_BASE = "https://cdn.shipeasy.ai"

        /**
         * Build a no-network engine for tests with every module started. Telemetry
         * is disabled, `init()`/`initOnce()`/`track()` are no-ops, and no API key
         * is required. Seed values with [overrideFlag]/[overrideConfig]/
         * [overrideExperiment].
         */
        @JvmStatic
        @JvmOverloads
        fun forTesting(
            clientKey: String? = null,
            profile: String? = null,
            projectId: String? = null,
            cdnBaseUrl: String? = null,
        ): Engine = forTesting(AllModules.list(), clientKey, profile, projectId, cdnBaseUrl)

        /** [forTesting] starting only [modules]. */
        internal fun forTesting(
            modules: List<ShipeasyModule>,
            clientKey: String? = null,
            profile: String? = null,
            projectId: String? = null,
            cdnBaseUrl: String? = null,
        ): Engine = Engine(
            modules,
            apiKey = "",
            disableTelemetry = true,
            localMode = true,
            clientKey = clientKey,
            profile = profile,
            projectId = projectId,
            cdnBaseUrl = cdnBaseUrl,
        ).also { it.initialized = true }

        /**
         * Build a fully OFFLINE engine (every module) from pre-captured blobs — no
         * network ever. Unlike [forTesting], seeds the REAL flags + experiments
         * blobs so evaluations run the canonical evaluator against the snapshot.
         *
         * @param flags the body of `GET /sdk/flags` (a map with `gates`/`configs`)
         * @param experiments the body of `GET /sdk/experiments` (a map with
         *   `experiments`/`universes`)
         */
        @JvmStatic
        @JvmOverloads
        fun fromSnapshot(
            flags: Map<String, Any?>,
            experiments: Map<String, Any?>,
            // Optional sticky-bucketing store. Absent ⇒ deterministic.
            stickyStore: StickyBucketStore? = null,
        ): Engine = fromSnapshot(AllModules.list(), flags, experiments, stickyStore)

        /** [fromSnapshot] starting only [modules]. */
        internal fun fromSnapshot(
            modules: List<ShipeasyModule>,
            flags: Map<String, Any?>,
            experiments: Map<String, Any?>,
            stickyStore: StickyBucketStore? = null,
        ): Engine =
            Engine(
                modules,
                apiKey = "",
                disableTelemetry = true,
                stickyStore = stickyStore,
                localMode = true,
            ).also {
                it.rules?.seed(flags, experiments)
                it.initialized = true
            }

        /**
         * Build a fully OFFLINE engine (every module) from a snapshot JSON file on
         * disk: `{ "flags": <GET /sdk/flags body>, "experiments": <GET
         * /sdk/experiments body> }`. See [fromSnapshot].
         */
        @JvmStatic
        fun fromFile(path: String): Engine = fromFile(AllModules.list(), path)

        /** [fromFile] starting only [modules]. */
        @Suppress("UNCHECKED_CAST")
        internal fun fromFile(modules: List<ShipeasyModule>, path: String): Engine {
            val raw = String(Files.readAllBytes(Paths.get(path)))
            val root = Wire.json.parseToJsonElement(raw) as? JsonObject
                ?: error("snapshot file is not a JSON object: $path")
            val flags = (Wire.fromJson(root["flags"]) as? Map<String, Any?>) ?: emptyMap()
            val experiments = (Wire.fromJson(root["experiments"]) as? Map<String, Any?>) ?: emptyMap()
            return fromSnapshot(modules, flags, experiments)
        }
    }
}
