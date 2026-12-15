package ai.shipeasy.experiments

import ai.shipeasy.Assignment
import ai.shipeasy.ClientExperimentsFeature
import ai.shipeasy.Engine
import ai.shipeasy.ExperimentResult
import ai.shipeasy.ExperimentsFeature
import ai.shipeasy.InternalReport
import ai.shipeasy.Log
import ai.shipeasy.ShipeasyClient
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.Wire
import ai.shipeasy.rules.Eval
import ai.shipeasy.rules.ExpStanding
import ai.shipeasy.rules.RequestOverrides
import ai.shipeasy.rules.Rules
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The experiments module: universe assignment (`universe(name).assign()`),
 * on-read exposures, sticky bucketing and the `overrideExperiment` test helper.
 * On the server it fetches `/sdk/experiments` plus `/sdk/flags` (targeting and
 * holdout gates are evaluated with the same internal evaluator flags uses) —
 * but it never loads the flags module: `getFlag` still needs `FlagsModule`. On
 * the native [ShipeasyClient] it reads the shared `/sdk/evaluate` result.
 *
 * ```kotlin
 * import ai.shipeasy.experiments.ExperimentsModule
 *
 * configure(apiKey, modules = listOf(ExperimentsModule))
 * Client(user).universe("checkout").assign().get("price", 9)
 * ```
 */
object ExperimentsModule : ShipeasyModule("experiments") {
    override fun install(engine: Engine): Any =
        ServerExperiments(engine, Rules.of(engine).also { it.wantExperiments = true })

    override fun installClient(client: ShipeasyClient): Any = ClientExperiments(client)
}

/** Server-side experiments: local classification against the shared rules store. */
internal class ServerExperiments(private val engine: Engine, private val rules: Rules) : ExperimentsFeature {
    private val experimentOverrides = ConcurrentHashMap<String, ExperimentResult>()

    // Bounded per-process exposure dedup (`uid:exp:group`) so auto-exposure from
    // repeated assign() calls doesn't spam /collect. Cleared past a soft cap.
    private val exposureSeen = ConcurrentHashMap.newKeySet<String>()

    override fun overrideExperiment(name: String, group: String, params: Any?) {
        experimentOverrides[name] = ExperimentResult(true, group, params)
    }

    override fun clearOverrides() = experimentOverrides.clear()

    /**
     * Evaluate one experiment by name for [user] — override → full classify
     * pipeline (targeting → universe holdout → holdout gate → sticky → allocation
     * → group), merging the universe defaults under the assigned variant (§B2).
     */
    @Suppress("UNCHECKED_CAST")
    private fun evalExperiment(name: String, exp: Map<String, Any?>?, user: Map<String, Any?>): ExpStanding {
        val expsBlob = rules.experimentsBlob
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
        return Eval.classifyExperiment(exp, rules.flagsBlob, expsBlob, user, name, engine.stickyStore)
    }

    @Suppress("UNCHECKED_CAST")
    override fun assignUniverse(universe: String, user: Map<String, Any?>): Assignment = runCatching {
        engine.telemetry.emit("experiment", universe)
        val u = engine.withAnonId(user)
        val expsBlob = rules.experimentsBlob
        val universeEntry = (expsBlob?.get("universes") as? Map<String, Any?>)?.get(universe) as? Map<String, Any?>
        val paramDefaults = Eval.paramDefaultsFromSchema(universeEntry?.get("param_schema"))
        val notEnrolled = { Assignment(null, null, paramDefaults ?: emptyMap()) }
        val exps = expsBlob ?: return@runCatching notEnrolled()

        // Candidate running experiments in this universe. Deterministic order:
        // pool-slice offset asc (slices are disjoint so ≤1 matches under pooling),
        // then name. A universe-held-out or unallocated unit falls through to the
        // defaults-only handle.
        val experimentsMap = (exps["experiments"] as? Map<String, Any?>) ?: emptyMap()
        val candidates = experimentsMap.entries
            .mapNotNull { (name, raw) -> (raw as? Map<String, Any?>)?.let { name to it } }
            .filter { (_, e) -> e["universe"] == universe && e["status"] == "running" }
            .sortedWith(
                compareBy({ (it.second["poolOffsetBp"] as? Number)?.toInt() ?: 0 }, { it.first }),
            )

        for ((name, exp) in candidates) {
            val c = evalExperiment(name, exp, u)
            if (c.state == ExpStanding.State.GROUP) {
                val group = c.group ?: "control"
                // On-read exposure (spec step 7): defer the single exposure to the
                // first param read via the callback, instead of firing it here.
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
        Log.error("universe('$universe').assign() threw, returning not-enrolled default: ${it.message}")
        InternalReport.report("flags.assignUniverse", it)
        Assignment(null, null, emptyMap())
    }

    @Suppress("UNCHECKED_CAST")
    override fun bootstrap(user: Map<String, Any?>, experiments: MutableMap<String, Any?>, universes: MutableMap<String, Any?>) {
        val exps = rules.experimentsBlob
        val universesBlob = exps?.get("universes") as? Map<String, Any?>
        (exps?.get("experiments") as? Map<String, Any?>)?.forEach { (name, expRaw) ->
            val exp = expRaw as? Map<String, Any?>
            val uniName = exp?.get("universe") as? String
            // Per-universe param defaults so the client can resolve
            // `universe(name).get()` to a default even when not enrolled anywhere.
            if (uniName != null && !universes.containsKey(uniName)) {
                val universe = universesBlob?.get(uniName) as? Map<String, Any?>
                universes[uniName] = linkedMapOf<String, Any?>(
                    "defaults" to (Eval.paramDefaultsFromSchema(universe?.get("param_schema")) ?: emptyMap<String, Any?>()),
                )
            }
            // Merged params (universe defaults ⊕ variant) come out of classify.
            val c = evalExperiment(name, exp, user)
            experiments[name] =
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
    }

    /**
     * POST a single exposure for an enrolled `(user, experiment, group)`. Deduped
     * per process (bounded set). Fire-and-forget; no-op when offline.
     */
    private fun postExposure(user: Map<String, Any?>, experiment: String, group: String) {
        if (engine.offline) return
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
            engine.eventSender(Wire.collectBody(event))
        }.onFailure { Log.error("exposure send for '$experiment' failed: ${it.message}") }
    }
}

/** Native-client experiments: assignments from the cached `/sdk/evaluate` response. */
internal class ClientExperiments(private val client: ShipeasyClient) : ClientExperimentsFeature {
    @Volatile private var experiments: Map<String, CachedExp> = emptyMap()

    // Per-universe param defaults (name → default map) from the edge, so
    // `universe(name).assign().get()` resolves to the universe default even when
    // the unit is not enrolled anywhere in the universe.
    @Volatile private var universeDefaults: Map<String, Map<String, Any?>> = emptyMap()

    // Bounded per-session exposure dedup (`uid:exp`) so repeated assign() calls
    // don't double-log an exposure. Mirrors the browser EventBuffer dedup.
    private val exposureSeen = ConcurrentHashMap.newKeySet<String>()

    @Suppress("UNCHECKED_CAST")
    override fun apply(root: Map<String, Any?>) {
        (root["experiments"] as? Map<String, Any?>)?.let { e ->
            experiments = e.mapNotNull { (name, raw) ->
                val m = raw as? Map<String, Any?> ?: return@mapNotNull null
                name to CachedExp(
                    inExperiment = ShipeasyClient.truthy(m["inExperiment"]),
                    group = m["group"]?.toString() ?: "control",
                    params = m["params"] as? Map<String, Any?>,
                    universe = m["universe"] as? String,
                )
            }.toMap()
        }
        (root["universes"] as? Map<String, Any?>)?.let { u ->
            universeDefaults = u.mapNotNull { (name, raw) ->
                val m = raw as? Map<String, Any?> ?: return@mapNotNull null
                val defaults = (m["defaults"] as? Map<String, Any?>) ?: emptyMap<String, Any?>()
                name to defaults
            }.toMap()
        }
    }

    override fun assign(universe: String, logExposure: Boolean): Assignment = runCatching {
        client.telemetry.emit("experiment", universe)
        val defaults = universeDefaults[universe] ?: emptyMap()
        if (!client.ready) return@runCatching Assignment(null, null, defaults)
        for ((expName, entry) in experiments) {
            if (entry.universe != universe || !entry.inExperiment) continue
            if (logExposure) emitExposure(expName, entry.group)
            // Params are already merged (universe defaults ⊕ variant) by the edge.
            return@runCatching Assignment(expName, entry.group, entry.params ?: defaults)
        }
        Assignment(null, null, defaults)
    }.getOrElse {
        Log.error("ShipeasyClient.universe('$universe').assign() threw: ${it.message}")
        Assignment(null, null, emptyMap())
    }

    /** Emit a single deduped exposure for an enrolled `(experiment, group)`. Fire-and-forget. */
    private fun emitExposure(experiment: String, group: String) {
        runCatching {
            val userId = client.boundUserId
            val dedupKey = "${userId ?: client.anonymousId}:$experiment"
            if (!exposureSeen.add(dedupKey)) return
            val ev = buildMap<String, Any?> {
                put("type", "exposure")
                put("experiment", experiment)
                put("group", group)
                userId?.let { put("user_id", it) }
                put("anonymous_id", client.anonymousId)
                put("ts", System.currentTimeMillis())
            }
            client.send(ev)
        }.onFailure { Log.error("ShipeasyClient.emitExposure('$experiment') failed: ${it.message}") }
    }

    /**
     * One cached experiment entry from `/sdk/evaluate`: enrolment, variant,
     * edge-merged params, and the [universe] the experiment belongs to.
     */
    private data class CachedExp(
        val inExperiment: Boolean,
        val group: String,
        val params: Map<String, Any?>?,
        val universe: String?,
    )
}
