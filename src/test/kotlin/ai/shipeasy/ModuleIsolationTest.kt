package ai.shipeasy

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Isolation is tested, not assumed (sdk-design hard rule 8). Two checks over the
 * compiled classes:
 *
 * 1. **Static** — scan every class file's bytes for references to a module
 *    package. Core (`ai.shipeasy`) names no module except in [AllModules] (the
 *    barrel list) and the i18n-owned public types kept at their historic
 *    `ai.shipeasy` names; a module names no other module, only the shared
 *    `ai.shipeasy.rules` (flags and experiments).
 * 2. **Runtime** — in a fresh child-only class loader, configure core plus ONE
 *    module, call every public read (configured or not), and assert the JVM
 *    loaded no class of any other module.
 */
class ModuleIsolationTest {
    private val modulePackages = listOf("flags", "experiments", "events", "errors", "i18n", "rules")

    private fun mainClassesDir(): File = File(Engine::class.java.protectionDomain.codeSource.location.toURI())

    // ---- 1. static package dependencies ----

    @Test
    fun coreAndModulesReferenceOnlyWhatTheyMay() {
        val root = mainClassesDir()
        val base = File(root, "ai/shipeasy")
        assertTrue(base.isDirectory, "compiled classes not found at $base")
        val violations = mutableListOf<String>()
        base.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
            val rel = f.relativeTo(base).invariantSeparatorsPath
            val owner = rel.substringBefore('/', missingDelimiterValue = "")
            val simple = rel.substringAfterLast('/')
            val allowed: Set<String> = when {
                owner == "" && simple.startsWith("AllModules") -> modulePackages.toSet()
                owner == "" && simple.startsWith("I18n") -> setOf("i18n") // I18nFormat & co. are i18n-owned
                owner == "" -> emptySet()
                owner == "flags" || owner == "experiments" -> setOf(owner, "rules")
                else -> setOf(owner)
            }
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            for (pkg in modulePackages) {
                if (pkg in allowed) continue
                if (text.contains("ai/shipeasy/$pkg/")) violations += "$rel references ai.shipeasy.$pkg"
            }
        }
        if (violations.isNotEmpty()) fail("module isolation violated:\n" + violations.joinToString("\n"))
    }

    // ---- 2. runtime class loading ----

    /** A child-only loader (parent = the JDK platform loader) that records every class it defines. */
    private class RecordingLoader(urls: Array<URL>) : URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
        // Concurrent, not synchronizedSet: the SDK's background threads still load classes while the test iterates it.
        val defined: MutableSet<String> = ConcurrentHashMap.newKeySet()
        override fun findClass(name: String): Class<*> {
            val c = super.findClass(name)
            defined.add(name)
            return c
        }
    }

    private fun isolatedLoader(): RecordingLoader {
        val urls = System.getProperty("java.class.path").split(File.pathSeparator)
            .filter { it.isNotEmpty() }
            .map { File(it).toURI().toURL() }
        return RecordingLoader(urls.toTypedArray())
    }

    /** Run [scenario] in a fresh loader; return the SDK classes it loaded. */
    private fun loadedBy(scenario: String): Set<String> {
        val loader = isolatedLoader()
        loader.use {
            val r = it.loadClass("ai.shipeasy.isolation.$scenario").getDeclaredConstructor().newInstance() as Runnable
            r.run()
            return it.defined.filter { n -> n.startsWith("ai.shipeasy.") }.toSet()
        }
    }

    private fun assertOnly(scenario: String, own: Set<String>) {
        val loaded = loadedBy(scenario)
        val allowed = own + if (own.any { it == "flags" || it == "experiments" }) setOf("rules") else emptySet()
        val leaks = loaded.filter { name ->
            val pkg = name.removePrefix("ai.shipeasy.").substringBefore('.', missingDelimiterValue = "")
            pkg in modulePackages && pkg !in allowed
        }
        assertTrue(leaks.isEmpty(), "$scenario loaded other modules' classes: $leaks")
        // The shared evaluator's hash is rules code kept at its public name.
        if ("rules" !in allowed) {
            assertTrue("ai.shipeasy.Murmur3" !in loaded, "$scenario loaded Murmur3 (rules)")
        }
        // The barrel list is never touched by a modular configure.
        assertTrue(loaded.none { it.startsWith("ai.shipeasy.AllModules") }, "$scenario loaded AllModules")
        for (m in own) {
            assertTrue(loaded.any { it.startsWith("ai.shipeasy.$m.") }, "$scenario never loaded its own module $m")
        }
    }

    @Test fun coreOnlyLoadsNoModule() = assertOnly("CoreOnlyScenario", emptySet())
    @Test fun flagsOnlyLoadsFlags() = assertOnly("FlagsScenario", setOf("flags"))
    @Test fun experimentsOnlyLoadsExperiments() = assertOnly("ExperimentsScenario", setOf("experiments"))
    @Test fun eventsOnlyLoadsEvents() = assertOnly("EventsScenario", setOf("events"))
    @Test fun errorsOnlyLoadsErrors() = assertOnly("ErrorsScenario", setOf("errors"))
    @Test fun i18nOnlyLoadsI18n() = assertOnly("I18nScenario", setOf("i18n"))

    @Test fun clientCoreOnlyLoadsNoModule() = assertOnly("ClientCoreOnlyScenario", emptySet())
    @Test fun clientFlagsOnlyLoadsFlags() = assertOnly("ClientFlagsScenario", setOf("flags"))
    @Test fun clientExperimentsOnlyLoadsExperiments() = assertOnly("ClientExperimentsScenario", setOf("experiments"))
    @Test fun clientEventsOnlyLoadsEvents() = assertOnly("ClientEventsScenario", setOf("events"))

    @Test
    fun barrelLoadsEveryModule() {
        // Sanity check of the method: the no-`modules` configure does load them all.
        val loaded = loadedBy("BarrelScenario")
        for (m in listOf("flags", "experiments", "events", "errors", "i18n")) {
            assertTrue(loaded.any { it.startsWith("ai.shipeasy.$m.") }, "barrel did not load $m")
        }
    }
}
