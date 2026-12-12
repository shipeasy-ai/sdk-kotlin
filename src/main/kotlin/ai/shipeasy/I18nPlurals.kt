package ai.shipeasy

import java.math.BigDecimal
import java.math.BigInteger

/**
 * Plural selection for [Engine.t], mirroring sdk-ts's `i18n.t()` and sdk-ruby's
 * `Shipeasy::I18n::Plurals` (a straight port — same table, same fallbacks):
 *
 * 1. Suffix keys — with a numeric `count`, `t("q.count", mapOf("count" to 5))`
 *    looks up `q.count.<category>` (zero/one/two/few/many/other), then
 *    `q.count.other`, then `q.count`.
 * 2. ICU blocks in a value — `{count, plural, =0 {…} one {# …} other {# …}}`;
 *    `#` is the count and an exact `=N` branch wins over the category.
 *
 * The JVM's own plural data lives in ICU4J, which we do not depend on (the SDK
 * keeps zero heavy runtime deps), so the CLDR cardinal rules for common locales
 * are inlined below; any other locale uses the English rule. The table must stay
 * identical to sdk-ruby's so a string renders the same form on every server.
 */
// (n, i, isInt) → category. i = integer part of |n|; isInt = CLDR `v == 0`.
private typealias Rule = (Double, Long, Boolean) -> String

internal object I18nPlurals {
    private val ONE_OTHER: Rule = { _, i, int -> if (int && i == 1L) "one" else "other" }
    private val OTHER: Rule = { _, _, _ -> "other" }
    private val ZERO_ONE: Rule = { _, i, _ -> if (i == 0L || i == 1L) "one" else "other" } // fr, pt
    private val EAST_SLAVIC: Rule = { _, i, int ->
        if (!int) "other" else {
            val m10 = i % 10
            val m100 = i % 100
            when {
                m10 == 1L && m100 != 11L -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
        }
    }
    private val POLISH: Rule = { _, i, int ->
        if (!int) "other" else {
            val m10 = i % 10
            val m100 = i % 100
            when {
                i == 1L -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
        }
    }
    private val CZECH: Rule = { _, i, int ->
        when {
            !int -> "many"
            i == 1L -> "one"
            i in 2..4 -> "few"
            else -> "other"
        }
    }
    private val ARABIC: Rule = { _, i, int ->
        if (!int) "other" else {
            val m100 = i % 100
            when {
                i == 0L -> "zero"
                i == 1L -> "one"
                i == 2L -> "two"
                m100 in 3..10 -> "few"
                m100 in 11..99 -> "many"
                else -> "other"
            }
        }
    }

    private val RULES: Map<String, Rule> = mapOf(
        "en" to ONE_OTHER, "de" to ONE_OTHER, "nl" to ONE_OTHER, "sv" to ONE_OTHER,
        "da" to ONE_OTHER, "nb" to ONE_OTHER, "no" to ONE_OTHER, "fi" to ONE_OTHER,
        "et" to ONE_OTHER, "it" to ONE_OTHER, "es" to ONE_OTHER, "ca" to ONE_OTHER,
        "el" to ONE_OTHER, "hu" to ONE_OTHER, "tr" to ONE_OTHER, "bg" to ONE_OTHER,
        "he" to ONE_OTHER,
        "fr" to ZERO_ONE, "pt" to ZERO_ONE,
        "ru" to EAST_SLAVIC, "uk" to EAST_SLAVIC, "be" to EAST_SLAVIC,
        "pl" to POLISH,
        "cs" to CZECH, "sk" to CZECH,
        "ar" to ARABIC,
        "ja" to OTHER, "zh" to OTHER, "ko" to OTHER, "vi" to OTHER, "th" to OTHER,
        "id" to OTHER, "ms" to OTHER,
    )

    private val LANG_SPLIT = Regex("[:_\\-]")

    /** CLDR cardinal category of [n] for [locale] (a BCP 47 tag or a `ru:prod` profile). */
    fun category(locale: String?, n: Number): String {
        val lang = (locale ?: "").split(LANG_SPLIT).first().lowercase()
        val d = n.toDouble()
        val abs = Math.abs(d)
        val int = isIntegral(n)
        val i = Math.floor(abs).toLong()
        return (RULES[lang] ?: ONE_OTHER)(abs, i, int)
    }

    // Integer types, plus a fractional type holding a whole value (Ruby's
    // `n == n.floor`, so 2.0 selects like 2).
    private fun isIntegral(n: Number): Boolean = when (n) {
        is Int, is Long, is Short, is Byte, is BigInteger -> true
        is BigDecimal -> n.stripTrailingZeros().scale() <= 0
        else -> n.toDouble().let { it.isFinite() && it == Math.floor(it) }
    }

    /** A finite number, else null (strings, NaN and Infinity never select a plural). */
    private fun finite(v: Any?): Number? =
        if (v is Number && v.toDouble().isFinite()) v else null

    /** Numeric `count` from the variables, else null. */
    fun countOf(variables: Map<String, Any?>): Number? = finite(variables["count"])

    /** Keys to try, in order, for [key] given the variables. */
    fun candidateKeys(key: String, variables: Map<String, Any?>, locale: String?): List<String> {
        val n = countOf(variables) ?: return listOf(key)
        val cat = category(locale, n)
        return if (cat == "other") listOf("$key.other", key) else listOf("$key.$cat", "$key.other", key)
    }

    /** `2.0` renders as `2` (Ruby's fmt_num), everything else as-is. */
    fun fmtNum(v: Number): String = when (v) {
        is Double, is Float -> {
            val d = v.toDouble()
            if (d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
        }
        is BigDecimal -> v.stripTrailingZeros().toPlainString()
        else -> v.toString()
    }

    private val HEAD = Regex("\\{\\s*(\\w+)\\s*,\\s*plural\\s*,")

    /**
     * Expand ICU plural blocks; malformed blocks or a non-numeric variable leave
     * the text verbatim — a typo in one translation must not take a page down.
     */
    fun format(text: String, variables: Map<String, Any?>, locale: String?): String {
        if (!text.contains("plural")) return text
        val out = StringBuilder()
        var last = 0
        var pos = 0
        while (true) {
            val m = HEAD.find(text, pos) ?: break
            val start = m.range.first
            val headEnd = m.range.last + 1
            pos = headEnd
            val blockEnd = balancedEnd(text, start) ?: continue
            val v = finite(variables[m.groupValues[1]]) ?: continue
            val branches = parseBranches(text.substring(headEnd, blockEnd - 1)) ?: continue
            val num = fmtNum(v)
            val chosen = branches["=$num"] ?: branches[category(locale, v)] ?: branches["other"] ?: continue
            out.append(text, last, start).append(format(chosen, variables, locale).replace("#", num))
            last = blockEnd
            pos = blockEnd
        }
        return if (last == 0) text else out.append(text, last, text.length).toString()
    }

    /** Index just past the `}` closing the `{` at [open], or null. */
    private fun balancedEnd(s: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return null
    }

    // Ruby's `\s` (ASCII whitespace) — Char.isWhitespace would also accept
    // Unicode spaces and drift from the reference parser.
    private fun isSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' || c == '\u000b'

    private fun parseBranches(spec: String): Map<String, String>? {
        val branches = LinkedHashMap<String, String>()
        var i = 0
        while (true) {
            while (i < spec.length && isSpace(spec[i])) i++
            if (i >= spec.length) break
            val selStart = i
            while (i < spec.length && spec[i] != '{' && !isSpace(spec[i])) i++
            val selector = spec.substring(selStart, i)
            while (i < spec.length && isSpace(spec[i])) i++
            if (selector.isEmpty() || i >= spec.length || spec[i] != '{') return null
            val close = balancedEnd(spec, i) ?: return null
            branches[selector] = spec.substring(i + 1, close - 1)
            i = close
        }
        return branches
    }
}
