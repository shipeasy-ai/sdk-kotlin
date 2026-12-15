package ai.shipeasy.isolation

import ai.shipeasy.Client
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.bootstrapScriptTag
import ai.shipeasy.clearOverrides
import ai.shipeasy.configure
import ai.shipeasy.devtoolsScriptTag
import ai.shipeasy.errors.ErrorsModule
import ai.shipeasy.events.EventsModule
import ai.shipeasy.experiments.ExperimentsModule
import ai.shipeasy.flags.FlagsModule
import ai.shipeasy.i18n.I18nModule
import ai.shipeasy.i18nHeadTags
import ai.shipeasy.i18nInlineData
import ai.shipeasy.i18nLocale
import ai.shipeasy.i18nScriptTag
import ai.shipeasy.installClientForTests
import ai.shipeasy.onChange
import ai.shipeasy.see
import ai.shipeasy.seeViolation
import ai.shipeasy.t
import ai.shipeasy.withRequestOverrides
import kotlinx.coroutines.runBlocking

// Scenarios ModuleIsolationTest runs inside a fresh class loader. One class per
// module, each naming ONLY its own module descriptor: a shared `when` over every
// descriptor would make the bytecode verifier load them all.

/** Configure core + [modules], then call EVERY public read — configured or not. */
internal fun exerciseServer(modules: List<ShipeasyModule>) {
    configure(
        apiKey = "srv_key",
        modules = modules,
        isNetworkEnabled = false,
        disableInternalErrorReporting = true,
        clientKey = "pk",
        projectId = "proj_1",
    )
    val c = Client(mapOf("user_id" to "u1", "plan" to "pro"))
    c.getFlag("f")
    c.getFlagDetail("f")
    c.getConfig("c", "d")
    c.getKillswitch("k")
    c.getKillswitch("k", "sub")
    c.universe("u").assign().get("price", 9)
    c.track("purchase", mapOf("total" to 1))
    see(RuntimeException("boom")).causesThe("checkout").to("retry")
    seeViolation("odd_state").to("skip")
    t("greeting", "Hello {{name}}", mapOf("name" to "Ann"))
    i18nLocale()
    i18nInlineData()
    i18nHeadTags()
    i18nScriptTag()
    bootstrapScriptTag(mapOf("user_id" to "u1"))
    devtoolsScriptTag()
    clearOverrides()
    onChange { }()
    withRequestOverrides("se_ov=abc.def; se_ov_dev=e30") { c.getFlag("f") }
}

/** Build the native client with [modules] and call every client read. */
internal fun exerciseClient(modules: List<ShipeasyModule>) {
    val client = installClientForTests(modules, transport = { _, _ ->
        200 to """{"flags":{"f":true},"configs":{},"experiments":{},"killswitches":{},"universes":{}}""".toByteArray()
    })
    runBlocking { client.identify(emptyMap()) }
    client.getFlag("f")
    client.getConfig("c")
    client.getKillswitch("k")
    client.universe("u").assign().get("p", 1)
    client.track("e")
}

class CoreOnlyScenario : Runnable { override fun run() = exerciseServer(emptyList()) }
class FlagsScenario : Runnable { override fun run() = exerciseServer(listOf(FlagsModule)) }
class ExperimentsScenario : Runnable { override fun run() = exerciseServer(listOf(ExperimentsModule)) }
class EventsScenario : Runnable { override fun run() = exerciseServer(listOf(EventsModule)) }
class ErrorsScenario : Runnable { override fun run() = exerciseServer(listOf(ErrorsModule)) }
class I18nScenario : Runnable { override fun run() = exerciseServer(listOf(I18nModule)) }

/** The barrel: `configure(apiKey)` with no modules list starts every module. */
class BarrelScenario : Runnable {
    override fun run() {
        configure(apiKey = "srv_key", isNetworkEnabled = false, disableInternalErrorReporting = true)
        Client(mapOf("user_id" to "u1")).getFlag("f")
    }
}

class ClientCoreOnlyScenario : Runnable { override fun run() = exerciseClient(emptyList()) }
class ClientFlagsScenario : Runnable { override fun run() = exerciseClient(listOf(FlagsModule)) }
class ClientExperimentsScenario : Runnable { override fun run() = exerciseClient(listOf(ExperimentsModule)) }
class ClientEventsScenario : Runnable { override fun run() = exerciseClient(listOf(EventsModule)) }
