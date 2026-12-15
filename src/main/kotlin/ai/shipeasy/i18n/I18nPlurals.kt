package ai.shipeasy.i18n

import java.math.BigDecimal
import java.math.BigInteger

/**
 * Plural selection for [Engine.t], mirroring sdk-ts's `i18n.t()` and sdk-ruby's
 * `Shipeasy::I18n::Plurals` (a straight port — same table, same fallbacks):
 *
 * 1. Suffix keys — with a numeric `count`, `t("q.count", mapOf("count" to 5))`
 *    looks up `q.count.<category>` (zero/one/two/few/many/other), then
 *    `q.count.other`, then `q.count`.
 * 2. ICU `{n, plural, …}` / `{n, selectordinal, …}` blocks — rendered by
 *    [I18nMessage], which asks [category] / [ordinalCategory] here.
 *
 * The JVM's own plural data lives in ICU4J, which we do not depend on (the SDK
 * keeps zero heavy runtime deps), so the CLDR cardinal rules for common locales
 * are inlined below; any other locale uses the English rule. The table must stay
 * identical to sdk-ruby's so a string renders the same form on every server.
 * The ORDINAL table (`selectordinal`) covers every locale the cardinal one does.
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

    // ---- ordinal rules (CLDR ordinals.xml; `selectordinal`) ----
    // Ordinal operands are integers; a fractional value is always `other`
    // (`n % 10 = 1` can't hold for 1.5, and `n = 1` neither).

    private val ORD_EN: Rule = { _, i, int ->
        val m10 = i % 10
        val m100 = i % 100
        when {
            !int -> "other"
            m10 == 1L && m100 != 11L -> "one"
            m10 == 2L && m100 != 12L -> "two"
            m10 == 3L && m100 != 13L -> "few"
            else -> "other"
        }
    }
    private val ORD_ONE_IS_1: Rule = { _, i, int -> if (int && i == 1L) "one" else "other" } // fr, ms, vi
    private val ORD_SV: Rule = { _, i, int ->
        if (int && (i % 10 == 1L || i % 10 == 2L) && i % 100 != 11L && i % 100 != 12L) "one" else "other"
    }
    private val ORD_HU: Rule = { _, i, int -> if (int && (i == 1L || i == 5L)) "one" else "other" }
    private val ORD_CA: Rule = { _, i, int ->
        when {
            !int -> "other"
            i == 1L || i == 3L -> "one"
            i == 2L -> "two"
            i == 4L -> "few"
            else -> "other"
        }
    }
    private val ORD_IT: Rule = { _, i, int -> if (int && (i == 11L || i == 8L || i == 80L || i == 800L)) "many" else "other" }
    private val ORD_UK: Rule = { _, i, int -> if (int && i % 10 == 3L && i % 100 != 13L) "few" else "other" }
    private val ORD_BE: Rule = { _, i, int ->
        if (int && (i % 10 == 2L || i % 10 == 3L) && i % 100 != 12L && i % 100 != 13L) "few" else "other"
    }

    // Every cardinal-table locale; those not listed here (de, nl, da, nb, no, fi,
    // et, es, el, tr, bg, he, pt, ru, pl, cs, sk, ar, ja, zh, ko, th, id) are
    // `other`-only in CLDR. An unknown locale uses English, like the cardinals.
    private val ORDINAL_RULES: Map<String, Rule> = mapOf(
        "en" to ORD_EN,
        "fr" to ORD_ONE_IS_1, "ms" to ORD_ONE_IS_1, "vi" to ORD_ONE_IS_1,
        "sv" to ORD_SV, "hu" to ORD_HU, "ca" to ORD_CA, "it" to ORD_IT,
        "uk" to ORD_UK, "be" to ORD_BE,
        "de" to OTHER, "nl" to OTHER, "da" to OTHER, "nb" to OTHER, "no" to OTHER,
        "fi" to OTHER, "et" to OTHER, "es" to OTHER, "el" to OTHER, "tr" to OTHER,
        "bg" to OTHER, "he" to OTHER, "pt" to OTHER, "ru" to OTHER, "pl" to OTHER,
        "cs" to OTHER, "sk" to OTHER, "ar" to OTHER, "ja" to OTHER, "zh" to OTHER,
        "ko" to OTHER, "th" to OTHER, "id" to OTHER,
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

    /** CLDR ORDINAL category of [n] for [locale] (`selectordinal`: 1st / 2nd / 3rd / 4th). */
    fun ordinalCategory(locale: String?, n: Number): String {
        val lang = (locale ?: "").split(LANG_SPLIT).first().lowercase()
        val abs = Math.abs(n.toDouble())
        return (ORDINAL_RULES[lang] ?: ORD_EN)(abs, Math.floor(abs).toLong(), isIntegral(n))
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
}
