package ai.shipeasy.flags

import ai.shipeasy.ClientFlagsFeature
import ai.shipeasy.Engine
import ai.shipeasy.FlagDetail
import ai.shipeasy.FlagsFeature
import ai.shipeasy.InternalReport
import ai.shipeasy.Log
import ai.shipeasy.Reason
import ai.shipeasy.ShipeasyClient
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.rules.Eval
import ai.shipeasy.rules.RequestOverrides
import ai.shipeasy.rules.Rules
import java.util.concurrent.ConcurrentHashMap

/**
 * The flags module: feature flags (`getFlag` / `getFlagDetail`), dynamic configs
 * (`getConfig`), kill switches (`getKillswitch`) and the `overrideFlag` /
 * `overrideConfig` test helpers. On the server it fetches `/sdk/flags`; on the
 * native [ShipeasyClient] it reads the shared `/sdk/evaluate` result.
 *
 * ```kotlin
 * import ai.shipeasy.flags.FlagsModule
 *
 * configure(apiKey, modules = listOf(FlagsModule))
 * Client(user).getFlag("new_checkout")
 * ```
 */
object FlagsModule : ShipeasyModule("flags") {
    override fun install(engine: Engine): Any = ServerFlags(engine, Rules.of(engine))

    override fun installClient(client: ShipeasyClient): Any = ClientFlags(client)
}

/** Server-side flags: local evaluation against the shared rules store. */
internal class ServerFlags(private val engine: Engine, private val rules: Rules) : FlagsFeature {
    // Local overrides (Statsig-style). Thread-safe to match the volatile-blob
    // model: an override, if present, wins over the fetched blob in the getters.
    // configOverrides uses a box so a null override value is honoured.
    private val flagOverrides = ConcurrentHashMap<String, Boolean>()
    private val configOverrides = ConcurrentHashMap<String, NullableBox>()

    override fun overrideFlag(name: String, value: Boolean) { flagOverrides[name] = value }

    override fun overrideConfig(name: String, value: Any?) { configOverrides[name] = NullableBox(value) }

    override fun clearOverrides() {
        flagOverrides.clear()
        configOverrides.clear()
    }

    /**
     * Evaluate a gate and report WHY. The reason is computed entirely at this
     * boundary — the canonical eval ([Eval.evalGate]) is untouched. A local
     * override short-circuits BEFORE telemetry; otherwise exactly one "gate"
     * beacon is emitted.
     */
    @Suppress("UNCHECKED_CAST")
    override fun getFlagDetail(name: String, user: Map<String, Any?>): FlagDetail = runCatching {
        // 1. Local override wins and skips telemetry.
        flagOverrides[name]?.let { return@runCatching FlagDetail(it, Reason.OVERRIDE) }
        // 1b. Signed DevTools cookie override for this request (same reason, same
        //     telemetry skip as the programmatic path; lower precedence).
        RequestOverrides.current()?.gates?.get(name)?.let { return@runCatching FlagDetail(it, Reason.OVERRIDE) }
        // Single telemetry emit for every non-override path (steps 2–5).
        engine.telemetry.emit("gate", name)
        // 2. No rules blob loaded yet.
        val gates = rules.flagsBlob?.get("gates") as? Map<String, Any?>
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
        val value = Eval.evalGate(gate, engine.withAnonId(user))
        FlagDetail(value, if (value) Reason.RULE_MATCH else Reason.DEFAULT)
    }.getOrElse {
        // Runtime reads must never throw into the caller — log at error and fall
        // back to the documented "not ready" default (false). This is an internal
        // ("on our end") failure, so also self-report it to Shipeasy's own project.
        Log.error("getFlagDetail('$name') threw, returning safe default: ${it.message}")
        InternalReport.report("flags.getFlagDetail", it)
        FlagDetail(false, Reason.CLIENT_NOT_READY)
    }

    override fun getFlag(name: String, user: Map<String, Any?>, default: Boolean): Boolean = runCatching {
        val d = getFlagDetail(name, user)
        if (d.reason == Reason.CLIENT_NOT_READY || d.reason == Reason.FLAG_NOT_FOUND) default
        else d.value
    }.getOrElse {
        Log.error("getFlag('$name') threw, returning default: ${it.message}")
        InternalReport.report("flags.getFlag", it)
        default
    }

    @Suppress("UNCHECKED_CAST")
    override fun getConfig(name: String, default: Any?): Any? = runCatching {
        configOverrides[name]?.let { return@runCatching it.value }
        RequestOverrides.current()?.configs?.let { if (it.containsKey(name)) return@runCatching it[name] }
        engine.telemetry.emit("config", name)
        val configs = rules.flagsBlob?.get("configs") as? Map<String, Any?> ?: return@runCatching default
        val entry = configs[name] as? Map<String, Any?> ?: return@runCatching default
        entry["value"]
    }.getOrElse {
        Log.error("getConfig('$name') threw, returning default: ${it.message}")
        InternalReport.report("flags.getConfig", it)
        default
    }

    @Suppress("UNCHECKED_CAST")
    override fun getKillswitch(name: String, switchKey: String?): Boolean = runCatching {
        // Signed DevTools cookie: gates{} covers kill switches too; whole-switch
        // reads only (named sub-switches are left alone). Skips telemetry like an override.
        if (switchKey == null) RequestOverrides.current()?.gates?.get(name)?.let { return@runCatching it }
        engine.telemetry.emit("ks", name)
        val ks = (rules.flagsBlob?.get("killswitches") as? Map<String, Any?>)?.get(name) as? Map<String, Any?>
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

    @Suppress("UNCHECKED_CAST")
    override fun bootstrap(user: Map<String, Any?>, flags: MutableMap<String, Any?>, configs: MutableMap<String, Any?>) {
        val blob = rules.flagsBlob
        (blob?.get("gates") as? Map<String, Any?>)?.forEach { (name, gate) ->
            flags[name] = flagOverrides[name] ?: Eval.evalGate(gate as Map<String, Any?>, user)
        }
        (blob?.get("configs") as? Map<String, Any?>)?.forEach { (name, entry) ->
            configs[name] =
                if (configOverrides.containsKey(name)) configOverrides[name]?.value
                else (entry as? Map<String, Any?>)?.get("value")
        }
    }

    // Boundary mirror of Eval's private `enabled` — keeps the OFF check reading
    // the same shape (Boolean or 1/0 Number) the canonical eval reads.
    private fun boolFlag(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toInt() == 1
        else -> false
    }

    // Holds a config override value so a null override is distinguishable from
    // "no override" in a ConcurrentHashMap (which cannot store null values).
    private class NullableBox(val value: Any?)
}

/** Native-client flags: cheap lookups into the cached `/sdk/evaluate` response. */
internal class ClientFlags(private val client: ShipeasyClient) : ClientFlagsFeature {
    @Volatile private var flags: Map<String, Boolean> = emptyMap()
    @Volatile private var configs: Map<String, Any?> = emptyMap()
    @Volatile private var killswitches: Map<String, Any?> = emptyMap()

    @Suppress("UNCHECKED_CAST")
    override fun apply(root: Map<String, Any?>) {
        (root["flags"] as? Map<String, Any?>)?.let { f -> flags = f.mapValues { ShipeasyClient.truthy(it.value) } }
        (root["configs"] as? Map<String, Any?>)?.let { configs = it }
        (root["killswitches"] as? Map<String, Any?>)?.let { killswitches = it }
    }

    override fun getFlag(name: String, default: Boolean): Boolean = runCatching {
        client.telemetry.emit("gate", name)
        if (!client.ready) default else flags[name] ?: default
    }.getOrElse { Log.error("ShipeasyClient.getFlag('$name') threw: ${it.message}"); default }

    override fun getConfig(name: String, default: Any?): Any? = runCatching {
        client.telemetry.emit("config", name)
        if (!client.ready || !configs.containsKey(name)) default else configs[name]
    }.getOrElse { Log.error("ShipeasyClient.getConfig('$name') threw: ${it.message}"); default }

    override fun getKillswitch(name: String, switchKey: String?): Boolean = runCatching {
        if (!client.ready) return@runCatching false
        val entry = killswitches[name] ?: return@runCatching false
        if (switchKey != null && entry is Map<*, *>) {
            entry[switchKey]?.let { return@runCatching ShipeasyClient.truthy(it) }
        }
        if (entry is Map<*, *>) ShipeasyClient.truthy(entry["value"] ?: entry["enabled"]) else ShipeasyClient.truthy(entry)
    }.getOrElse { Log.error("ShipeasyClient.getKillswitch('$name') threw: ${it.message}"); false }
}
