package ai.shipeasy.rules

import ai.shipeasy.Engine
import ai.shipeasy.ModuleNames
import ai.shipeasy.RulesHost
import ai.shipeasy.WireResponse
import ai.shipeasy.Wire
import kotlin.coroutines.CoroutineContext

/**
 * The rules store the flags and experiments modules share: the `/sdk/flags`
 * blob (gates, configs, kill switches — and the targeting / holdout gates
 * experiments evaluate) and the `/sdk/experiments` blob, kept fresh by the
 * core lifecycle. Internal, never a module of its own: whichever of flags /
 * experiments is configured creates it ([of]); listing both shares one fetch.
 *
 * Fetch plan: `/sdk/flags` always (both modules read it), `/sdk/experiments`
 * only when the experiments module is configured.
 */
internal class Rules private constructor(private val engine: Engine) : RulesHost {
    @Volatile override var flagsBlob: Map<String, Any?>? = null
        private set

    @Volatile override var experimentsBlob: Map<String, Any?>? = null
        private set

    @Volatile private var flagsEtag: String? = null
    @Volatile private var expsEtag: String? = null

    /** Set by the experiments module: also fetch `/sdk/experiments`. */
    @Volatile var wantExperiments: Boolean = false

    override suspend fun refresh(): Boolean {
        var changed = false
        val flagsRes = engine.httpGetter("/sdk/flags", flagsEtag)
        flagsRes.header("X-Poll-Interval")?.toIntOrNull()?.let { engine.pollIntervalSec = it }
        if (apply(flagsRes, "/sdk/flags", { flagsEtag = it }) { flagsBlob = it }) changed = true
        if (wantExperiments) {
            val expsRes = engine.httpGetter("/sdk/experiments", expsEtag)
            if (apply(expsRes, "/sdk/experiments", { expsEtag = it }) { experimentsBlob = it }) changed = true
        }
        return changed
    }

    private inline fun apply(
        res: WireResponse,
        path: String,
        setEtag: (String) -> Unit,
        setBlob: (Map<String, Any?>?) -> Unit,
    ): Boolean = when (res.status) {
        200 -> {
            res.header("ETag")?.let(setEtag)
            setBlob(Wire.decodeObject(String(res.body)))
            true
        }
        304 -> false
        else -> error("$path: ${res.status}")
    }

    override fun seed(flags: Map<String, Any?>?, experiments: Map<String, Any?>?) {
        flagsBlob = flags
        experimentsBlob = experiments
    }

    /**
     * Verify a raw `se_ov` cookie value against the project override key served
     * with the flags (`overrideKey` / `overrideKeyId` at the top level of
     * `/sdk/flags`). Null — overrides disabled, fail closed — when the platform
     * served no key, or the cookie is invalid/expired.
     */
    fun verifyOverrideCookie(rawCookie: String): OverrideMap? {
        val blob = flagsBlob ?: return null
        val key = blob["overrideKey"] as? String ?: return null
        val keyId = blob["overrideKeyId"] as? String ?: return null
        if (key.isEmpty() || keyId.isEmpty()) return null
        return OverrideCookie.verify(rawCookie, key, keyId)
    }

    override fun enterRequest(cookieHeader: String?, overridesHeader: String?): Any? =
        RequestOverrides.enter(RequestOverrides.verified(cookieHeader, overridesHeader, engine))

    override fun exitRequest(previous: Any?) = RequestOverrides.restore(previous as OverrideMap?)

    override fun requestContext(cookieHeader: String?, overridesHeader: String?): CoroutineContext =
        RequestOverrides.element(RequestOverrides.verified(cookieHeader, overridesHeader, engine))

    companion object {
        /** The engine's rules store, created (and registered for refresh) on first use. */
        fun of(engine: Engine): Rules =
            engine.shared.getOrPut(ModuleNames.RULES) {
                Rules(engine).also { engine.refreshables.add(it) }
            } as Rules
    }
}
