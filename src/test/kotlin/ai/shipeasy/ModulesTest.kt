package ai.shipeasy

import ai.shipeasy.errors.ErrorsModule
import ai.shipeasy.events.EventsModule
import ai.shipeasy.experiments.ExperimentsModule
import ai.shipeasy.flags.FlagsModule
import ai.shipeasy.i18n.I18nModule
import kotlinx.coroutines.runBlocking
import java.util.Collections
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The module contract: the module list in the one configure call decides what
 * starts, fetches and answers; a missing module never throws from a read (one
 * warning per module + API, then the not-ready default); test helpers throw; and
 * every call without a `modules` list keeps starting everything.
 */
class ModulesTest {
    private val logger = Logger.getLogger("shipeasy")
    private val records: MutableList<LogRecord> = Collections.synchronizedList(mutableListOf())
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { records.add(record) }
        override fun flush() {}
        override fun close() {}
    }

    @BeforeTest
    fun setup() {
        resetConfigureForTests()
        resetClientForTests()
        setDefaultClient(null)
        logger.addHandler(handler)
    }

    @AfterTest
    fun teardown() {
        logger.removeHandler(handler)
        resetConfigureForTests()
        resetClientForTests()
        setDefaultClient(null)
        Log.setLevel(LogLevel.WARN)
    }

    private fun warningsMentioning(text: String): List<String> =
        synchronized(records) { records.filter { it.level == Level.WARNING && it.message.contains(text) }.map { it.message } }

    // ---- default = every module ----

    @Test
    fun callsWithoutAModulesListStartEveryModule() {
        val all = setOf("flags", "experiments", "events", "errors", "i18n")
        assertEquals(all, configure(apiKey = "", isNetworkEnabled = false).moduleNames)
        assertEquals(all, configureForTesting().moduleNames)
        assertEquals(all, configureForOffline(snapshot = mapOf("flags" to emptyMap<String, Any?>())).moduleNames)
        assertEquals(all, Engine("k", isNetworkEnabled = false).moduleNames)
        assertEquals(all, Engine.forTesting().moduleNames)
        assertEquals(all, Engine.fromSnapshot(emptyMap(), emptyMap()).moduleNames)
        // The client has no errors / i18n part; the barrel starts the three it has.
        assertEquals(setOf("flags", "experiments", "events"), configureClient("pk", isNetworkEnabled = false).moduleNames)
    }

    @Test
    fun modulesListStartsOnlyThoseInOrderAndDeduped() {
        val engine = configure(apiKey = "", modules = listOf(ErrorsModule, FlagsModule, ErrorsModule), isNetworkEnabled = false)
        assertEquals(listOf("errors", "flags"), engine.moduleNames.toList())
        resetConfigureForTests()
        assertEquals(emptySet(), configure(apiKey = "", modules = emptyList(), isNetworkEnabled = false).moduleNames)
    }

    // ---- missing module: default + one warning, never a throw ----

    @Test
    fun missingFlagsModuleReturnsDefaultsAndWarnsOncePerApi() {
        configureForTesting(modules = listOf(ErrorsModule))
        val c = Client(mapOf("user_id" to "u1"))

        assertTrue(c.getFlag("f", default = true))
        assertFalse(c.getFlag("f"))
        assertEquals(FlagDetail(false, Reason.CLIENT_NOT_READY), c.getFlagDetail("f"))
        assertEquals("dflt", c.getConfig("c", default = "dflt"))
        assertNull(c.getConfig("c"))
        assertFalse(c.getKillswitch("k"))
        assertFalse(c.getKillswitch("k", "sub"))

        // Exactly one warning per API, naming the module to add.
        val flagWarnings = warningsMentioning("getFlag()")
        assertEquals(1, flagWarnings.size, "getFlag warned ${flagWarnings.size}x")
        assertTrue(flagWarnings.single().contains("FlagsModule"))
        assertTrue(flagWarnings.single().contains("ai.shipeasy.flags.FlagsModule"))
        assertEquals(1, warningsMentioning("getConfig()").size)
        assertEquals(1, warningsMentioning("getKillswitch()").size)
        assertEquals(1, warningsMentioning("getFlagDetail()").size)
    }

    @Test
    fun missingExperimentsEventsI18nErrorsModulesReturnTheirDefaults() {
        val engine = configureForTesting(modules = listOf(FlagsModule))
        val sent = mutableListOf<ByteArray>()
        engine.eventSender = { sent.add(it) }
        engine.seeSender = { sent.add(it) }
        val c = Client(mapOf("user_id" to "u1"))

        val a = c.universe("checkout").assign()
        assertFalse(a.enrolled)
        assertNull(a.group)
        assertEquals(9, a.get("price", 9))

        c.track("purchase", mapOf("total" to 1))
        see(RuntimeException("boom")).causesThe("checkout").to("retry")
        seeViolation("odd_state").to("skip")
        assertTrue(sent.isEmpty(), "nothing is sent without the events / errors modules")

        assertEquals("Fallback", t("greeting", "Fallback"))
        assertEquals("greeting", t("greeting"))
        assertEquals("en", i18nLocale())
        assertEquals("", i18nScriptTag(clientKey = "pk"))
        assertEquals("", i18nInlineData())
        assertEquals("", i18nHeadTags())

        assertEquals(1, warningsMentioning("ExperimentsModule").size)
        assertEquals(1, warningsMentioning("EventsModule").size)
        assertEquals(1, warningsMentioning("needs the errors module").filter { it.startsWith("see()") }.size)
        assertEquals(1, warningsMentioning("t() needs the i18n module").size)
    }

    @Test
    fun configuredModulesStillAnswer() {
        configureForTesting(
            modules = listOf(FlagsModule, ExperimentsModule),
            flags = mapOf("new_checkout" to true),
            configs = mapOf("copy" to "Pay now"),
            experiments = mapOf("price_test" to ("treatment" to mapOf("price" to 12))),
        )
        val c = Client(mapOf("user_id" to "u1"))
        assertTrue(c.getFlag("new_checkout"))
        assertEquals("Pay now", c.getConfig("copy"))
        assertTrue(warningsMentioning("needs the").isEmpty())
    }

    @Test
    fun bootstrapCarriesOnlyConfiguredModules() {
        configureForOffline(
            modules = listOf(FlagsModule),
            snapshot = mapOf(
                "flags" to mapOf("gates" to mapOf("g" to mapOf("enabled" to true, "rolloutPct" to 10000))),
                "experiments" to mapOf(
                    "universes" to mapOf("u" to emptyMap<String, Any?>()),
                    "experiments" to mapOf("e" to mapOf("universe" to "u", "status" to "running")),
                ),
            ),
        )
        val payload = currentEngine()!!.evaluate(mapOf("user_id" to "u1"))
        assertEquals(mapOf("g" to true), payload["flags"])
        assertEquals(emptyMap<String, Any?>(), payload["experiments"])
        assertEquals(emptyMap<String, Any?>(), payload["universes"])
    }

    // ---- test helpers fail loudly ----

    @Test
    fun overrideHelpersThrowWithoutTheirModule() {
        configureForTesting(modules = listOf(EventsModule))
        val e1 = assertFailsWith<IllegalStateException> { overrideFlag("f", true) }
        assertTrue(e1.message!!.contains("FlagsModule"))
        assertFailsWith<IllegalStateException> { overrideConfig("c", 1) }
        val e2 = assertFailsWith<IllegalStateException> { overrideExperiment("e", "treatment", null) }
        assertTrue(e2.message!!.contains("ExperimentsModule"))
        clearOverrides() // no module needed: clears whatever is configured
        // Seeding through configureForTesting is the same helper.
        assertFailsWith<IllegalStateException> {
            configureForTesting(modules = listOf(EventsModule), flags = mapOf("f" to true))
        }
        assertFailsWith<IllegalStateException> {
            configureForTesting(modules = listOf(FlagsModule), experiments = mapOf("e" to ("t" to null)))
        }
    }

    @Test
    fun overrideHelpersWorkWithTheirModule() {
        configureForTesting(modules = listOf(FlagsModule))
        overrideFlag("f", true)
        assertTrue(Client(mapOf("user_id" to "u")).getFlag("f"))
        clearOverrides()
        assertFalse(Client(mapOf("user_id" to "u")).getFlag("f"))
    }

    // ---- only configured modules fetch ----

    private fun recordingEngine(modules: List<ShipeasyModule>): Pair<Engine, MutableList<String>> {
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val engine = Engine(
            modules,
            apiKey = "srv_key",
            isNetworkEnabled = true,
            disableTelemetry = true,
            disableInternalErrorReporting = true,
        )
        engine.httpGetter = { path, _ -> paths.add(path); WireResponse(200, "{}".toByteArray()) { null } }
        return engine to paths
    }

    @Test
    fun onlyConfiguredModulesFetch() = runBlocking {
        val cases = listOf(
            listOf(FlagsModule) to listOf("/sdk/flags"),
            listOf(ExperimentsModule) to listOf("/sdk/flags", "/sdk/experiments"),
            listOf(FlagsModule, ExperimentsModule) to listOf("/sdk/flags", "/sdk/experiments"),
            listOf(ErrorsModule, EventsModule, I18nModule) to emptyList(),
            emptyList<ShipeasyModule>() to emptyList(),
        )
        for ((modules, expected) in cases) {
            val (engine, paths) = recordingEngine(modules)
            engine.use { it.initOnce() }
            assertEquals(expected, paths.toList(), "fetch plan for ${modules.map { it.name }}")
        }
    }

    @Test
    fun noPollWithoutAFetchingModule() = runBlocking {
        val (engine, paths) = recordingEngine(listOf(ErrorsModule))
        engine.use {
            it.init()
            assertTrue(it.refreshables.isEmpty())
            assertTrue(it.initialized)
        }
        assertTrue(paths.isEmpty())
    }

    // ---- native client: flags + experiments share one /sdk/evaluate ----

    private fun recordingClient(modules: List<ShipeasyModule>): Pair<ShipeasyClient, MutableList<String>> {
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val client = ShipeasyClient(
            clientKey = "pk",
            modules = modules,
            isNetworkEnabled = true,
            disableTelemetry = true,
            transport = { path, _ ->
                paths.add(path)
                200 to """{"flags":{"f":true},"configs":{},"experiments":{},"killswitches":{}}""".toByteArray()
            },
        )
        return client to paths
    }

    @Test
    fun clientFetchesEvaluateOnlyForFlagsOrExperiments() = runBlocking {
        val cases = listOf(
            listOf(FlagsModule) to 1,
            listOf(ExperimentsModule) to 1,
            listOf(FlagsModule, ExperimentsModule) to 1,
            listOf(EventsModule) to 0,
            emptyList<ShipeasyModule>() to 0,
        )
        for ((modules, expected) in cases) {
            val (client, paths) = recordingClient(modules)
            client.identify(emptyMap())
            assertEquals(expected, paths.count { it.startsWith("/sdk/evaluate") }, "evaluate calls for ${modules.map { it.name }}")
        }
    }

    @Test
    fun clientMissingModulesReturnDefaults() = runBlocking {
        val (client, _) = recordingClient(listOf(ExperimentsModule))
        client.identify(emptyMap())
        assertTrue(client.getFlag("f", default = true)) // served as the default: no flags module
        assertFalse(client.getFlag("f"))
        assertEquals("d", client.getConfig("c", "d"))
        assertFalse(client.getKillswitch("k"))
        client.track("e") // no events module: nothing, no throw
        assertEquals(1, warningsMentioning("getFlag() needs the flags module").size)
        assertEquals(1, warningsMentioning("track() needs the events module").size)

        val (flagsOnly, _) = recordingClient(listOf(FlagsModule))
        flagsOnly.identify(emptyMap())
        assertTrue(flagsOnly.getFlag("f"))
        assertFalse(flagsOnly.universe("u").assign().enrolled)
    }

    @Test
    fun clientIgnoresServerOnlyModules() {
        val (client, _) = recordingClient(listOf(ErrorsModule, I18nModule, FlagsModule))
        assertEquals(setOf("flags"), client.moduleNames)
    }
}
