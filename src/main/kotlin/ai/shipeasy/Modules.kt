package ai.shipeasy

import kotlin.coroutines.CoroutineContext

/**
 * One feature module of the SDK. The SDK is a small core plus five modules,
 * each in its own package, each represented by one descriptor object:
 *
 * | Module        | Descriptor                                   | Covers |
 * | ------------- | -------------------------------------------- | ------ |
 * | flags         | `ai.shipeasy.flags.FlagsModule`              | `getFlag` / `getFlagDetail` / `getConfig` / `getKillswitch`, `overrideFlag` / `overrideConfig` |
 * | experiments   | `ai.shipeasy.experiments.ExperimentsModule`  | `universe(name).assign()`, exposures, `overrideExperiment`, sticky bucketing |
 * | events        | `ai.shipeasy.events.EventsModule`            | `track()` |
 * | errors        | `ai.shipeasy.errors.ErrorsModule`            | `see()` / `seeViolation()` reporting |
 * | i18n          | `ai.shipeasy.i18n.I18nModule`                | `t()`, `i18nFormat()`, `i18nLocale()`, the i18n SSR tags |
 *
 * Pass the ones you use to the one configure call:
 *
 * ```kotlin
 * configure(apiKey, modules = listOf(FlagsModule, ErrorsModule))
 * ```
 *
 * Only listed modules fetch, poll and answer; a read whose module is missing
 * logs one warning and returns its not-ready default. Core never references a
 * module's classes, so the JVM never loads an unlisted module and R8 can drop it.
 * The calls without a `modules` list keep starting every module.
 *
 * Closed set: the constructor is internal.
 */
abstract class ShipeasyModule internal constructor(
    /** Stable module name: `flags`, `experiments`, `events`, `errors` or `i18n`. */
    val name: String,
) {
    /** Build this module's server-side part for [engine]. */
    internal abstract fun install(engine: Engine): Any

    /**
     * Build this module's part of the native [ShipeasyClient], or null when the
     * module has none (errors and i18n are server-side only).
     */
    internal open fun installClient(client: ShipeasyClient): Any? = null

    override fun toString(): String = "ShipeasyModule($name)"
}

/**
 * Module names and the descriptor each one is added with. Strings only: core
 * must never reference a module class.
 */
internal object ModuleNames {
    const val FLAGS = "flags"
    const val EXPERIMENTS = "experiments"
    const val EVENTS = "events"
    const val ERRORS = "errors"
    const val I18N = "i18n"

    /** Shared-slot key of the rules store flags and experiments share. */
    const val RULES = "rules"

    private val DESCRIPTORS = mapOf(
        FLAGS to "ai.shipeasy.flags.FlagsModule",
        EXPERIMENTS to "ai.shipeasy.experiments.ExperimentsModule",
        EVENTS to "ai.shipeasy.events.EventsModule",
        ERRORS to "ai.shipeasy.errors.ErrorsModule",
        I18N to "ai.shipeasy.i18n.I18nModule",
    )

    fun descriptor(module: String): String = DESCRIPTORS[module] ?: module
}

/**
 * Warn-once bookkeeping for calls into a module that is not configured: one
 * warning per (module, API) per engine or client — a read runs on every request.
 */
internal class MissingModuleWarnings(private val configureCall: String) {
    private val warned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun warn(module: String, api: String) {
        if (!warned.add("$module.$api")) return
        val descriptor = ModuleNames.descriptor(module)
        Log.warn(
            "$api needs the $module module, which is not configured — add " +
                "${descriptor.substringAfterLast('.')} (import $descriptor) to " +
                "$configureCall(modules = …). Returning the default",
        )
    }

    fun error(module: String, api: String): IllegalStateException {
        val descriptor = ModuleNames.descriptor(module)
        return IllegalStateException(
            "[shipeasy] $api needs the $module module, which is not configured — add " +
                "${descriptor.substringAfterLast('.')} (import $descriptor) to " +
                "$configureCall(modules = …)",
        )
    }
}

// ---- Server-side module contracts (implemented in the module packages) ----

/** A data source the core lifecycle refreshes at init and on every poll tick. */
internal interface Refreshable {
    /** Fetch; true when new data arrived (200, not 304). Throws on HTTP failure. */
    suspend fun refresh(): Boolean
}

/**
 * The rules store flags and experiments share (`ai.shipeasy.rules`): the
 * `/sdk/flags` + `/sdk/experiments` blobs, the gate evaluator and the signed
 * request overrides. Core reaches it only through this interface.
 */
internal interface RulesHost : Refreshable {
    val flagsBlob: Map<String, Any?>?
    val experimentsBlob: Map<String, Any?>?

    /** Replace the blobs (offline snapshots, test seams). */
    fun seed(flags: Map<String, Any?>?, experiments: Map<String, Any?>?)

    /** Verify the request's override cookies and enter their scope; pass the result to [exitRequest]. */
    fun enterRequest(cookieHeader: String?, overridesHeader: String?): Any?

    fun exitRequest(previous: Any?)

    /** Coroutine context carrying the request's verified overrides across dispatcher hops. */
    fun requestContext(cookieHeader: String?, overridesHeader: String?): CoroutineContext
}

internal interface FlagsFeature {
    fun getFlagDetail(name: String, user: Map<String, Any?>): FlagDetail
    fun getFlag(name: String, user: Map<String, Any?>, default: Boolean): Boolean
    fun getConfig(name: String, default: Any?): Any?
    fun getKillswitch(name: String, switchKey: String?): Boolean
    fun overrideFlag(name: String, value: Boolean)
    fun overrideConfig(name: String, value: Any?)
    fun clearOverrides()

    /** Fill the SSR bootstrap `flags` / `configs` maps for [user]. */
    fun bootstrap(user: Map<String, Any?>, flags: MutableMap<String, Any?>, configs: MutableMap<String, Any?>)
}

internal interface ExperimentsFeature {
    fun assignUniverse(universe: String, user: Map<String, Any?>): Assignment
    fun overrideExperiment(name: String, group: String, params: Any?)
    fun clearOverrides()

    /** Fill the SSR bootstrap `experiments` / `universes` maps for [user]. */
    fun bootstrap(user: Map<String, Any?>, experiments: MutableMap<String, Any?>, universes: MutableMap<String, Any?>)
}

internal interface EventsFeature {
    fun track(userId: String, eventName: String, properties: Map<String, Any?>?)
}

internal interface ErrorsFeature {
    fun see(problem: Any?): SeeChain
}

internal interface I18nFeature {
    fun t(key: String, fallback: String?, vars: Map<String, Any?>, profile: String?): String
    fun i18nLocale(profile: String?): String
    fun i18nFormat(profile: String?): I18nFormat
    fun i18nInlineData(profile: String?): String
    fun i18nScriptTag(clientKey: String?, profile: String?, baseUrl: String?, hideUntilReady: Boolean): String
    fun i18nHeadTags(profile: String?, hideUntilReady: Boolean): String
}

// ---- Native-client module contracts ----

/** A client module that reads the shared `/sdk/evaluate` response. */
internal interface EvaluateConsumer {
    fun apply(root: Map<String, Any?>)
}

internal interface ClientFlagsFeature : EvaluateConsumer {
    fun getFlag(name: String, default: Boolean): Boolean
    fun getConfig(name: String, default: Any?): Any?
    fun getKillswitch(name: String, switchKey: String?): Boolean
}

internal interface ClientExperimentsFeature : EvaluateConsumer {
    fun assign(universe: String, logExposure: Boolean): Assignment
}

internal interface ClientEventsFeature {
    fun track(event: String, props: Map<String, Any?>)
}
