package ai.shipeasy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The ergonomic front door: [configure] once at boot, then evaluate per user with
 * `Client(user)`. Mirrors the TypeScript reference (`configure` + `Client`) and
 * the cross-SDK spec — see `.agents/sdk-bound-client-spec.md`.
 *
 * The heavyweight evaluation machinery (HTTP, blob cache, poll timer, overrides,
 * telemetry, see()) lives in [Engine]. [configure] builds ONE [Engine] and stores
 * it as the process-global; the lightweight [Client] reads it and delegates.
 */

/**
 * Transform from your own user object (any shape) into the Shipeasy attribute map
 * (`{ "user_id": ..., "anonymous_id": ..., <targeting attrs> }`) that every flag
 * and experiment evaluation reads. Runs once per `Client(user)` construction.
 */
typealias AttributesFn = (Any?) -> Map<String, Any?>

// Default attributes transform: identity. If the user object is already a map, it
// IS the attribute bag and is used verbatim; anything else becomes empty.
@Suppress("UNCHECKED_CAST")
private val identityAttributes: AttributesFn = { user ->
    if (user is Map<*, *>) user as Map<String, Any?> else emptyMap()
}

@Volatile
private var attributesTransform: AttributesFn = identityAttributes

@Volatile
private var globalEngine: Engine? = null

// First-config-wins guard, mirroring the existing global/default-client logic.
private val configureLock = Any()

// Fire-and-forget scope for the one-shot initOnce() kicked off by configure().
private val configureScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

/**
 * Configure the SDK once at app boot, then evaluate per user with `Client(user)`.
 * Builds the process-wide [Engine] (polling + blob cache + HTTP) with EVERY
 * module started, and registers the [attributes] transform. The first call
 * wins; later calls return the existing engine and leave the transform
 * untouched. To load only the modules you use, pass a `modules` list (the
 * overload below).
 *
 * The engine's one-shot fetch ([Engine.initOnce]) is kicked off fire-and-forget,
 * so `Client(user).getFlag(...)` resolves against real rules without an explicit
 * `init()`. Pass `poll = true` to also keep the rules fresh in the background.
 *
 * ```kotlin
 * import ai.shipeasy.configure
 * import ai.shipeasy.Client
 *
 * configure(
 *     apiKey = System.getenv("SHIPEASY_SERVER_KEY"),
 *     attributes = { u -> mapOf("user_id" to (u as MyUser).id, "plan" to u.plan) },
 * )
 *
 * val flags = Client(currentUser)
 * if (flags.getFlag("new_checkout")) { /* … */ }
 * ```
 */
@JvmOverloads
fun configure(
    apiKey: String,
    attributes: AttributesFn? = null,
    baseUrl: String? = null,
    env: String = "prod",
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    // Master network switch. null ⇒ environment-derived (ON in production, OFF in
    // dev/CI/test — see the Configuration docs): the SDK is fully quiet outside
    // production unless you opt in. Pass `true`/`false` to force it.
    isNetworkEnabled: Boolean? = null,
    // Usage-telemetry switch (the per-eval beacon). null ⇒ environment-derived
    // (same inference as [isNetworkEnabled]). Forced off whenever the network is off.
    isTrackingEnabled: Boolean? = null,
    privateAttributes: List<String> = emptyList(),
    stickyStore: StickyBucketStore? = null,
    poll: Boolean = false,
    logLevel: LogLevel = LogLevel.WARN,
    // Opt out of the internal self-monitoring channel (SDK-internal errors that a
    // runtime reader's last-resort guard swallows are reported to Shipeasy's own
    // project). Default OFF (reporting ON); always off in test/offline mode.
    disableInternalErrorReporting: Boolean = false,
    // SSR tag defaults, read by [i18nScriptTag] / [bootstrapScriptTag] /
    // [devtoolsScriptTag] whenever the callsite passes no argument. [clientKey]
    // is the PUBLIC client key (never the server key); [projectId] is your
    // `proj_...` id, which only the devtools overlay tag needs.
    clientKey: String? = null,
    profile: String? = null,
    projectId: String? = null,
    cdnBaseUrl: String? = null,
    // Opt-in (default false): honor the UNSIGNED dev-only `se_ov_dev` cookie
    // (the `?se_gate_x=true` URL overrides) on server reads. Ignored — with one
    // warning — when the process looks like production.
    devOverrides: Boolean = false,
    // How long server-side i18n ([t], [i18nInlineData], [i18nHeadTags]) reuses a
    // fetched strings blob before re-fetching it. 0 disables the cache.
    i18nCacheTtlSeconds: Long = 60,
): Engine = configureWith(
    AllModules.list(), apiKey, attributes, baseUrl, env, disableTelemetry, telemetryUrl, isNetworkEnabled,
    isTrackingEnabled, privateAttributes, stickyStore, poll, logLevel, disableInternalErrorReporting,
    clientKey, profile, projectId, cdnBaseUrl, devOverrides, i18nCacheTtlSeconds,
)

/**
 * Configure the SDK with only the [modules] you use — the modular form of
 * [configure]. Only listed modules fetch, poll and answer; a read whose module
 * is missing logs one warning and returns its not-ready default, and the JVM
 * never loads an unlisted module's code. Every other argument is the same as
 * [configure]. `modules = emptyList()` starts the core alone.
 *
 * ```kotlin
 * import ai.shipeasy.configure
 * import ai.shipeasy.errors.ErrorsModule
 * import ai.shipeasy.flags.FlagsModule
 *
 * configure(
 *     apiKey = System.getenv("SHIPEASY_SERVER_KEY"),
 *     modules = listOf(FlagsModule, ErrorsModule),
 * )
 * ```
 */
@JvmOverloads
fun configure(
    apiKey: String,
    modules: List<ShipeasyModule>,
    attributes: AttributesFn? = null,
    baseUrl: String? = null,
    env: String = "prod",
    disableTelemetry: Boolean = false,
    telemetryUrl: String? = null,
    isNetworkEnabled: Boolean? = null,
    isTrackingEnabled: Boolean? = null,
    privateAttributes: List<String> = emptyList(),
    stickyStore: StickyBucketStore? = null,
    poll: Boolean = false,
    logLevel: LogLevel = LogLevel.WARN,
    disableInternalErrorReporting: Boolean = false,
    clientKey: String? = null,
    profile: String? = null,
    projectId: String? = null,
    cdnBaseUrl: String? = null,
    devOverrides: Boolean = false,
    i18nCacheTtlSeconds: Long = 60,
): Engine = configureWith(
    modules, apiKey, attributes, baseUrl, env, disableTelemetry, telemetryUrl, isNetworkEnabled,
    isTrackingEnabled, privateAttributes, stickyStore, poll, logLevel, disableInternalErrorReporting,
    clientKey, profile, projectId, cdnBaseUrl, devOverrides, i18nCacheTtlSeconds,
)

private fun configureWith(
    modules: List<ShipeasyModule>,
    apiKey: String,
    attributes: AttributesFn?,
    baseUrl: String?,
    env: String,
    disableTelemetry: Boolean,
    telemetryUrl: String?,
    isNetworkEnabled: Boolean?,
    isTrackingEnabled: Boolean?,
    privateAttributes: List<String>,
    stickyStore: StickyBucketStore?,
    poll: Boolean,
    logLevel: LogLevel,
    disableInternalErrorReporting: Boolean,
    clientKey: String?,
    profile: String?,
    projectId: String?,
    cdnBaseUrl: String?,
    devOverrides: Boolean,
    i18nCacheTtlSeconds: Long,
): Engine {
    synchronized(configureLock) {
        globalEngine?.let { return it }
        attributesTransform = attributes ?: identityAttributes
        val engine = Engine(
            modules = modules,
            apiKey = apiKey,
            baseUrl = baseUrl,
            env = env,
            disableTelemetry = disableTelemetry,
            telemetryUrl = telemetryUrl,
            isNetworkEnabled = isNetworkEnabled,
            isTrackingEnabled = isTrackingEnabled,
            privateAttributes = privateAttributes,
            stickyStore = stickyStore,
            logLevel = logLevel,
            disableInternalErrorReporting = disableInternalErrorReporting,
            clientKey = clientKey,
            profile = profile,
            projectId = projectId,
            cdnBaseUrl = cdnBaseUrl,
            devOverrides = devOverrides,
            i18nCacheTtlSeconds = i18nCacheTtlSeconds,
        )
        globalEngine = engine
        // Fetch lifecycle owned by configure (the docs never tell a user to call
        // init() themselves): poll → initial fetch + background refresh; default →
        // one-shot fire-and-forget fetch (no-op in localMode, and a no-op when no
        // configured module fetches anything).
        configureScope.launch {
            runCatching { if (poll) engine.init() else engine.initOnce() }
        }
        return engine
    }
}

/** The process-global [Engine] built by [configure], or null if not yet configured. */
fun currentEngine(): Engine? = globalEngine

/**
 * Test seam: drop the global engine + reset the attributes transform so a fresh
 * [configure] takes effect. Not part of the public surface customers should use.
 */
internal fun resetConfigureForTests() {
    synchronized(configureLock) {
        globalEngine = null
        attributesTransform = identityAttributes
    }
}

/**
 * Test seam: install a pre-built (e.g. snapshot/offline) [Engine] as the global,
 * with an optional attributes transform, WITHOUT going through configure()'s
 * network-touching `initOnce()`. Mirrors what configure() stores.
 */
internal fun installEngineForTests(engine: Engine, transform: AttributesFn? = null) {
    synchronized(configureLock) {
        globalEngine = engine
        attributesTransform = transform ?: identityAttributes
    }
}

/**
 * A user-bound evaluation handle. Construct one per user/request — it's cheap: it
 * delegates to the [Engine] built by [configure] and does NOT open its own
 * connection, fetch, or poll. The configured [attributes] transform runs once
 * here, so every `getFlag`/`getConfig`/`getExperiment` reads the same bag.
 *
 * The bound attribute bag also picks up the request-scoped `__se_anon_id`
 * (resolved by [AnonIdFilter]) when the user supplied neither `user_id` nor
 * `anonymous_id`, exactly like the per-call [Engine] path.
 *
 * ```kotlin
 * val flags = Client(req.user)
 * flags.getFlag("new_checkout")                 // no user arg — bound at construction
 * flags.getExperiment("price_test", mapOf("price" to 9))
 * ```
 *
 * @throws IllegalStateException if [configure] has not been called yet.
 */
class Client(user: Any?) {
    private val engine: Engine = globalEngine
        ?: throw IllegalStateException(
            "[shipeasy] Client(user) called before configure(apiKey = ...). " +
                "Call configure() once at app boot from ai.shipeasy.",
        )

    /** The resolved attribute bag this handle evaluates against (transform + anon-id). */
    val attributes: Map<String, Any?> = withAnonId(attributesTransform(user))

    /**
     * Read a feature gate. [default] is returned only when the gate can't be
     * evaluated. Fail-safe: any unexpected throwable is caught, logged at error,
     * and [default] returned — a read never throws into the caller.
     */
    @JvmOverloads
    fun getFlag(name: String, default: Boolean = false): Boolean =
        runCatching { engine.getFlag(name, attributes, default) }.getOrElse {
            Log.error("Client.getFlag('$name') threw, returning default: ${it.message}")
            default
        }

    /** Read a feature gate with the reason it resolved that way. Fail-safe. */
    fun getFlagDetail(name: String): FlagDetail =
        runCatching { engine.getFlagDetail(name, attributes) }.getOrElse {
            Log.error("Client.getFlagDetail('$name') threw, returning safe default: ${it.message}")
            FlagDetail(false, Reason.CLIENT_NOT_READY)
        }

    /** Read a dynamic config value. [default] is returned when the key is absent. Fail-safe. */
    @JvmOverloads
    fun getConfig(name: String, default: Any? = null): Any? =
        runCatching { engine.getConfig(name, default) }.getOrElse {
            Log.error("Client.getConfig('$name') threw, returning default: ${it.message}")
            default
        }

    /**
     * Assign the bound user within a universe: `universe("checkout").assign()`. A
     * universe is a mutual-exclusion pool, so the unit lands in ≤1 experiment; the
     * returned [Assignment] exposes `.group` / `.get(field, fallback)` and
     * auto-logs one exposure when enrolled. An un-enrolled unit still resolves
     * `get()` to the universe defaults. This is the sole experiment read path —
     * there is no `getExperiment` (ask a universe, not an experiment). The user is
     * bound at construction, so `assign()` takes no argument. Fail-safe.
     */
    fun universe(name: String): BoundUniverseHandle = BoundUniverseHandle(name)

    /** Reusable per-universe handle bound to this [Client]'s user; `assign()` takes no arg. */
    inner class BoundUniverseHandle internal constructor(private val universeName: String) {
        fun assign(): Assignment =
            runCatching { engine.assignUniverse(universeName, attributes) }.getOrElse {
                Log.error("Client.universe('$universeName').assign() threw, returning not-enrolled default: ${it.message}")
                Assignment(null, null, emptyMap())
            }
    }

    /** Read a killswitch (not user-bound; forwards to [Engine.getKillswitch]). Fail-safe. */
    @JvmOverloads
    fun getKillswitch(name: String, switchKey: String? = null): Boolean =
        runCatching { engine.getKillswitch(name, switchKey) }.getOrElse {
            Log.error("Client.getKillswitch('$name') threw, returning false: ${it.message}")
            false
        }

    /**
     * Record a conversion/metric event for the bound user. The unit is derived
     * from the bound attribute bag (`user_id`, else `anonymous_id`); no user arg.
     * Fire-and-forget — forwards to [Engine.track]. A no-op when the bound bag
     * carries no unit. This is the primary path: a single [Client] now covers
     * `getExperiment` AND the conversion it measures.
     */
    @JvmOverloads
    fun track(event: String, props: Map<String, Any?> = emptyMap()) {
        // Fire-and-forget: never surface a throwable to the caller.
        runCatching {
            val id = boundUnitId() ?: return
            engine.track(id, event, props)
        }.onFailure { Log.error("Client.track('$event') failed: ${it.message}") }
    }

    /** The bound user's unit: `user_id` if present, else `anonymous_id`, else null. */
    private fun boundUnitId(): String? =
        attributes["user_id"]?.toString()?.takeIf { it.isNotEmpty() }
            ?: attributes["anonymous_id"]?.toString()?.takeIf { it.isNotEmpty() }

    private companion object {
        // Mirror Engine.withAnonId: default anonymous_id to the request's
        // __se_anon_id when the caller supplied no explicit unit. A caller-supplied
        // user_id/anonymous_id always wins; a no-op when no AnonIdFilter ran.
        private fun withAnonId(user: Map<String, Any?>): Map<String, Any?> {
            val hasUnit = !user["user_id"]?.toString().isNullOrEmpty() ||
                !user["anonymous_id"]?.toString().isNullOrEmpty()
            val anon = AnonId.current()
            return if (!hasUnit && anon != null) user + ("anonymous_id" to anon) else user
        }
    }
}

// ---- Doc-23 configure() family + package-level helpers ----
//
// The documented surface is exactly configure() (+ these test/offline siblings)
// and the bound Client(user); the heavyweight Engine stays public but
// undocumented. These top-level funs let users avoid naming the Engine in tests,
// overrides, change listeners, and SSR tags.

/**
 * REPLACE the global engine + transform. Unlike [configure] (first-config-wins),
 * the configureFor* siblings replace so a test suite can reconfigure between
 * cases. Closes the previous engine.
 */
private fun installReplace(engine: Engine, transform: AttributesFn?) {
    synchronized(configureLock) {
        globalEngine?.takeIf { it !== engine }?.close()
        globalEngine = engine
        attributesTransform = transform ?: identityAttributes
    }
}

private fun applyOverrides(
    engine: Engine,
    flags: Map<String, Boolean>,
    configs: Map<String, Any?>,
    experiments: Map<String, Pair<String, Any?>>,
) {
    flags.forEach { (name, value) -> engine.overrideFlag(name, value) }
    configs.forEach { (name, value) -> engine.overrideConfig(name, value) }
    experiments.forEach { (name, spec) -> engine.overrideExperiment(name, spec.first, spec.second) }
}

/**
 * Configure Shipeasy in **test mode** — a drop-in sibling of [configure] with no
 * network, ever (no api key needed), every module started. Seed [flags]
 * (`name to bool`), [configs] (`name to value`), [experiments]
 * (`name to (group to params)`), then read them through the ordinary
 * `Client(user)`. REPLACES any prior config so tests can reconfigure freely.
 */
@JvmOverloads
fun configureForTesting(
    attributes: AttributesFn? = null,
    flags: Map<String, Boolean> = emptyMap(),
    configs: Map<String, Any?> = emptyMap(),
    experiments: Map<String, Pair<String, Any?>> = emptyMap(),
    // Same SSR tag defaults as [configure], so a test can exercise the tags.
    clientKey: String? = null,
    profile: String? = null,
    projectId: String? = null,
    cdnBaseUrl: String? = null,
    // Opt in to the unsigned `se_ov_dev` cookie (always non-production here).
    devOverrides: Boolean = false,
): Engine = configureForTestingWith(
    AllModules.list(), attributes, flags, configs, experiments, clientKey, profile, projectId, cdnBaseUrl, devOverrides,
)

/**
 * [configureForTesting] starting only [modules] — list the modules the code
 * under test reads. Seeding [flags] / [configs] needs `FlagsModule` and
 * [experiments] needs `ExperimentsModule` (it throws otherwise: an override that
 * silently does nothing hides a broken test).
 */
@JvmOverloads
fun configureForTesting(
    modules: List<ShipeasyModule>,
    attributes: AttributesFn? = null,
    flags: Map<String, Boolean> = emptyMap(),
    configs: Map<String, Any?> = emptyMap(),
    experiments: Map<String, Pair<String, Any?>> = emptyMap(),
    clientKey: String? = null,
    profile: String? = null,
    projectId: String? = null,
    cdnBaseUrl: String? = null,
    devOverrides: Boolean = false,
): Engine = configureForTestingWith(
    modules, attributes, flags, configs, experiments, clientKey, profile, projectId, cdnBaseUrl, devOverrides,
)

private fun configureForTestingWith(
    modules: List<ShipeasyModule>,
    attributes: AttributesFn?,
    flags: Map<String, Boolean>,
    configs: Map<String, Any?>,
    experiments: Map<String, Pair<String, Any?>>,
    clientKey: String?,
    profile: String?,
    projectId: String?,
    cdnBaseUrl: String?,
    devOverrides: Boolean,
): Engine {
    val engine = Engine.forTesting(modules, clientKey, profile, projectId, cdnBaseUrl)
    engine.devOverrides = devOverrides
    applyOverrides(engine, flags, configs, experiments)
    installReplace(engine, attributes)
    return engine
}

/**
 * Configure Shipeasy **offline** — evaluate the REAL rules from an in-memory
 * [snapshot] (`mapOf("flags" to ..., "experiments" to ...)`) or a JSON [path],
 * with no network, every module started. Optional [flags]/[configs]/
 * [experiments] overrides layer on top. REPLACES any prior config.
 */
@JvmOverloads
fun configureForOffline(
    snapshot: Map<String, Any?>? = null,
    path: String? = null,
    attributes: AttributesFn? = null,
    flags: Map<String, Boolean> = emptyMap(),
    configs: Map<String, Any?> = emptyMap(),
    experiments: Map<String, Pair<String, Any?>> = emptyMap(),
    // Opt in to the unsigned `se_ov_dev` cookie (offline is non-production).
    devOverrides: Boolean = false,
): Engine = configureForOfflineWith(
    AllModules.list(), snapshot, path, attributes, flags, configs, experiments, devOverrides,
)

/** [configureForOffline] starting only [modules]. */
@JvmOverloads
fun configureForOffline(
    modules: List<ShipeasyModule>,
    snapshot: Map<String, Any?>? = null,
    path: String? = null,
    attributes: AttributesFn? = null,
    flags: Map<String, Boolean> = emptyMap(),
    configs: Map<String, Any?> = emptyMap(),
    experiments: Map<String, Pair<String, Any?>> = emptyMap(),
    devOverrides: Boolean = false,
): Engine = configureForOfflineWith(
    modules, snapshot, path, attributes, flags, configs, experiments, devOverrides,
)

@Suppress("UNCHECKED_CAST")
private fun configureForOfflineWith(
    modules: List<ShipeasyModule>,
    snapshot: Map<String, Any?>?,
    path: String?,
    attributes: AttributesFn?,
    flags: Map<String, Boolean>,
    configs: Map<String, Any?>,
    experiments: Map<String, Pair<String, Any?>>,
    devOverrides: Boolean,
): Engine {
    val engine = when {
        path != null -> Engine.fromFile(modules, path)
        snapshot != null -> Engine.fromSnapshot(
            modules,
            (snapshot["flags"] as? Map<String, Any?>) ?: emptyMap(),
            (snapshot["experiments"] as? Map<String, Any?>) ?: emptyMap(),
        )
        else -> throw IllegalArgumentException(
            "configureForOffline requires either a snapshot or a path source")
    }
    engine.devOverrides = devOverrides
    applyOverrides(engine, flags, configs, experiments)
    installReplace(engine, attributes)
    return engine
}

private fun requireEngine(fn: String): Engine =
    globalEngine ?: throw IllegalStateException(
        "$fn(...) called before configure(...) (or a configureFor* sibling)")

/**
 * Force `getFlag(name)` to [value] on the spot, for the current configuration — a
 * quick in-test override layered on top of whatever [configureForTesting] /
 * [configureForOffline] (or [configure]) set up. Wins over the blob until
 * [clearOverrides]. Throws when the flags module is not configured.
 */
fun overrideFlag(name: String, value: Boolean) = requireEngine("overrideFlag").overrideFlag(name, value)

/** Force `getConfig(name)` to [value] on the spot (see [overrideFlag]). Needs the flags module. */
fun overrideConfig(name: String, value: Any?) = requireEngine("overrideConfig").overrideConfig(name, value)

/**
 * Force experiment [name] to enrol in [group]/[params] on the spot (see
 * [overrideFlag]). Throws when the experiments module is not configured.
 */
fun overrideExperiment(name: String, group: String, params: Any?) =
    requireEngine("overrideExperiment").overrideExperiment(name, group, params)

/**
 * Drop every on-the-spot flag/config/experiment override — INCLUDING the seed from
 * [configureForTesting] (test mode has no blob beneath). Under [configureForOffline]
 * evaluations revert to the snapshot.
 */
fun clearOverrides() = requireEngine("clearOverrides").clearOverrides()

/**
 * Register a listener fired after a background poll fetches NEW data. Returns an
 * unsubscribe lambda. Requires `configure(..., poll = true)`.
 */
fun onChange(listener: () -> Unit): () -> Unit = requireEngine("onChange").onChange(listener)

/**
 * SSR bootstrap `<script>` tag for a request (no key embedded), via the
 * configured global engine. Every argument is optional: no [user] renders an
 * anonymous request, and [i18nProfile] / [baseUrl] fall back to the `profile` /
 * `cdnBaseUrl` passed to [configure].
 */
@JvmOverloads
fun bootstrapScriptTag(
    user: Map<String, Any?> = emptyMap(),
    anonId: String? = null,
    i18nProfile: String? = null,
    baseUrl: String? = null,
): String = requireEngine("bootstrapScriptTag").bootstrapScriptTag(user, anonId, i18nProfile, baseUrl)

/**
 * i18n loader `<script>` tag (public client key) for SSR, via the configured
 * global engine. Every argument is optional — [clientKey], [profile] and
 * [baseUrl] fall back to what [configure] set, so the normal call is
 * `i18nScriptTag()`.
 */
@JvmOverloads
fun i18nScriptTag(
    clientKey: String? = null,
    profile: String? = null,
    baseUrl: String? = null,
    hideUntilReady: Boolean = false,
): String = requireEngine("i18nScriptTag").i18nScriptTag(clientKey, profile, baseUrl, hideUntilReady)

/**
 * Translate [key] on the server for [profile] (default: the `profile` passed to
 * [configure]) — sdk-ts `i18n.t(key, fallback, vars)` parity. A numeric `count`
 * in [vars] picks the plural form (`key.one`, `key.few`, … per the locale's CLDR
 * rule, then `key.other`, then `key`); the value renders as an ICU message —
 * `{{var}}` / `{var}`, `{n, number}`, `{d, date}` / `{d, time}`, `{n, plural, …}`,
 * `{n, selectordinal, …}`, `{g, select, …}` (a missing variable or malformed
 * block stays verbatim). A missing key or unfetchable profile
 * renders [fallback] the same way (no fallback → the key). Test / offline mode
 * and a network-off process return the key verbatim. Never throws.
 *
 * ```kotlin
 * t("email.welcome.subject", "Welcome, {{name}}", mapOf("name" to user.name))
 * t("q.count", "{{count}} questions", mapOf("count" to 5), profile = "ru:prod")
 * ```
 */
@JvmOverloads
fun t(
    key: String,
    fallback: String? = null,
    vars: Map<String, Any?> = emptyMap(),
    profile: String? = null,
): String = requireEngine("t").t(key, fallback, vars, profile)

/** [t] without a fallback, variables first: `t("q.count", mapOf("count" to 5))`. */
@JvmOverloads
fun t(key: String, vars: Map<String, Any?>, profile: String? = null): String =
    requireEngine("t").t(key, null, vars, profile)

/**
 * BCP 47 locale of [profile]: the published blob's `locale`, else the profile's
 * language (`ru` for `ru:prod`), else `en`.
 */
@JvmOverloads
fun i18nLocale(profile: String? = null): String = requireEngine("i18nLocale").i18nLocale(profile)

/**
 * Date / time / number / currency / list / relative-time formatters in
 * [i18nLocale] of [profile]. Never throw.
 */
@JvmOverloads
fun i18nFormat(profile: String? = null): I18nFormat = requireEngine("i18nFormat").i18nFormat(profile)

/**
 * `<script id="i18n-data" type="application/json">` inlining [profile]'s strings
 * so the browser renders translated copy on first paint. Empty when the strings
 * can't be fetched.
 */
@JvmOverloads
fun i18nInlineData(profile: String? = null): String = requireEngine("i18nInlineData").i18nInlineData(profile)

/**
 * [i18nInlineData] + [i18nScriptTag] for the document `<head>`, both carrying the
 * SAME [profile] (so the loader never swaps the inlined language for the default).
 */
@JvmOverloads
fun i18nHeadTags(profile: String? = null, hideUntilReady: Boolean = false): String =
    requireEngine("i18nHeadTags").i18nHeadTags(profile, hideUntilReady)

/**
 * Devtools overlay `<script>` tag (hosted `se-devtools.js`; opens with
 * Shift+Alt+S or `?se=1`), via the configured global engine. Every argument is
 * optional — [projectId], [clientKey] and [baseUrl] fall back to what
 * [configure] set. [defer] (default true) keeps the overlay off the critical
 * rendering path.
 */
@JvmOverloads
fun devtoolsScriptTag(
    projectId: String? = null,
    clientKey: String? = null,
    baseUrl: String? = null,
    defer: Boolean = true,
): String = requireEngine("devtoolsScriptTag").devtoolsScriptTag(projectId, clientKey, baseUrl, defer)
