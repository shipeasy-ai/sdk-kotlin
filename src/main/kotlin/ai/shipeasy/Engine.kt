package ai.shipeasy

import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Duration
import java.time.Instant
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

/**
 * Heavyweight evaluation engine: owns the API key, HTTP client, the cached
 * flags/experiments blobs, the background poll timer, local overrides, telemetry
 * and the see() error reporter. Construct ONE per process — typically via the
 * package-level [configure], which builds it and stores it as the global engine
 * backing the lightweight user-bound [Client]. (Renamed from `Client` in 0.8.0;
 * the name `Client` is now the bound handle.)
 */
class Engine(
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
    // Sticky-bucketing store (doc 20 §2). When provided, `getExperiment` locks a
    // unit to its first-assigned variant — changing allocation % or weights won't
    // re-bucket enrolled units (changing the experiment salt is the reshuffle
    // lever). Absent ⇒ deterministic (fully backward compatible). Built-in:
    // [InMemoryStickyStore].
    private val stickyStore: StickyBucketStore? = null,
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
    // track become no-ops and the client never reaches the network. See the
    // "Testing" section of the README.
    private val localMode: Boolean = false,
    // SSR tag defaults. The tag helpers ([i18nScriptTag] / [bootstrapScriptTag] /
    // [devtoolsScriptTag]) take every argument from here unless the callsite
    // passes one, so a template calls `i18nScriptTag()` instead of repeating
    // configuration. [clientKey] is the PUBLIC client key — never the server key,
    // which must not reach a browser.
    private val clientKey: String? = null,
    private val profile: String? = null,
    private val projectId: String? = null,
    private val cdnBaseUrl: String? = null,
    // Opt-in: honor the UNSIGNED `se_ov_dev` URL-override cookie on server reads.
    // Active only when this is true AND the process is non-production (see
    // [devOverridesActive]); never in production. Default off.
    devOverrides: Boolean = false,
    // How long a fetched i18n strings blob is reused by [t] / [i18nInlineData]
    // before it is re-fetched. 0 disables the cache (every call fetches).
    i18nCacheTtlSeconds: Long = 60,
) : AutoCloseable {
    // Missing-setting warnings already logged, keyed "helper.setting": a tag
    // helper runs on every render and one misconfiguration must not log a line
    // per request.
    private val warnedTagSettings = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val baseUrl: String = (baseUrl ?: "https://api.shipeasy.ai").trimEnd('/')
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    // Deployment env, tagged onto see() error events (telemetry already carries
    // it separately on its own beacon path).
    private val env: String = env

    // Master network gate — resolved once at construction. localMode always forces
    // offline; otherwise honour an explicit isNetworkEnabled, else default to
    // prod-on (see [Env.isProductionEnv]). `offline` is the "no network at all"
    // state every fetch / track / see / poll / telemetry path keys on.
    private val networkEnabled: Boolean =
        if (localMode) false else (isNetworkEnabled ?: Env.isProductionEnv(env))
    private val offline: Boolean = !networkEnabled

    // Whether the per-eval usage telemetry beacon may fire. Off whenever the
    // network is off; else honour an explicit isTrackingEnabled (or the legacy
    // disableTelemetry), else default to prod-on (quiet outside production).
    private val trackingEnabled: Boolean =
        networkEnabled && !disableTelemetry && (isTrackingEnabled ?: Env.isProductionEnv(env))

    // Per-process spam guard for see(): repeated reports of the same issue within
    // a 30s window collapse to a single send, with a hard per-process cap.
    private val seeLimiter = SeeLimiter()

    // Injectable seam for the see() / track-style /collect POST. Defaults to a
    // fire-and-forget POST on the IO scope (exactly like track()). Same-package
    // [internal] so tests can capture the wire body synchronously without a real
    // network (mirrors Telemetry's injectable sender).
    internal var seeSender: (ByteArray) -> Unit = { body ->
        scope.launch {
            runCatching { post("/collect", body) }
                .onFailure { Log.warn("see() send failed: ${it.message}") }
        }
    }

    // Injectable seam for the track()/logExposure() /collect POST. Mirrors
    // [seeSender]: default is a fire-and-forget POST on the IO scope; tests
    // install a capturing lambda to read the wire body synchronously.
    internal var eventSender: (ByteArray) -> Unit = { body ->
        scope.launch {
            runCatching { post("/collect", body) }
                .onFailure { Log.warn("event send failed: ${it.message}") }
        }
    }

    // Per-evaluation usage telemetry. Default is environment-derived (ON in
    // production, OFF outside it — see [trackingEnabled]); pass disableTelemetry =
    // true or isTrackingEnabled = false to force it off, isTrackingEnabled = true
    // to force it on. Always off in localMode / when the network is off. See
    // Telemetry.kt.
    private val telemetry = Telemetry(
        telemetryUrl ?: "https://t.shipeasy.ai", apiKey, "server", env, !trackingEnabled, http,
    )
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // Server-side i18n strings ([t], [i18nInlineData]). Gated on the same master
    // network switch as every other request, and keyed by the PUBLIC client key.
    internal val i18nLabels = I18nLabels(
        enabled = !offline,
        clientKey = clientKey ?: "",
        cdnBase = { cdnBaseFor(null) },
        ttlMillis = i18nCacheTtlSeconds.coerceAtLeast(0) * 1000,
        http = http,
    )
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Local overrides (Statsig-style). Thread-safe to match the volatile-blob
    // model: an override, if present, wins over the fetched blob in the getters.
    // configOverrides uses a sentinel so a null override value is honoured.
    private val flagOverrides = ConcurrentHashMap<String, Boolean>()
    private val configOverrides = ConcurrentHashMap<String, NullableBox>()
    private val experimentOverrides = ConcurrentHashMap<String, ExperimentResult>()

    // Bounded per-process exposure dedup (`uid:exp:group`) so auto-exposure from
    // repeated assign() calls doesn't spam /collect. Cleared past a soft cap.
    private val exposureSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile private var flagsBlob: Map<String, Any?>? = null
    @Volatile private var expsBlob: Map<String, Any?>? = null
    @Volatile private var flagsEtag: String? = null
    @Volatile private var expsEtag: String? = null
    @Volatile private var pollIntervalSec = 30
    // internal (not private) so same-module tests can mark a network-built engine
    // ready without a fetch (ConfigureClientTest); never exposed to consumers.
    @Volatile internal var initialized = false
    private var pollJob: Job? = null

    // Change listeners. Fire after a background-poll fetch returns NEW data
    // (200, not 304) — never on the initial init() fetch, never in localMode.
    // CopyOnWriteArrayList so iteration during notify is safe under concurrent
    // (un)subscription.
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

    init {
        warnIfDevOverridesInProduction()
        // Apply the configured verbosity to the shared leveled logger before any
        // diagnostic can fire (last constructed wins, same as the default engine).
        Log.setLevel(logLevel)
        // Register as the default engine backing the package-level see() funcs
        // (last constructed wins — the server-SDK analog of TS's shipeasy({key})).
        setDefaultClient(this)
        // Wire the internal self-monitoring channel: SDK-internal errors swallowed
        // by the runtime readers' last-resort guards get reported to Shipeasy's
        // own project. Forced off in localMode (test/offline) and when the caller
        // opts out via disableInternalErrorReporting.
        InternalReport.setContext(
            side = "server",
            sdkVersion = VERSION,
            enabled = !disableInternalErrorReporting && !offline,
        )
    }

    suspend fun init() {
        if (offline) return
        fetchAll()
        initialized = true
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

    /**
     * Seed a local override for a flag. Wins over the fetched blob in [getFlag].
     * Usable on any client; the common case is a [forTesting] client.
     */
    fun overrideFlag(name: String, value: Boolean) { flagOverrides[name] = value }

    /** Seed a local override for a config value (may be null). Wins in [getConfig]. */
    fun overrideConfig(name: String, value: Any?) { configOverrides[name] = NullableBox(value) }

    /**
     * Seed a local override for an experiment. [getExperiment] then returns
     * `ExperimentResult(inExperiment = true, group = group, params = params)`.
     */
    fun overrideExperiment(name: String, group: String, params: Any?) {
        experimentOverrides[name] = ExperimentResult(true, group, params)
    }

    /** Clear every local override (flags, configs, experiments). */
    fun clearOverrides() {
        flagOverrides.clear()
        configOverrides.clear()
        experimentOverrides.clear()
    }

    /**
     * Evaluate a gate and report WHY (value + reason). The reason is computed
     * entirely at this boundary — the canonical eval ([Eval.evalGate]) is
     * untouched. A local override short-circuits BEFORE telemetry, exactly like
     * [getFlag]'s override path; otherwise exactly one "gate" beacon is emitted.
     */
    @Suppress("UNCHECKED_CAST")
    fun getFlagDetail(name: String, user: Map<String, Any?>): FlagDetail = runCatching {
        // 1. Local override wins and skips telemetry (mirrors the override path).
        flagOverrides[name]?.let { return@runCatching FlagDetail(it, Reason.OVERRIDE) }
        // 1b. Signed DevTools cookie override for this request (same reason, same
        //     telemetry skip as the programmatic path; lower precedence).
        RequestOverrides.current()?.gates?.get(name)?.let { return@runCatching FlagDetail(it, Reason.OVERRIDE) }
        // Single telemetry emit for every non-override path (steps 2–5).
        telemetry.emit("gate", name)
        // 2. No rules blob loaded yet.
        val gates = flagsBlob?.get("gates") as? Map<String, Any?>
            ?: return@runCatching FlagDetail(false, Reason.CLIENT_NOT_READY)
        // 3. Gate absent from the loaded blob.
        val gate = gates[name] as? Map<String, Any?>
            ?: return@runCatching FlagDetail(false, Reason.FLAG_NOT_FOUND)
        // 4. Gate present but disabled / killed — read the same fields the
        //    canonical eval reads (killswitch + enabled) so the two never drift.
        if (boolFlag(gate["killswitch"]) || !boolFlag(gate["enabled"])) {
            return@runCatching FlagDetail(false, Reason.OFF)
        }
        // 5. Real evaluation.
        val value = Eval.evalGate(gate, withAnonId(user))
        FlagDetail(value, if (value) Reason.RULE_MATCH else Reason.DEFAULT)
    }.getOrElse {
        // Runtime reads must never throw into the caller — log at error and fall
        // back to the documented "not ready" default (false). This is an internal
        // ("on our end") failure, so also self-report it to Shipeasy's own project
        // (fire-and-forget, never throws); the stable label is the issue subject.
        Log.error("getFlagDetail('$name') threw, returning safe default: ${it.message}")
        InternalReport.report("flags.getFlagDetail", it)
        FlagDetail(false, Reason.CLIENT_NOT_READY)
    }

    /**
     * Read a feature gate. With [default] it is returned ONLY when the gate
     * cannot be evaluated (client not initialized or flag not found) — never for
     * a gate that legitimately evaluates to false. The 2-arg form keeps
     * returning false for a missing flag.
     */
    fun getFlag(name: String, user: Map<String, Any?>, default: Boolean = false): Boolean = runCatching {
        val d = getFlagDetail(name, user)
        if (d.reason == Reason.CLIENT_NOT_READY || d.reason == Reason.FLAG_NOT_FOUND) default
        else d.value
    }.getOrElse {
        Log.error("getFlag('$name') threw, returning default: ${it.message}")
        InternalReport.report("flags.getFlag", it)
        default
    }

    // Boundary mirror of Eval's private `enabled` — keeps the OFF check reading
    // the same shape (Boolean or 1/0 Number) the canonical eval reads.
    private fun boolFlag(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toInt() == 1
        else -> false
    }

    /**
     * Default `anonymous_id` to the request's `__se_anon_id` (resolved by
     * [AnonIdFilter]) when the caller passed no explicit unit. A caller-supplied
     * `user_id`/`anonymous_id` always wins; a no-op when no filter ran.
     */
    private fun withAnonId(user: Map<String, Any?>): Map<String, Any?> {
        val hasUnit = !user["user_id"]?.toString().isNullOrEmpty() ||
            !user["anonymous_id"]?.toString().isNullOrEmpty()
        val anon = AnonId.current()
        return if (!hasUnit && anon != null) user + ("anonymous_id" to anon) else user
    }

    /**
     * Read a dynamic config value. [default] is returned when the config key is
     * absent (no override and not present in the loaded blob). A `null` override
     * is honoured and wins over [default].
     */
    @Suppress("UNCHECKED_CAST")
    fun getConfig(name: String, default: Any? = null): Any? = runCatching {
        configOverrides[name]?.let { return@runCatching it.value }
        RequestOverrides.current()?.configs?.let { if (it.containsKey(name)) return@runCatching it[name] }
        telemetry.emit("config", name)
        val configs = flagsBlob?.get("configs") as? Map<String, Any?> ?: return@runCatching default
        val entry = configs[name] as? Map<String, Any?> ?: return@runCatching default
        entry["value"]
    }.getOrElse {
        Log.error("getConfig('$name') threw, returning default: ${it.message}")
        InternalReport.report("flags.getConfig", it)
        default
    }

    /**
     * Evaluate one experiment by name for [user] — override → full classify
     * pipeline (targeting → universe holdout → holdout gate → sticky → allocation
     * → group), merging the universe defaults under the assigned variant (§B2).
     * Internal: the public surface is `universe(name).assign(user)`. Reused by the
     * SSR [evaluate] bootstrap (keyed by experiment name) and by [assignUniverse].
     */
    @Suppress("UNCHECKED_CAST")
    private fun evalExperiment(name: String, exp: Map<String, Any?>?, user: Map<String, Any?>): ExpStanding {
        experimentOverrides[name]?.let { ov ->
            val universeName = exp?.get("universe") as? String
            val universe = (expsBlob?.get("universes") as? Map<String, Any?>)?.get(universeName) as? Map<String, Any?>
            val defaults = Eval.paramDefaultsFromSchema(universe?.get("param_schema"))
            val ovParams = (ov.params as? Map<String, Any?>) ?: emptyMap()
            return ExpStanding.group(ov.group, Eval.mergeParams(defaults, ovParams))
        }
        // Signed DevTools cookie: force the group, with that variant's params from
        // the blob when it exists (else the universe defaults), like the above.
        RequestOverrides.current()?.exps?.get(name)?.let { group ->
            val universeName = exp?.get("universe") as? String
            val universe = (expsBlob?.get("universes") as? Map<String, Any?>)?.get(universeName) as? Map<String, Any?>
            val defaults = Eval.paramDefaultsFromSchema(universe?.get("param_schema"))
            val variant = (exp?.get("groups") as? List<Map<String, Any?>>)
                ?.firstOrNull { (it["name"] as? String) == group }
            val gp = (variant?.get("params") as? Map<String, Any?>) ?: emptyMap()
            return ExpStanding.group(group, Eval.mergeParams(defaults, gp))
        }
        return Eval.classifyExperiment(exp, flagsBlob, expsBlob, user, name, stickyStore)
    }

    /**
     * Assign [user] within [universeName]. A universe is a mutual-exclusion pool,
     * so a unit lands in **at most one** experiment; the returned [Assignment]
     * exposes the variant + resolved params and auto-logs a single exposure when
     * enrolled. An un-enrolled unit still resolves `get()` to the universe
     * defaults. Never throws. This is the sole experiment read path (there is no
     * `getExperiment` — a caller asks a universe, not an experiment).
     */
    @Suppress("UNCHECKED_CAST")
    fun assignUniverse(universeName: String, user: Map<String, Any?>): Assignment = runCatching {
        telemetry.emit("experiment", universeName)
        val u = withAnonId(user)
        val universe = (expsBlob?.get("universes") as? Map<String, Any?>)?.get(universeName) as? Map<String, Any?>
        val paramDefaults = Eval.paramDefaultsFromSchema(universe?.get("param_schema"))
        val notEnrolled = { Assignment(null, null, paramDefaults ?: emptyMap()) }
        val exps = expsBlob ?: return@runCatching notEnrolled()

        // Candidate running experiments in this universe. Deterministic order:
        // pool-slice offset asc (slices are disjoint so ≤1 matches under pooling),
        // then name. A universe-held-out or unallocated unit falls through to the
        // defaults-only handle.
        val experimentsMap = (exps["experiments"] as? Map<String, Any?>) ?: emptyMap()
        val candidates = experimentsMap.entries
            .mapNotNull { (name, raw) -> (raw as? Map<String, Any?>)?.let { name to it } }
            .filter { (_, e) -> e["universe"] == universeName && e["status"] == "running" }
            .sortedWith(
                compareBy({ (it.second["poolOffsetBp"] as? Number)?.toInt() ?: 0 }, { it.first }),
            )

        for ((name, exp) in candidates) {
            val c = evalExperiment(name, exp, u)
            if (c.state == ExpStanding.State.GROUP) {
                val group = c.group ?: "control"
                // On-read exposure (spec step 7): defer the single exposure to the
                // first param read via the callback, instead of firing it here at
                // assign time.
                return@runCatching Assignment(
                    name,
                    c.group,
                    c.params ?: emptyMap(),
                    onExpose = { postExposure(u, name, group) },
                )
            }
            // "holdout"/"out": try the next candidate — under pooling only one slice
            // can match, so the loop naturally lands on the winner (or falls through).
        }
        notEnrolled()
    }.getOrElse {
        Log.error("universe('$universeName').assign() threw, returning not-enrolled default: ${it.message}")
        InternalReport.report("flags.assignUniverse", it)
        Assignment(null, null, emptyMap())
    }

    /**
     * The universe-first experiment read entry point:
     * `engine.universe("checkout").assign(user)`. Returns a reusable handle bound
     * to one universe; `assign(user)` picks the ≤1 experiment the unit is pooled
     * into and auto-logs a single exposure. See [assignUniverse].
     */
    fun universe(name: String): UniverseHandle = UniverseHandle(name)

    /** Reusable per-universe handle whose [assign] delegates to [assignUniverse]. */
    inner class UniverseHandle internal constructor(private val universeName: String) {
        fun assign(user: Map<String, Any?>): Assignment = assignUniverse(universeName, user)
    }

    /**
     * Read a killswitch from the loaded flags blob. Without [switchKey], returns
     * true when the whole killswitch is killed. With [switchKey], returns true
     * when that specific per-key override switch is on. Unknown killswitches /
     * switches return false. Not user-scoped (mirrors the TS engine's
     * `getKillswitch`); exposed on [Client] for one-stop ergonomics.
     */
    @Suppress("UNCHECKED_CAST")
    fun getKillswitch(name: String, switchKey: String? = null): Boolean = runCatching {
        // Signed DevTools cookie: gates{} covers kill switches too; whole-switch
        // reads only (named sub-switches are left alone). Skips telemetry like an override.
        if (switchKey == null) RequestOverrides.current()?.gates?.get(name)?.let { return@runCatching it }
        telemetry.emit("ks", name)
        val ks = (flagsBlob?.get("killswitches") as? Map<String, Any?>)?.get(name) as? Map<String, Any?>
            ?: return@runCatching false
        if (switchKey == null) return@runCatching boolFlag(ks["killed"])
        // Named-switch semantics (cross-SDK contract): a configured switch key
        // wins; an UNCONFIGURED key falls back to the kill switch's top-level
        // value (so getKillswitch(name, variable) is safe before any per-key
        // override is published).
        val switches = ks["switches"] as? Map<String, Any?>
        if (switches != null && switches.containsKey(switchKey)) {
            return@runCatching boolFlag(switches[switchKey])
        }
        boolFlag(ks["killed"])
    }.getOrElse {
        Log.error("getKillswitch('$name') threw, returning false: ${it.message}")
        InternalReport.report("flags.getKillswitch", it)
        false
    }

    /**
     * Batch-evaluate every loaded gate, config and experiment for [user] into a
     * bootstrap payload (`{flags, configs, experiments, killswitches}`) keyed to
     * match the browser SDK's `window.__SE_BOOTSTRAP` shape. Local overrides
     * win. Killswitches are folded into per-gate evaluation, so the standalone
     * `killswitches` map is empty for this SDK. No telemetry (a batch evaluate
     * is not a per-flag exposure).
     */
    @Suppress("UNCHECKED_CAST")
    fun evaluate(user: Map<String, Any?>): Map<String, Any?> {
        val u = withAnonId(user)
        val flags = flagsBlob
        val exps = expsBlob

        val outFlags = LinkedHashMap<String, Any?>()
        val outConfigs = LinkedHashMap<String, Any?>()
        val outExps = LinkedHashMap<String, Any?>()
        // Per-universe param defaults so the client can resolve
        // `universe(name).get()` to a default even when not enrolled anywhere.
        val outUniverses = LinkedHashMap<String, Any?>()

        (flags?.get("gates") as? Map<String, Any?>)?.forEach { (name, gate) ->
            outFlags[name] = flagOverrides[name] ?: Eval.evalGate(gate as Map<String, Any?>, u)
        }
        (flags?.get("configs") as? Map<String, Any?>)?.forEach { (name, entry) ->
            outConfigs[name] =
                if (configOverrides.containsKey(name)) configOverrides[name]?.value
                else (entry as? Map<String, Any?>)?.get("value")
        }
        val universesBlob = exps?.get("universes") as? Map<String, Any?>
        (exps?.get("experiments") as? Map<String, Any?>)?.forEach { (name, expRaw) ->
            val exp = expRaw as? Map<String, Any?>
            val uniName = exp?.get("universe") as? String
            if (uniName != null && !outUniverses.containsKey(uniName)) {
                val universe = universesBlob?.get(uniName) as? Map<String, Any?>
                outUniverses[uniName] = linkedMapOf<String, Any?>(
                    "defaults" to (Eval.paramDefaultsFromSchema(universe?.get("param_schema")) ?: emptyMap<String, Any?>()),
                )
            }
            // Merged params (universe defaults ⊕ variant) come out of classify.
            val c = evalExperiment(name, exp, u)
            outExps[name] =
                if (c.state == ExpStanding.State.GROUP) {
                    linkedMapOf<String, Any?>(
                        "inExperiment" to true,
                        "group" to (c.group ?: "control"),
                        "params" to (c.params ?: emptyMap<String, Any?>()),
                        "universe" to uniName,
                    )
                } else {
                    linkedMapOf<String, Any?>(
                        "inExperiment" to false,
                        "group" to "control",
                        "params" to emptyMap<String, Any?>(),
                        "universe" to uniName,
                    )
                }
        }

        return linkedMapOf(
            "flags" to outFlags,
            "configs" to outConfigs,
            "experiments" to outExps,
            "killswitches" to LinkedHashMap<String, Any?>(),
            "universes" to outUniverses,
        )
    }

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
     * Return the i18n loader `<script>` tag. The loader fetches translations for
     * the profile using the PUBLIC client key (safe to embed in HTML).
     *
     * Every argument is OPTIONAL and falls back to what `configure` set:
     * [clientKey] to the configured client key, [profile] to the configured
     * profile, [baseUrl] to the configured CDN base.
     */
    @JvmOverloads
    fun i18nScriptTag(
        clientKey: String? = null,
        profile: String? = null,
        baseUrl: String? = null,
        hideUntilReady: Boolean = false,
    ): String {
        val base = cdnBaseFor(baseUrl)
        val key = clientKeyFor(clientKey)
        warnMissingTagSetting("i18nScriptTag", "clientKey", key)
        val hide = if (hideUntilReady) " ${attr("data-hide-until-ready", "true")}" else ""
        return "<script src=\"${escapeAttr("$base/sdk/i18n/loader.js")}\" " +
            "${attr("data-key", key)} ${attr("data-profile", profileFor(profile))}$hide></script>"
    }

    // ---- server-side i18n (shipeasy ops #743 / #744 / #740 parity) ----

    /**
     * Translate [key] for [profile] (default: the configured profile) on the
     * server, so SSR HTML carries the real copy before the loader runs. Same
     * contract as sdk-ts `i18n.t(key, fallback, vars)` and sdk-ruby
     * `Shipeasy::I18n.t`.
     *
     * - A numeric `count` variable picks a plural form: `key.<category>` for the
     *   locale's CLDR category, then `key.other`, then `key`.
     * - The value is rendered as an ICU message ([I18nMessage], the subset every
     *   Shipeasy renderer shares): `{{var}}` / `{var}`, `{n, number}`,
     *   `{d, date}` / `{d, time}`, `{n, plural, …}`, `{n, selectordinal, …}` and
     *   `{g, select, …}`. A missing variable or a malformed block renders its
     *   source text verbatim.
     * - A missing key, or a profile whose strings can't be fetched (no client
     *   key, fetch failed), renders [fallback] with the same variables and plural
     *   rules; with no fallback, the key itself.
     * - Test/offline mode or a network-off process returns the key verbatim, so
     *   tests assert against stable data. Never throws.
     */
    @JvmOverloads
    fun t(
        key: String,
        fallback: String? = null,
        vars: Map<String, Any?> = emptyMap(),
        profile: String? = null,
    ): String =
        runCatching {
            // Network off is the render-keys-only mode: the key, uninterpolated,
            // even when a fallback is given (sdk-ruby `render_keys_only`).
            if (offline) return key
            val p = profileFor(profile)
            val blob = i18nLabels.fetch(p)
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

    /**
     * [t] without a fallback, variables first: `t("q.count", mapOf("count" to 5))`
     * (the shape of sdk-ruby's `i18n_t(key, vars)`).
     */
    @JvmOverloads
    fun t(key: String, vars: Map<String, Any?>, profile: String? = null): String =
        t(key, null, vars, profile)

    /**
     * BCP 47 locale for [profile]: the published blob's `locale`, else the
     * profile's language (`ru` for `ru:prod`), else `en`.
     */
    @JvmOverloads
    fun i18nLocale(profile: String? = null): String {
        val p = profileFor(profile)
        val blob = runCatching { i18nLabels.fetch(p) }.getOrNull()
        return localeOf(blob, p)
    }

    /**
     * Date / time / number / currency / list / relative-time formatters bound to
     * [i18nLocale] of [profile]; the locale is re-read on every call.
     */
    @JvmOverloads
    fun i18nFormat(profile: String? = null): I18nFormat = I18nFormat { i18nLocale(profile) }

    /**
     * The `<script id="i18n-data" type="application/json">` tag inlining
     * [profile]'s strings blob, so the browser renders translated copy on first
     * paint with no fetch. Empty string when the blob can't be fetched.
     */
    @JvmOverloads
    fun i18nInlineData(profile: String? = null): String {
        val blob = runCatching { i18nLabels.fetch(profileFor(profile)) }.getOrNull() ?: return ""
        val body = runCatching { json.encodeToString(JsonObject.serializer(), blob.raw) }.getOrNull() ?: return ""
        return "<script id=\"i18n-data\" type=\"application/json\">${escapeScriptJson(body)}</script>"
    }

    /**
     * [i18nInlineData] + [i18nScriptTag] for the document `<head>`, both for the
     * SAME [profile]. The loader re-fetches whatever its `data-profile` names, so
     * a loader left on the configured profile would replace the inlined per-user
     * language with the default one (the sdk-ruby #740 bug).
     */
    @JvmOverloads
    fun i18nHeadTags(profile: String? = null, hideUntilReady: Boolean = false): String {
        val inline = i18nInlineData(profile)
        val loader = i18nScriptTag(profile = profile, hideUntilReady = hideUntilReady)
        return if (inline.isEmpty()) loader else "$inline\n$loader"
    }

    private fun localeOf(blob: LabelBlob?, profile: String): String =
        blob?.locale ?: localeFromProfile(profile) ?: "en"

    /**
     * Return the devtools overlay `<script>` tag. `se-devtools.js` is a hosted,
     * self-executing bundle — nothing to install — that reads the project and the
     * PUBLIC client key off the tag. The overlay opens with Shift+Alt+S or on any
     * page loaded with `?se=1`.
     *
     * Every argument is OPTIONAL and falls back to what `configure` set.
     * [defer] (default true) keeps the overlay off the critical rendering path —
     * a developer tool is never needed for first paint.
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

    /** CDN origin for a tag: the per-call override, else the configured base, else the default. */
    private fun cdnBaseFor(override: String?): String =
        cdnBase(if (override.isNullOrEmpty()) cdnBaseUrl else override)

    /** i18n profile a tag carries: the per-call override, else configured, else the default. */
    private fun profileFor(override: String?): String =
        if (!override.isNullOrEmpty()) override
        else if (!profile.isNullOrEmpty()) profile!!
        else "en:prod"

    /** The PUBLIC client key a tag carries. */
    private fun clientKeyFor(override: String?): String =
        if (!override.isNullOrEmpty()) override else (clientKey ?: "")

    /**
     * A tag built with no key / project id is not an error — it renders, and the
     * browser bundle reports what it needs — but it is never what the caller
     * wanted. Logged once per (helper, setting).
     */
    private fun warnMissingTagSetting(fnName: String, setting: String, value: String) {
        if (value.isNotEmpty()) return
        if (warnedTagSettings.putIfAbsent("$fnName.$setting", true) != null) return
        Log.warn("$fnName(): no $setting — pass it, or set $setting in configure(); the tag will render without it")
    }

    private fun cdnBase(override: String?): String =
        (if (override.isNullOrEmpty()) DEFAULT_CDN_BASE else override).trimEnd('/')

    private fun jsonStr(v: Any?): String =
        runCatching { json.encodeToString(JsonElement.serializer(), toJsonElement(v)) }.getOrDefault("{}")

    private fun attr(name: String, value: String): String = "$name=\"${escapeAttr(value)}\""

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
                '\u2028' -> out.append("\\u2028")
                '\u2029' -> out.append("\\u2029")
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    private fun escapeAttr(v: String): String =
        v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;")

    /**
     * Drop caller-marked private attributes from an outbound props bag. A no-op
     * when no private attributes are configured or the bag is empty.
     */
    private fun stripPrivate(properties: Map<String, Any?>?): Map<String, Any?>? {
        if (properties == null || privateAttributes.isEmpty()) return properties
        return properties.filterKeys { it !in privateAttributes }
    }

    fun track(userId: String, eventName: String, properties: Map<String, Any?>? = null) {
        if (offline) return
        // Fire-and-forget: an unexpected throwable must never surface to the caller.
        runCatching {
            val safeProps = stripPrivate(properties)
            val event = buildMap<String, Any?> {
                put("type", "metric"); put("event_name", eventName); put("user_id", userId)
                put("ts", Instant.now().toEpochMilli())
                if (!safeProps.isNullOrEmpty()) put("properties", safeProps)
            }
            val body = mapOf("events" to listOf(event))
            eventSender(json.encodeToString(JsonElement.serializer(), toJsonElement(body)).toByteArray())
        }.onFailure { Log.error("track('$eventName') failed: ${it.message}") }
    }

    /**
     * POST a single exposure for an enrolled `(user, experiment, group)`. Deduped
     * per process (bounded set) so repeated `assign()` calls in one server don't
     * spam `/collect`. Fire-and-forget; no-op when offline (localMode or the
     * network switch off). This is how
     * [assignUniverse] auto-logs — the browser's auto-exposure parity for SSR.
     */
    private fun postExposure(user: Map<String, Any?>, experiment: String, group: String) {
        if (offline) return
        runCatching {
            val userId = user["user_id"]?.toString()?.takeIf { it.isNotEmpty() }
            val anonId = user["anonymous_id"]?.toString()?.takeIf { it.isNotEmpty() }
            val dedupKey = "${userId ?: anonId ?: ""}:$experiment:$group"
            if (!exposureSeen.add(dedupKey)) return
            if (exposureSeen.size > 5000) exposureSeen.clear()
            val event = buildMap<String, Any?> {
                put("type", "exposure"); put("experiment", experiment); put("group", group)
                userId?.let { put("user_id", it) }
                anonId?.let { put("anonymous_id", it) }
                put("ts", Instant.now().toEpochMilli())
            }
            val body = mapOf("events" to listOf(event))
            eventSender(json.encodeToString(JsonElement.serializer(), toJsonElement(body)).toByteArray())
        }.onFailure { Log.error("exposure send for '$experiment' failed: ${it.message}") }
    }

    // ---- see() structured error reporting ----

    /**
     * Report a caught throwable (or thrown non-throwable). Fire-and-forget; never
     * blocks or throws into the request path. Terminate with `to(outcome)`:
     *
     * ```kotlin
     * engine.see(e).causesThe("checkout").to("use cached prices")
     * ```
     */
    fun see(problem: Any?): SeeChain = SeeChain(problem, ::dispatchSee)

    /**
     * Report a non-exception problem. The name is a stable fingerprint key — put
     * variable data in `extras()`, never in the name.
     */
    fun seeViolation(name: String): SeeChain = SeeChain(Violation(name), ::dispatchSee)

    /** Mark an exception as expected control flow — reports nothing. */
    fun controlFlowException(err: Throwable): ControlFlowChain = ControlFlowChain(err)

    // Build the wire event and fire-and-forget POST it to /collect. No-op when
    // offline (localMode or the network switch off). Spam-guarded. Never raises
    // into caller code.
    private fun dispatchSee(built: BuiltSee) {
        if (offline) return
        runCatching {
            val ev = buildSeeEvent(
                built.problem,
                built.subject,
                built.outcome,
                stripPrivate(built.extras),
                side = "server",
                sdkVersion = VERSION,
                env = env,
                correlationId = SeeContext.correlationId(),
            )
            if (!seeLimiter.shouldSend(ev)) return
            val body = mapOf("events" to listOf(ev))
            seeSender(json.encodeToString(JsonElement.serializer(), toJsonElement(body)).toByteArray())
        }.onFailure { Log.error("see() send failed: ${it.message}") }
    }

    /** Returns true if either blob was refreshed with new data (200, not 304). */
    private suspend fun fetchAll(): Boolean = withContext(Dispatchers.IO) {
        var changed = false
        val flagsRes = httpGet("/sdk/flags", flagsEtag)
        flagsRes.headers().firstValue("X-Poll-Interval").ifPresent {
            it.toIntOrNull()?.let { v -> pollIntervalSec = v }
        }
        when (flagsRes.statusCode()) {
            200 -> {
                flagsRes.headers().firstValue("ETag").ifPresent { flagsEtag = it }
                applyFlags(String(flagsRes.body()))
                changed = true
            }
            304 -> {}
            else -> error("/sdk/flags: ${flagsRes.statusCode()}")
        }
        val expsRes = httpGet("/sdk/experiments", expsEtag)
        when (expsRes.statusCode()) {
            200 -> {
                expsRes.headers().firstValue("ETag").ifPresent { expsEtag = it }
                applyExps(String(expsRes.body()))
                changed = true
            }
            304 -> {}
            else -> error("/sdk/experiments: ${expsRes.statusCode()}")
        }
        changed
    }

    // Decode + store the body of /sdk/flags (resp. /sdk/experiments). Factored
    // out of fetchAll so the wire-decode path is named and reusable.
    @Suppress("UNCHECKED_CAST")
    private fun applyFlags(body: String) {
        flagsBlob = fromJsonElement(json.parseToJsonElement(body)) as? Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun applyExps(body: String) {
        expsBlob = fromJsonElement(json.parseToJsonElement(body)) as? Map<String, Any?>
    }

    /**
     * Verify a raw `se_ov` cookie value against the project override key served
     * with the flags (`overrideKey` / `overrideKeyId` at the top level of
     * `/sdk/flags`). Null — overrides disabled, fail closed — when the platform
     * served no key, or the cookie is invalid/expired. Internal: reached via
     * [withRequestOverrides] / [AnonIdFilter].
     */
    internal fun verifyOverrideCookie(rawCookie: String): OverrideMap? {
        val blob = flagsBlob ?: return null
        val key = blob["overrideKey"] as? String ?: return null
        val keyId = blob["overrideKeyId"] as? String ?: return null
        if (key.isEmpty() || keyId.isEmpty()) return null
        return OverrideCookie.verify(rawCookie, key, keyId)
    }

    /**
     * Subscribe to data-change notifications. The listener fires after a
     * background poll fetch returns NEW data (200, not 304) — i.e. after the
     * cached blobs are refreshed. Never fires in localMode (no polling) and not
     * for the initial [init] fetch. Returns an unsubscribe function.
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
     * on a 200. Lets onChange be exercised without a real network. Same-package
     * [internal] visibility; not part of the public API.
     */
    internal fun applyDataForTest(
        flags: Map<String, Any?>? = flagsBlob,
        experiments: Map<String, Any?>? = expsBlob,
    ) {
        flagsBlob = flags
        expsBlob = experiments
        notifyChange()
    }

    private fun httpGet(path: String, etag: String?): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(10))
            .header("X-SDK-Key", apiKey)
            .GET()
        if (etag != null) b.header("If-None-Match", etag)
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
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

    private fun toJsonElement(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to toJsonElement(vv) })
        is List<*> -> JsonArray(v.map { toJsonElement(it) })
        else -> JsonPrimitive(v.toString())
    }

    private fun fromJsonElement(e: JsonElement): Any? = when (e) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            e.isString -> e.contentOrNull
            e.booleanOrNull() != null -> e.boolean
            e.longOrNull != null -> e.longOrNull
            e.doubleOrNull != null -> e.doubleOrNull
            else -> e.contentOrNull
        }
        is JsonObject -> e.mapValues { fromJsonElement(it.value) }
        is JsonArray -> e.map { fromJsonElement(it) }
    }

    private fun JsonPrimitive.booleanOrNull(): Boolean? =
        when (contentOrNull?.lowercase()) { "true" -> true; "false" -> false; else -> null }

    // Holds a config override value so a null override is distinguishable from
    // "no override" in a ConcurrentHashMap (which cannot store null values).
    private class NullableBox(val value: Any?)

    companion object {
        /**
         * CDN origin serving the static loader scripts (`/sdk/runtime.js`,
         * `/sdk/i18n/loader.js`) — distinct from the edge API the blobs come from.
         */
        private const val DEFAULT_CDN_BASE = "https://cdn.shipeasy.ai"

        // Profiles are named `<locale>:<env>` (`ru:prod`, `pt-BR:staging`). Same
        // rule as sdk-ts `localeFromProfile` and the CDN loader: a head that isn't
        // a BCP 47-shaped tag (a custom `marketing` profile) names no locale.
        private val LOCALE_TAG = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

        internal fun localeFromProfile(profile: String?): String? {
            val head = (profile ?: "").split(":").first()
            return if (LOCALE_TAG.matches(head)) head else null
        }

        /**
         * Build a no-network engine for tests. Telemetry is disabled, `init()`/
         * `initOnce()`/`track()` are no-ops (never reach the network), and no API
         * key is required. Seed values with [overrideFlag]/[overrideConfig]/
         * [overrideExperiment]; entities with no override fall back to their
         * defaults (flag → false, config → null, experiment → not in experiment).
         */
        @JvmStatic
        @JvmOverloads
        fun forTesting(
            clientKey: String? = null,
            profile: String? = null,
            projectId: String? = null,
            cdnBaseUrl: String? = null,
        ): Engine = Engine(
            apiKey = "",
            disableTelemetry = true,
            localMode = true,
            clientKey = clientKey,
            profile = profile,
            projectId = projectId,
            cdnBaseUrl = cdnBaseUrl,
        ).also { it.initialized = true }

        /**
         * Build a fully OFFLINE engine from pre-captured blobs — no network ever.
         * Reuses the [localMode] plumbing (`init()`/`initOnce()`/`track()` are
         * no-ops, telemetry off) but, unlike [forTesting], seeds the REAL flags +
         * experiments blobs so evaluations run the canonical [Eval] against the
         * snapshot. Local overrides still apply on top.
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
            // Optional sticky-bucketing store. Threaded into experiment eval so an
            // offline engine can exercise sticky assignments. Absent ⇒ deterministic.
            stickyStore: StickyBucketStore? = null,
        ): Engine =
            Engine(
                apiKey = "",
                disableTelemetry = true,
                stickyStore = stickyStore,
                localMode = true,
            ).also {
                it.flagsBlob = flags
                it.expsBlob = experiments
                it.initialized = true
            }

        /**
         * Build a fully OFFLINE engine from a snapshot JSON file on disk. The file
         * must contain `{ "flags": <GET /sdk/flags body>, "experiments": <GET
         * /sdk/experiments body> }`. See [fromSnapshot].
         */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun fromFile(path: String): Engine {
            val snapshotJson = Json { ignoreUnknownKeys = true; isLenient = true }
            val raw = String(Files.readAllBytes(Paths.get(path)))
            val root = snapshotJson.parseToJsonElement(raw) as? JsonObject
                ?: error("snapshot file is not a JSON object: $path")
            val flags = (decode(root["flags"]) as? Map<String, Any?>) ?: emptyMap()
            val experiments = (decode(root["experiments"]) as? Map<String, Any?>) ?: emptyMap()
            return fromSnapshot(flags, experiments)
        }

        // Same JSON → Kotlin coercion the instance fetch path uses, hoisted so the
        // companion can decode a snapshot file without an instance.
        private fun decode(e: JsonElement?): Any? = when (e) {
            null, is JsonNull -> null
            is JsonPrimitive -> when {
                e.isString -> e.contentOrNull
                e.contentOrNull?.lowercase() == "true" -> true
                e.contentOrNull?.lowercase() == "false" -> false
                e.longOrNull != null -> e.longOrNull
                e.doubleOrNull != null -> e.doubleOrNull
                else -> e.contentOrNull
            }
            is JsonObject -> e.mapValues { decode(it.value) }
            is JsonArray -> e.map { decode(it) }
        }
    }
}
