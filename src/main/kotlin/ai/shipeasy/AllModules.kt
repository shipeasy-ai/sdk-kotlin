package ai.shipeasy

import ai.shipeasy.errors.ErrorsModule
import ai.shipeasy.events.EventsModule
import ai.shipeasy.experiments.ExperimentsModule
import ai.shipeasy.flags.FlagsModule
import ai.shipeasy.i18n.I18nModule

/**
 * The full barrel: every module, for the calls that take no `modules` list
 * (`configure(apiKey)`, `configureForTesting()`, `configureClient(clientKey)`,
 * the public `Engine` constructors). The ONLY core class that names a module.
 *
 * Why a static list and not reflection / ServiceLoader: the JVM loads a class
 * when code that names it first runs, and R8 shrinks by reachable method. Only
 * the no-`modules` entry points call [list], so an app that calls the
 * `modules =` overloads never runs it — the JVM never loads the unlisted
 * modules, and R8 removes the barrel overloads with this list and every module
 * they alone reached. A reflective lookup would need keep rules that pin every
 * module in every shrunk app (or would silently lose modules without them).
 * `ModuleIsolationTest` asserts no other core class references a module.
 */
internal object AllModules {
    fun list(): List<ShipeasyModule> =
        listOf(FlagsModule, ExperimentsModule, EventsModule, ErrorsModule, I18nModule)
}
