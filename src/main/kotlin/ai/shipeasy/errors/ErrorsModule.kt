package ai.shipeasy.errors

import ai.shipeasy.BuiltSee
import ai.shipeasy.Engine
import ai.shipeasy.ErrorsFeature
import ai.shipeasy.Log
import ai.shipeasy.SeeChain
import ai.shipeasy.SeeContext
import ai.shipeasy.SeeLimiter
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.VERSION
import ai.shipeasy.Wire
import ai.shipeasy.buildSeeEvent

/**
 * The errors module: `see()` / `seeViolation()` structured error reporting to
 * `/collect` (spam-limited, private attributes stripped from extras, carrying
 * the request's correlation id). Fetches nothing. Server-side only.
 *
 * ```kotlin
 * import ai.shipeasy.errors.ErrorsModule
 *
 * configure(apiKey, modules = listOf(ErrorsModule))
 * see(e).causesThe("checkout").to("use the backup processor")
 * ```
 */
object ErrorsModule : ShipeasyModule("errors") {
    override fun install(engine: Engine): Any = ServerErrors(engine)
}

internal class ServerErrors(private val engine: Engine) : ErrorsFeature {
    // Per-process spam guard: repeated reports of the same issue within a 30s
    // window collapse to a single send, with a hard per-process cap.
    private val limiter = SeeLimiter()

    override fun see(problem: Any?): SeeChain = SeeChain(problem, ::dispatch)

    // Build the wire event and fire-and-forget POST it to /collect. No-op when
    // offline (localMode or the network switch off). Never raises into caller code.
    private fun dispatch(built: BuiltSee) {
        if (engine.offline) return
        runCatching {
            val ev = buildSeeEvent(
                built.problem,
                built.subject,
                built.outcome,
                engine.stripPrivate(built.extras),
                side = "server",
                sdkVersion = VERSION,
                env = engine.env,
                correlationId = SeeContext.correlationId(),
            )
            if (!limiter.shouldSend(ev)) return
            engine.seeSender(Wire.collectBody(ev))
        }.onFailure { Log.error("see() send failed: ${it.message}") }
    }
}
