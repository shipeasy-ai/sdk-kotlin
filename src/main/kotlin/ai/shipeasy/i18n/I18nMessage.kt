package ai.shipeasy.i18n

import ai.shipeasy.I18nFormat
import ai.shipeasy.Log
import java.math.BigDecimal
import java.math.BigInteger
import java.time.format.FormatStyle

/**
 * Message formatting for [Engine.t] — the ICU MessageFormat subset every
 * Shipeasy renderer implements identically: sdk-ts `i18n.t()`
 * (`src/client/i18n-message.ts`), the CDN loader's `window.i18n.t` and the
 * server SDKs. The cross-renderer contract is the golden vectors in
 * `src/test/resources/i18n-message-vectors.json` (vendored byte-for-byte from the
 * shipeasy monorepo's `packages/core/src/i18n/__fixtures__/message-vectors.json`
 * — never edit the copy).
 *
 * ```
 * {{name}}                         legacy interpolation (String(value))
 * {name}                           ICU simple argument (String(value))
 * {n, number}                      locale number; styles: integer, percent
 * {d, date} / {d, time}            locale date / time of day; styles:
 *                                  short, medium, long, full
 * {n, plural, [offset:k] =0 {…} one {…} other {…}}
 * {n, selectordinal, one {#st} two {#nd} few {#rd} other {#th}}
 * {g, select, female {…} male {…} other {…}}
 * #                                inside a plural/selectordinal branch: the
 *                                  number (minus offset), locale-formatted
 * ```
 *
 * Branch bodies are messages themselves, so blocks nest. Variable VALUES are
 * never parsed — a value containing braces renders as-is.
 *
 * Never throws. An argument whose variable is missing (absent or null), whose
 * value can't be formatted, or whose block doesn't parse (unbalanced braces,
 * unknown type, no matching branch and no `other`) renders as its own source
 * text, verbatim. Braces that don't open an argument (`{"a":1}`, a lone `{`) are
 * literal text. There is no apostrophe quoting: `'{'` is a quote, a brace and a
 * quote.
 *
 * Numbers and dates go through [I18nFormat] (one formatter, the JDK's CLDR data);
 * plural categories through [I18nPlurals]. JavaScript semantics are kept where
 * they show: `String(value)` for `{name}` / `select` (`2.0` → `"2"`), `Number()`
 * for numeric strings, JS whitespace in the parser.
 */
internal object I18nMessage {
    private val LOCALE_TAG = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")

    /** `ru:prod` → `ru`; a missing or malformed tag → `en`. */
    fun messageLocale(locale: String?): String {
        val head = (locale ?: "").split(":")[0]
        return if (LOCALE_TAG.matches(head)) head else "en"
    }

    /**
     * Format one message: interpolate `{{name}}` / `{name}` and expand ICU
     * number/date/time/plural/selectordinal/select arguments for [locale]
     * (a BCP 47 tag or a `<locale>:<env>` profile name).
     */
    fun format(message: String, vars: Map<String, Any?>?, locale: String?): String {
        if (message.indexOf('{') < 0) return message
        return try {
            val loc = messageLocale(locale)
            render(message, Ctx(vars ?: emptyMap(), loc), null)
        } catch (e: Throwable) {
            Log.debug("i18n message format fell back to the source: ${e.message}")
            message
        }
    }

    private class Ctx(val vars: Map<String, Any?>, val locale: String) {
        private var f: I18nFormat? = null
        val fmt: I18nFormat
            get() = f ?: I18nFormat(locale).also { f = it }
    }

    // JavaScript's `\s` (what the reference parser uses) — wider than Java's.
    private const val WS = "[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"

    // The head of an argument: `name`, optionally `, type`, optionally `, rest`.
    private val ARG_HEAD = Regex("$WS*(\\w+)$WS*(?:,$WS*(\\w+)$WS*(?:,(.*))?)?", RegexOption.DOT_MATCHES_ALL)

    private fun isJsSpace(c: Char): Boolean = when (c) {
        '\t', '\n', '\u000B', '\u000C', '\r', ' ', ' ', ' ', ' ', ' ',
        ' ', ' ', '　', '﻿' -> true
        else -> c in ' '..' '
    }

    private fun jsTrim(s: String): String {
        var a = 0
        var b = s.length
        while (a < b && isJsSpace(s[a])) a++
        while (b > a && isJsSpace(s[b - 1])) b--
        return s.substring(a, b)
    }

    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    /** Index just past the `}` closing the `{` at [open], or -1 if unbalanced. */
    private fun readBraced(s: String, open: Int): Int {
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
        return -1
    }

    /** Length of a `{{name}}` at [i], or 0. */
    private fun legacyAt(s: String, i: Int): Int {
        if (!s.startsWith("{{", i)) return 0
        var j = i + 2
        while (j < s.length && isWordChar(s[j])) j++
        if (j == i + 2 || !s.startsWith("}}", j)) return 0
        return j + 2 - i
    }

    private class Branches(val map: Map<String, String>, val offset: Double)

    /** `selector {body}` pairs of a plural/select block, or null if malformed. */
    private fun parseBranches(spec: String, allowOffset: Boolean): Branches? {
        val branches = LinkedHashMap<String, String>()
        var offset = 0.0
        var i = 0
        while (i < spec.length) {
            while (i < spec.length && isJsSpace(spec[i])) i++
            if (i >= spec.length) break
            val selStart = i
            while (i < spec.length && spec[i] != '{' && !isJsSpace(spec[i])) i++
            val selector = spec.substring(selStart, i)
            if (allowOffset && branches.isEmpty() && selector.startsWith("offset:")) {
                val k = jsNumber(selector.substring(7))
                if (k == null || !k.isFinite()) return null
                offset = k
                continue
            }
            while (i < spec.length && isJsSpace(spec[i])) i++
            val end = if (i < spec.length && spec[i] == '{') readBraced(spec, i) else -1
            if (selector.isEmpty() || end < 0) return null
            branches.putIfAbsent(selector, spec.substring(i + 1, end - 1))
            i = end
        }
        return if (branches.isNotEmpty()) Branches(branches, offset) else null
    }

    private val DATE_STYLES = mapOf(
        "short" to FormatStyle.SHORT,
        "medium" to FormatStyle.MEDIUM,
        "long" to FormatStyle.LONG,
        "full" to FormatStyle.FULL,
    )

    /** `null` → not an argument (the caller emits `{` as text); else the rendering. */
    private fun renderArg(body: String, source: String, ctx: Ctx, pound: String?): String? {
        val head = ARG_HEAD.matchEntire(body) ?: return null
        val name = head.groupValues[1]
        val type = head.groups[2]?.value
        val rest = head.groups[3]?.value
        val v = ctx.vars[name] ?: return source
        val style = jsTrim(rest ?: "")
        return when (type) {
            null -> if (rest == null) jsString(v) else source
            "number" -> {
                val n = toNumber(v) ?: return source
                when (style) {
                    "integer" -> ctx.fmt.number(n, maxFractionDigits = 0)
                    "percent" -> ctx.fmt.percent(n)
                    else -> ctx.fmt.number(n)
                }
            }
            "date", "time" -> {
                if (!isDate(v)) return source
                val s = DATE_STYLES[style]
                if (type == "date") ctx.fmt.date(v, s) else ctx.fmt.time(v, s)
            }
            "plural", "selectordinal" -> {
                val n = toNumber(v)
                if (n == null || rest == null) return source
                val parsed = parseBranches(rest, type == "plural") ?: return source
                val shown = n - parsed.offset
                val category = if (type == "plural") I18nPlurals.category(ctx.locale, shown)
                else I18nPlurals.ordinalCategory(ctx.locale, shown)
                val chosen = parsed.map["=${jsNumberString(n)}"]
                    ?: parsed.map[category]
                    ?: parsed.map["other"]
                    ?: return source
                render(chosen, ctx, ctx.fmt.number(shown))
            }
            "select" -> {
                if (rest == null) return source
                val parsed = parseBranches(rest, false) ?: return source
                val chosen = parsed.map[jsString(v)] ?: parsed.map["other"] ?: return source
                render(chosen, ctx, pound)
            }
            else -> source
        }
    }

    private fun render(s: String, ctx: Ctx, pound: String?): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '#' && pound != null) {
                out.append(pound)
                i++
                continue
            }
            if (ch != '{') {
                // Copy the run of plain text up to the next special character.
                var j = i + 1
                while (j < s.length && s[j] != '{' && !(s[j] == '#' && pound != null)) j++
                out.append(s, i, j)
                i = j
                continue
            }
            val legacy = legacyAt(s, i)
            if (legacy > 0) {
                val v = ctx.vars[s.substring(i + 2, i + legacy - 2)]
                if (v == null) out.append(s, i, i + legacy) else out.append(jsString(v))
                i += legacy
                continue
            }
            val end = readBraced(s, i)
            val rendered = if (end > 0) renderArg(s.substring(i + 1, end - 1), s.substring(i, end), ctx, pound) else null
            if (rendered != null) {
                out.append(rendered)
                i = end
            } else {
                out.append('{')
                i++
            }
        }
        return out.toString()
    }

    // ---- JavaScript value semantics ----

    /** `Number(v)` for a number or numeric string, when finite; else null. */
    private fun toNumber(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> if (jsTrim(v).isEmpty()) null else jsNumber(v)?.takeIf { it.isFinite() }
        else -> null
    }

    /** Whether [v] is a date `new Date(v)` (or a `java.time` / `java.util` date) accepts. */
    private fun isDate(v: Any?): Boolean = when (v) {
        is Number -> v.toDouble().let { it.isFinite() && Math.abs(it) <= 8.64e15 }
        else -> I18nFormat.toZonedOrNull(v) != null
    }

    private val DECIMAL = Regex("[+-]?(?:Infinity|(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)")
    private val RADIX = Regex("0([xXoObB])([0-9a-fA-F]+)")

    /** JS `Number(string)`: NaN (here null) for anything that isn't a numeric literal. */
    private fun jsNumber(raw: String): Double? {
        val s = jsTrim(raw)
        if (s.isEmpty()) return 0.0
        if (DECIMAL.matches(s)) return s.toDoubleOrNull()
        val m = RADIX.matchEntire(s) ?: return null
        val radix = when (m.groupValues[1].lowercase()) {
            "x" -> 16
            "o" -> 8
            else -> 2
        }
        return runCatching { BigInteger(m.groupValues[2], radix).toDouble() }.getOrNull()
    }

    /** JS `String(v)`: whole doubles drop `.0`, exponents read `1e+21` / `1e-7`. */
    internal fun jsString(v: Any): String = when (v) {
        is Double -> jsNumberString(v)
        is Float -> jsNumberString(v.toString().toDouble())
        is BigDecimal -> v.stripTrailingZeros().toPlainString()
        else -> v.toString()
    }

    internal fun jsNumberString(d: Double): String {
        if (d.isNaN()) return "NaN"
        if (d.isInfinite()) return if (d > 0) "Infinity" else "-Infinity"
        if (d == 0.0) return "0"
        val bd = BigDecimal(d.toString()).stripTrailingZeros()
        val abs = Math.abs(d)
        if (abs >= 1e-6 && abs < 1e21) return bd.toPlainString()
        val digits = bd.unscaledValue().abs().toString()
        val exp = digits.length - 1 - bd.scale()
        val mantissa = if (digits.length > 1) "${digits[0]}.${digits.substring(1)}" else digits
        return "${if (d < 0) "-" else ""}${mantissa}e${if (exp >= 0) "+" else "-"}${Math.abs(exp)}"
    }
}
