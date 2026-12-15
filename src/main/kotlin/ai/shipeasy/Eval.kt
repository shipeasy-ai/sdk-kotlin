package ai.shipeasy

data class ExperimentResult(val inExperiment: Boolean, val group: String, val params: Any?)

/**
 * The result of `universe(name).assign(...)` — a unit's standing in a universe.
 * A universe is a mutual-exclusion pool, so a unit lands in **at most one**
 * experiment. Never throws: an un-enrolled unit still resolves [get] to the
 * universe defaults (or your fallback).
 *
 * Exposure is logged **on read** (spec step 7): the single exposure fires the
 * first time an enrolled unit's param is actually read via [get], not at
 * `assign()` time — so an assignment that is computed but never read logs
 * nothing. Deduped per process; the durable per-(unit, experiment, group) dedup
 * lives server-side. Use [peek] to read without logging. Mirrors the canonical
 * TS `Assignment` (doc 20 §B).
 */
class Assignment internal constructor(
    /** The experiment the unit landed in, or `null` when not enrolled. */
    val name: String?,
    /** The assigned variant/group name, or `null` when not enrolled. */
    val group: String?,
    // Already merged (universeDefaults ⊕ variantOverride) when enrolled;
    // defaults-only (or empty) when not.
    private val params: Map<String, Any?>,
    // Fires the single exposure the first time an enrolled param is read; null
    // when not enrolled (nothing to expose). Deduped downstream.
    private val onExpose: (() -> Unit)? = null,
) {
    private var exposed = false

    /**
     * True iff the unit is enrolled in an experiment in this universe. Reading it
     * does NOT log an exposure (only [get] of a param does).
     */
    val enrolled: Boolean get() = group != null

    // On-read exposure: the first param read of an enrolled assignment logs one
    // exposure. Called by get(), not by peek().
    private fun maybeExpose() {
        val cb = onExpose
        if (cb != null && !exposed) {
            exposed = true
            cb()
        }
    }

    /**
     * Read a resolved param: the assigned variant's override, else the universe
     * default, else [fallback]. Works even when not enrolled (variant layer is
     * absent, so you get `universeDefault ?? fallback`). Never throws. The first
     * enrolled read logs the single exposure; use [peek] to suppress it.
     */
    @JvmOverloads
    fun get(field: String, fallback: Any? = null): Any? {
        maybeExpose()
        return lookup(field, fallback)
    }

    /**
     * Read a resolved param WITHOUT logging an exposure — the read-only
     * counterpart to [get] (spec step 7 opt-out). Same lookup semantics.
     */
    @JvmOverloads
    fun peek(field: String, fallback: Any? = null): Any? = lookup(field, fallback)

    private fun lookup(field: String, fallback: Any?): Any? {
        val v = params[field]
        return if (v == null && !params.containsKey(field)) fallback else v
    }
}

/**
 * One persisted sticky assignment: the chosen group plus the 8-char salt prefix
 * (the reshuffle key). Matches the canonical TS `StickyEntry { g, s }` (doc 20
 * §2) — `salt8` is `experiment.salt.substring(0, 8)`.
 */
data class StickyEntry(val group: String, val salt8: String)

/**
 * Pluggable sticky-bucketing store for the server (doc 20 §2). Keyed by the
 * bucketing unit ([Eval.pickIdentifier]-resolved); the value is that unit's
 * per-experiment assignments (experiment name → [StickyEntry]). Absent from the
 * [Engine] ⇒ today's deterministic behaviour. Built-in: [InMemoryStickyStore].
 */
interface StickyBucketStore {
    /** All assignments for [unit] (experiment name → entry), or null if none. */
    fun get(unit: String): Map<String, StickyEntry>?

    /** Persist [entry] for ([unit], [exp]). */
    fun set(unit: String, exp: String, entry: StickyEntry)
}

/**
 * A process-local sticky store (thread-safe Map-backed). Handy for tests and
 * single-process servers. Mirrors the TS `createInMemoryStickyStore`.
 */
class InMemoryStickyStore(
    seed: Map<String, Map<String, StickyEntry>> = emptyMap(),
) : StickyBucketStore {
    private val m = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, StickyEntry>>()

    init {
        for ((unit, entries) in seed) m[unit] = java.util.concurrent.ConcurrentHashMap(entries)
    }

    override fun get(unit: String): Map<String, StickyEntry>? = m[unit]

    override fun set(unit: String, exp: String, entry: StickyEntry) {
        m.computeIfAbsent(unit) { java.util.concurrent.ConcurrentHashMap() }[exp] = entry
    }
}

