package ai.shipeasy

import ai.shipeasy.i18n.I18nPlurals
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Calendar
import java.util.Currency
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** How [I18nFormat.list] joins its items: "a, b and c" / "a, b or c" / "a, b, c". */
enum class I18nListType { CONJUNCTION, DISJUNCTION, UNIT }

/** The unit of a relative-time amount (`Intl.RelativeTimeFormatUnit` parity). */
enum class I18nRelativeUnit { YEAR, QUARTER, MONTH, WEEK, DAY, HOUR, MINUTE, SECOND }

/**
 * `AUTO` (the default) says "yesterday" / "next month" where the locale has a word
 * for it; `ALWAYS` keeps the number ("1 day ago").
 */
enum class I18nNumeric { AUTO, ALWAYS }

/**
 * Locale-bound formatters — the server-side twin of sdk-ts `i18n.format`
 * (shipeasy #743): copy rendered in Russian must come with Russian dates,
 * numbers and lists, not the JVM default locale's.
 *
 * Every call reads the locale at CALL time, so a formatter obtained from
 * `i18nFormat(profile)` follows the profile's published locale as the label
 * cache refreshes. Built on `java.text` / `java.time` (the JDK's CLDR data), with
 * small built-in tables for list conjunctions and relative-time phrasing because
 * the JDK only gained `ListFormat` in 22 and has no relative-time formatter, and
 * the SDK targets Java 11 without ICU4J.
 *
 * Never throws: an unknown locale formats in the JVM default, an unparseable date
 * renders `"Invalid Date"` (what sdk-ts returns), a bad currency code falls back
 * to `"<number> <code>"` — a bad value in one cell must not take a render down.
 */
class I18nFormat internal constructor(private val localeTag: () -> String?) {
    /** A formatter fixed to one BCP 47 [locale] tag (e.g. `"ru"`, `"pt-BR"`). */
    constructor(locale: String) : this({ locale })

    /** The BCP 47 tag the next call formats in. */
    val locale: String
        get() = runCatching { localeTag() }.getOrNull()?.takeIf { it.isNotBlank() } ?: javaLocale(null).toLanguageTag()

    /**
     * A date. Default: the locale's short numeric date with a full year
     * (`12/11/2026`, `11.12.2026`) — `Intl.DateTimeFormat`'s default. [style] picks
     * a `FormatStyle` instead, [pattern] a `DateTimeFormatter` pattern (localized
     * month/day names). [zone] applies to instants (default: the JVM zone).
     *
     * [value] may be a `java.time` type, `java.util.Date`/`Calendar`, epoch
     * milliseconds, or an ISO-8601 string.
     */
    @JvmOverloads
    fun date(value: Any?, style: FormatStyle? = null, zone: ZoneId? = null, pattern: String? = null): String =
        safe(INVALID_DATE) {
            val l = javaLocale(locale)
            val zdt = toZoned(value, zone) ?: return@safe INVALID_DATE
            val fmt = when {
                pattern != null -> cached("dp|$pattern", l) { DateTimeFormatter.ofPattern(pattern, l) }
                style != null -> cached("ds|$style", l) { DateTimeFormatter.ofLocalizedDate(style).withLocale(l) }
                else -> cached("dd", l) { defaultDate(l) }
            }
            fmt.format(zdt)
        }

    /**
     * A time of day. Default: hour + minute in the locale's convention
     * (`12:00 PM`, `12:00`). [style] / [pattern] / [zone] as for [date].
     */
    @JvmOverloads
    fun time(value: Any?, style: FormatStyle? = null, zone: ZoneId? = null, pattern: String? = null): String =
        safe(INVALID_DATE) {
            val l = javaLocale(locale)
            val zdt = toZoned(value, zone) ?: return@safe INVALID_DATE
            val fmt = when {
                pattern != null -> cached("dp|$pattern", l) { DateTimeFormatter.ofPattern(pattern, l) }
                else -> {
                    val s = style ?: FormatStyle.SHORT
                    cached("ts|$s", l) { DateTimeFormatter.ofLocalizedTime(s).withLocale(l) }
                }
            }
            fmt.format(zdt)
        }

    /**
     * A number with the locale's grouping and decimal marks (`1 234 567,5` in
     * `ru`). Defaults match `Intl.NumberFormat`: up to 3 fraction digits, rounded
     * half away from zero.
     */
    @JvmOverloads
    fun number(
        value: Number?,
        minFractionDigits: Int? = null,
        maxFractionDigits: Int? = null,
        grouping: Boolean = true,
    ): String = safe(value.toString()) {
        val l = javaLocale(locale)
        val nf = numberFormat("n|$minFractionDigits|$maxFractionDigits|$grouping", l) {
            NumberFormat.getNumberInstance(it).apply {
                applyFractions(minFractionDigits, maxFractionDigits)
                isGroupingUsed = grouping
            }
        }
        formatNumber(nf, value)
    }

    /**
     * A ratio as a percentage in the locale's style (`0.25` → `25%` in `en`,
     * `25 %` in `de`): `Intl.NumberFormat` `style: "percent"`, 0 fraction digits
     * by default. Used by the `{n, number, percent}` message argument.
     */
    internal fun percent(value: Number?, minFractionDigits: Int? = null, maxFractionDigits: Int? = null): String =
        safe(value.toString()) {
            val l = javaLocale(locale)
            val nf = numberFormat("p|$minFractionDigits|$maxFractionDigits", l) {
                NumberFormat.getPercentInstance(it).apply { applyFractions(minFractionDigits, maxFractionDigits) }
            }
            formatNumber(nf, value)
        }

    /**
     * A money amount in ISO 4217 [currency] (`"EUR"`), placed and spaced the
     * locale's way (`10,00 €` in `ru`, `€10.00` in `en`). Fraction digits default
     * to the currency's own (2 for EUR, 0 for JPY).
     */
    @JvmOverloads
    fun currency(
        value: Number?,
        currency: String,
        minFractionDigits: Int? = null,
        maxFractionDigits: Int? = null,
    ): String = safe("${number(value)} $currency") {
        val l = javaLocale(locale)
        val code = Currency.getInstance(currency.trim().uppercase(Locale.ROOT))
        val nf = numberFormat("c|${code.currencyCode}|$minFractionDigits|$maxFractionDigits", l) {
            NumberFormat.getCurrencyInstance(it).apply {
                this.currency = code
                val digits = code.defaultFractionDigits.coerceAtLeast(0)
                minimumFractionDigits = digits
                maximumFractionDigits = digits
                applyFractions(minFractionDigits, maxFractionDigits)
            }
        }
        formatNumber(nf, value)
    }

    /**
     * Items joined the locale's way. Default [type] `CONJUNCTION` ("a, b and c";
     * US English keeps its serial comma, "a, b, and c", like `Intl.ListFormat`).
     */
    @JvmOverloads
    fun list(items: Iterable<Any?>, type: I18nListType = I18nListType.CONJUNCTION): String {
        val parts = runCatching { items.map { it?.toString() ?: "" } }.getOrElse { return "" }
        return safe(parts.joinToString(", ")) { joinList(parts, javaLocale(locale), type) }
    }

    /**
     * An amount of [unit]: `relative(-3, DAY)` → "3 days ago", `relative(2, HOUR)`
     * → "in 2 hours". With [numeric] `AUTO` (default) `relative(-1, DAY)` reads
     * "yesterday".
     */
    @JvmOverloads
    fun relative(amount: Number, unit: I18nRelativeUnit, numeric: I18nNumeric = I18nNumeric.AUTO): String =
        safe("$amount ${unit.name.lowercase()}") { relativeAmount(amount.toDouble(), unit, numeric) }

    /**
     * How far [value] (a date, as accepted by [date]) is from [now] (default:
     * the current instant), in the largest unit it reaches at least one of —
     * "3 days ago", "in 2 hours", "last month". Same unit ladder as sdk-ts.
     */
    @JvmOverloads
    fun relative(value: Any?, now: Any? = null, numeric: I18nNumeric = I18nNumeric.AUTO): String =
        safe(INVALID_DATE) {
            val target = toEpochMillis(value) ?: return@safe INVALID_DATE
            val ref = if (now == null) System.currentTimeMillis() else (toEpochMillis(now) ?: return@safe INVALID_DATE)
            val diff = (target - ref).toDouble()
            for ((u, ms) in RELATIVE_UNITS) {
                if (Math.abs(diff) >= ms || u == I18nRelativeUnit.SECOND) {
                    return@safe relativeAmount(Math.round(diff / ms).toDouble(), u, numeric)
                }
            }
            relativeAmount(0.0, I18nRelativeUnit.SECOND, numeric)
        }

    // ---- internals ----

    private fun relativeAmount(amount: Double, unit: I18nRelativeUnit, numeric: I18nNumeric): String {
        val l = javaLocale(locale)
        val table = RELATIVE[l.language] ?: RELATIVE.getValue("en")
        val data = table.units.getValue(unit)
        if (numeric == I18nNumeric.AUTO && amount.isFinite() && amount == Math.floor(amount)) {
            data.auto[amount.toInt()]?.let { return it }
        }
        // -0 reads as past, like Intl ("0 days ago").
        val past = amount < 0 || (amount == 0.0 && 1.0 / amount < 0)
        val abs = Math.abs(amount)
        val absNum: Number = if (abs == Math.floor(abs) && abs < 1e15) abs.toLong() else abs
        val cat = I18nPlurals.category(l.toLanguageTag(), absNum)
        val noun = data.nouns[cat] ?: data.nouns.getValue("other")
        val tpl = if (past) table.past else table.future
        return tpl.replace("{u}", noun).replace("{0}", number(absNum))
    }

    private inline fun safe(fallback: String, block: () -> String): String =
        try {
            block()
        } catch (e: Throwable) {
            Log.debug("i18n format fell back: ${e.message}")
            fallback
        }

    private fun NumberFormat.applyFractions(min: Int?, max: Int?) {
        roundingMode = RoundingMode.HALF_UP
        if (max != null) maximumFractionDigits = max.coerceAtLeast(0)
        if (min != null) {
            minimumFractionDigits = min.coerceAtLeast(0)
            if (maximumFractionDigits < minimumFractionDigits) maximumFractionDigits = minimumFractionDigits
        }
    }

    private fun formatNumber(nf: NumberFormat, value: Number?): String = when (value) {
        null -> "NaN"
        is Double, is Float -> nf.format(value.toDouble())
        is Int, is Long, is Short, is Byte -> nf.format(value.toLong())
        else -> nf.format(value)
    }

    // NumberFormat is mutable and not thread-safe: cache a configured prototype
    // and hand each call its own clone (far cheaper than rebuilding from CLDR).
    private fun numberFormat(id: String, l: Locale, make: (Locale) -> NumberFormat): NumberFormat =
        cached(id, l) { make(l) }.clone() as NumberFormat

    companion object {
        private const val INVALID_DATE = "Invalid Date"

        // Formatter construction is the expensive part (CLDR lookups); call sites
        // format in loops (table cells), so reuse one per (kind, locale, options).
        // Bounded so a caller passing ever-changing patterns can't grow it forever.
        private const val MAX_CACHED = 200
        private val cache = ConcurrentHashMap<String, Any>()

        @Suppress("UNCHECKED_CAST")
        private fun <T : Any> cached(kind: String, l: Locale, make: () -> T): T {
            val id = "$kind|${l.toLanguageTag()}"
            cache[id]?.let { return it as T }
            val v = make()
            if (cache.size >= MAX_CACHED) cache.clear()
            cache[id] = v
            return v
        }

        /** A JVM Locale for a BCP 47 tag; blank or unparseable → the JVM default. */
        internal fun javaLocale(tag: String?): Locale {
            if (tag.isNullOrBlank()) return Locale.getDefault()
            val l = runCatching { Locale.forLanguageTag(tag.trim().replace('_', '-')) }.getOrNull()
            return if (l == null || l.language.isNullOrEmpty()) Locale.getDefault() else l
        }

        // Intl's default date is the CLDR `yMd` skeleton (`5.3.2026` in `de`),
        // which the JDK only exposes from Java 19 (`ofLocalizedPattern`). So: the
        // CLDR yMd pattern per language (checked against ICU 78 / CLDR 48; `iw` /
        // `in` are Java 11's names for `he` / `id`), and
        // for English, unlisted languages and regions whose yMd differs from
        // their language's, the locale's SHORT date with the year widened to 4
        // digits (`M/d/yy` → `M/d/y`; region-aware, so en-GB stays `dd/MM/y`).
        private val YMD: Map<String, String> = mapOf(
            "de" to "d.M.y", "da" to "d.M.y", "nb" to "d.M.y", "no" to "d.M.y", "fi" to "d.M.y",
            "et" to "d.M.y", "he" to "d.M.y", "iw" to "d.M.y", "be" to "d.M.y",
            "nl" to "d-M-y", "sv" to "y-MM-dd",
            "fr" to "dd/MM/y", "it" to "dd/MM/y", "pt" to "dd/MM/y",
            "es" to "d/M/y", "ca" to "d/M/y", "el" to "d/M/y", "vi" to "d/M/y", "id" to "d/M/y", "in" to "d/M/y", "ms" to "d/M/y",
            "ru" to "dd.MM.y", "uk" to "dd.MM.y", "tr" to "dd.MM.y",
            "pl" to "d.MM.y", "bg" to "d.MM.y 'г'.",
            "cs" to "d. M. y", "sk" to "d. M. y", "hu" to "y. MM. dd.",
            "ja" to "y/M/d", "zh" to "y/M/d", "ko" to "y. M. d.",
        )
        private val YMD_REGION_DIFFERS = setOf("fr-CA", "fr-CH", "nl-BE", "zh-HK", "zh-MO")

        private fun defaultDate(l: Locale): DateTimeFormatter {
            val ymd = YMD[l.language]
            if (ymd != null && (l.country.isEmpty() || "${l.language}-${l.country}" !in YMD_REGION_DIFFERS)) {
                return DateTimeFormatter.ofPattern(ymd, l)
            }
            val p = DateTimeFormatterBuilder.getLocalizedDateTimePattern(FormatStyle.SHORT, null, IsoChronology.INSTANCE, l)
            return DateTimeFormatter.ofPattern(p.replace(Regex("(?<!y)yy(?!y)"), "y"), l)
        }

        /** [value] as a date, or null when [date] would render "Invalid Date". */
        internal fun toZonedOrNull(value: Any?): ZonedDateTime? = runCatching { toZoned(value, null) }.getOrNull()

        private fun toZoned(value: Any?, zone: ZoneId?): ZonedDateTime? {
            val z = zone ?: ZoneId.systemDefault()
            return when (value) {
                null -> null
                is ZonedDateTime -> if (zone != null) value.withZoneSameInstant(zone) else value
                is OffsetDateTime -> if (zone != null) value.atZoneSameInstant(zone) else value.toZonedDateTime()
                is Instant -> value.atZone(z)
                is LocalDateTime -> value.atZone(z)
                is LocalDate -> value.atStartOfDay(z)
                is Date -> value.toInstant().atZone(z)
                is Calendar -> value.toInstant().atZone(z)
                is Number -> value.toDouble().takeIf { it.isFinite() }?.let { Instant.ofEpochMilli(it.toLong()).atZone(z) }
                is String -> parseIso(value.trim(), z, zone != null)
                else -> null
            }
        }

        private fun parseIso(s: String, z: ZoneId, zoneGiven: Boolean): ZonedDateTime? {
            if (s.isEmpty()) return null
            runCatching { return Instant.parse(s).atZone(z) }
            runCatching { return ZonedDateTime.parse(s).let { if (zoneGiven) it.withZoneSameInstant(z) else it } }
            runCatching { return OffsetDateTime.parse(s).let { if (zoneGiven) it.atZoneSameInstant(z) else it.toZonedDateTime() } }
            runCatching { return LocalDateTime.parse(s).atZone(z) }
            runCatching { return LocalDate.parse(s).atStartOfDay(z) }
            return null
        }

        private fun toEpochMillis(value: Any?): Long? = when (value) {
            is Number -> value.toDouble().takeIf { it.isFinite() }?.toLong()
            else -> toZoned(value, null)?.toInstant()?.toEpochMilli()
        }

        // Largest unit first; a value is shown in the first unit it reaches one of.
        private val RELATIVE_UNITS: List<Pair<I18nRelativeUnit, Double>> = listOf(
            I18nRelativeUnit.YEAR to 365.0 * 24 * 3600 * 1000,
            I18nRelativeUnit.MONTH to 30.0 * 24 * 3600 * 1000,
            I18nRelativeUnit.WEEK to 7.0 * 24 * 3600 * 1000,
            I18nRelativeUnit.DAY to 24.0 * 3600 * 1000,
            I18nRelativeUnit.HOUR to 3600.0 * 1000,
            I18nRelativeUnit.MINUTE to 60.0 * 1000,
            I18nRelativeUnit.SECOND to 1000.0,
        )

        // ---- list patterns (CLDR "standard" / "or" / "unit") ----

        /** [two] joins exactly two items; [end] joins the last item onto the rest. */
        private class ListStyle(val sep: String, val and2: String, val andEnd: String, val or2: String, val orEnd: String)

        private fun spaced(and: String, or: String) =
            ListStyle(", ", "{0} $and {1}", "{0} $and {1}", "{0} $or {1}", "{0} $or {1}")

        private val LISTS: Map<String, ListStyle> = mapOf(
            "en" to ListStyle(", ", "{0} and {1}", "{0}, and {1}", "{0} or {1}", "{0}, or {1}"),
            "ru" to spaced("и", "или"), "uk" to spaced("і", "або"), "be" to spaced("і", "ці"),
            "de" to spaced("und", "oder"), "fr" to spaced("et", "ou"), "es" to spaced("y", "o"),
            "pt" to spaced("e", "ou"), "it" to spaced("e", "o"), "nl" to spaced("en", "of"),
            "pl" to spaced("i", "lub"), "cs" to spaced("a", "nebo"), "sk" to spaced("a", "alebo"),
            "sv" to spaced("och", "eller"), "da" to spaced("og", "eller"), "nb" to spaced("og", "eller"),
            "no" to spaced("og", "eller"), "fi" to spaced("ja", "tai"), "tr" to spaced("ve", "veya"),
            "ca" to spaced("i", "o"), "ko" to spaced("및", "또는"),
            "ja" to ListStyle("、", "{0}、{1}", "{0}、{1}", "{0}または{1}", "{0}、または{1}"),
            "zh" to ListStyle("、", "{0}和{1}", "{0}和{1}", "{0}或{1}", "{0}或{1}"),
        )

        // en-001 (international English: GB, AU, IN, …) drops the serial comma
        // that US English keeps.
        private val EN_OXFORD_REGIONS = setOf("", "US", "CA", "PH", "PR", "AS", "GU", "UM", "VI", "MP")
        private val EN_001 = spaced("and", "or")

        private fun joinList(parts: List<String>, l: Locale, type: I18nListType): String {
            val style = if (l.language == "en" && l.country !in EN_OXFORD_REGIONS) EN_001
            else LISTS[l.language] ?: LISTS.getValue("en")
            if (type == I18nListType.UNIT || parts.size < 2) return parts.joinToString(style.sep)
            val (two, end) = if (type == I18nListType.DISJUNCTION) style.or2 to style.orEnd else style.and2 to style.andEnd
            if (parts.size == 2) return two.replace("{0}", parts[0]).replace("{1}", parts[1])
            val head = parts.subList(0, parts.size - 1).joinToString(style.sep)
            // {1} first so an item containing "{1}" can't be re-substituted.
            return end.replace("{1}", parts.last()).replace("{0}", head)
        }

        // ---- relative-time phrasing (CLDR long forms) ----

        /** [nouns] per plural category; [auto] holds the `numeric: AUTO` words by amount. */
        private class RelUnit(val nouns: Map<String, String>, val auto: Map<Int, String>)

        /** [future]/[past] wrap `{0}` (the number) and `{u}` (the unit noun). */
        private class RelLang(val future: String, val past: String, val units: Map<I18nRelativeUnit, RelUnit>)

        private fun oo(one: String, other: String) = mapOf("one" to one, "other" to other)
        private fun slavic(one: String, few: String, many: String, other: String) =
            mapOf("one" to one, "few" to few, "many" to many, "other" to other)
        private fun only(other: String) = mapOf("other" to other)
        private fun lnt(last: String, cur: String, next: String) = mapOf(-1 to last, 0 to cur, 1 to next)

        private fun lang(
            future: String,
            past: String,
            vararg units: Pair<I18nRelativeUnit, RelUnit>,
        ) = RelLang(future, past, mapOf(*units))

        private val RELATIVE: Map<String, RelLang> = mapOf(
            "en" to lang(
                "in {0} {u}", "{0} {u} ago",
                I18nRelativeUnit.YEAR to RelUnit(oo("year", "years"), lnt("last year", "this year", "next year")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("quarter", "quarters"), lnt("last quarter", "this quarter", "next quarter")),
                I18nRelativeUnit.MONTH to RelUnit(oo("month", "months"), lnt("last month", "this month", "next month")),
                I18nRelativeUnit.WEEK to RelUnit(oo("week", "weeks"), lnt("last week", "this week", "next week")),
                I18nRelativeUnit.DAY to RelUnit(oo("day", "days"), lnt("yesterday", "today", "tomorrow")),
                I18nRelativeUnit.HOUR to RelUnit(oo("hour", "hours"), mapOf(0 to "this hour")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("minute", "minutes"), mapOf(0 to "this minute")),
                I18nRelativeUnit.SECOND to RelUnit(oo("second", "seconds"), mapOf(0 to "now")),
            ),
            "ru" to lang(
                "через {0} {u}", "{0} {u} назад",
                I18nRelativeUnit.YEAR to RelUnit(slavic("год", "года", "лет", "года"), lnt("в прошлом году", "в этом году", "в следующем году")),
                I18nRelativeUnit.QUARTER to RelUnit(slavic("квартал", "квартала", "кварталов", "квартала"), lnt("в прошлом квартале", "в текущем квартале", "в следующем квартале")),
                I18nRelativeUnit.MONTH to RelUnit(slavic("месяц", "месяца", "месяцев", "месяца"), lnt("в прошлом месяце", "в этом месяце", "в следующем месяце")),
                I18nRelativeUnit.WEEK to RelUnit(slavic("неделю", "недели", "недель", "недели"), lnt("на прошлой неделе", "на этой неделе", "на следующей неделе")),
                I18nRelativeUnit.DAY to RelUnit(slavic("день", "дня", "дней", "дня"), mapOf(-2 to "позавчера", -1 to "вчера", 0 to "сегодня", 1 to "завтра", 2 to "послезавтра")),
                I18nRelativeUnit.HOUR to RelUnit(slavic("час", "часа", "часов", "часа"), mapOf(0 to "в этот час")),
                I18nRelativeUnit.MINUTE to RelUnit(slavic("минуту", "минуты", "минут", "минуты"), mapOf(0 to "в эту минуту")),
                I18nRelativeUnit.SECOND to RelUnit(slavic("секунду", "секунды", "секунд", "секунды"), mapOf(0 to "сейчас")),
            ),
            "de" to lang(
                "in {0} {u}", "vor {0} {u}",
                I18nRelativeUnit.YEAR to RelUnit(oo("Jahr", "Jahren"), lnt("letztes Jahr", "dieses Jahr", "nächstes Jahr")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("Quartal", "Quartalen"), lnt("letztes Quartal", "dieses Quartal", "nächstes Quartal")),
                I18nRelativeUnit.MONTH to RelUnit(oo("Monat", "Monaten"), lnt("letzten Monat", "diesen Monat", "nächsten Monat")),
                I18nRelativeUnit.WEEK to RelUnit(oo("Woche", "Wochen"), lnt("letzte Woche", "diese Woche", "nächste Woche")),
                I18nRelativeUnit.DAY to RelUnit(oo("Tag", "Tagen"), mapOf(-2 to "vorgestern", -1 to "gestern", 0 to "heute", 1 to "morgen", 2 to "übermorgen")),
                I18nRelativeUnit.HOUR to RelUnit(oo("Stunde", "Stunden"), mapOf(0 to "in dieser Stunde")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("Minute", "Minuten"), mapOf(0 to "in dieser Minute")),
                I18nRelativeUnit.SECOND to RelUnit(oo("Sekunde", "Sekunden"), mapOf(0 to "jetzt")),
            ),
            "fr" to lang(
                "dans {0} {u}", "il y a {0} {u}",
                I18nRelativeUnit.YEAR to RelUnit(oo("an", "ans"), lnt("l’année dernière", "cette année", "l’année prochaine")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("trimestre", "trimestres"), lnt("le trimestre dernier", "ce trimestre", "le trimestre prochain")),
                I18nRelativeUnit.MONTH to RelUnit(oo("mois", "mois"), lnt("le mois dernier", "ce mois-ci", "le mois prochain")),
                I18nRelativeUnit.WEEK to RelUnit(oo("semaine", "semaines"), lnt("la semaine dernière", "cette semaine", "la semaine prochaine")),
                I18nRelativeUnit.DAY to RelUnit(oo("jour", "jours"), mapOf(-2 to "avant-hier", -1 to "hier", 0 to "aujourd’hui", 1 to "demain", 2 to "après-demain")),
                I18nRelativeUnit.HOUR to RelUnit(oo("heure", "heures"), mapOf(0 to "cette heure-ci")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("minute", "minutes"), mapOf(0 to "cette minute-ci")),
                I18nRelativeUnit.SECOND to RelUnit(oo("seconde", "secondes"), mapOf(0 to "maintenant")),
            ),
            "es" to lang(
                "dentro de {0} {u}", "hace {0} {u}",
                I18nRelativeUnit.YEAR to RelUnit(oo("año", "años"), lnt("el año pasado", "este año", "el próximo año")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("trimestre", "trimestres"), lnt("el trimestre pasado", "este trimestre", "el próximo trimestre")),
                I18nRelativeUnit.MONTH to RelUnit(oo("mes", "meses"), lnt("el mes pasado", "este mes", "el próximo mes")),
                I18nRelativeUnit.WEEK to RelUnit(oo("semana", "semanas"), lnt("la semana pasada", "esta semana", "la próxima semana")),
                I18nRelativeUnit.DAY to RelUnit(oo("día", "días"), mapOf(-2 to "anteayer", -1 to "ayer", 0 to "hoy", 1 to "mañana", 2 to "pasado mañana")),
                I18nRelativeUnit.HOUR to RelUnit(oo("hora", "horas"), mapOf(0 to "esta hora")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("minuto", "minutos"), mapOf(0 to "este minuto")),
                I18nRelativeUnit.SECOND to RelUnit(oo("segundo", "segundos"), mapOf(0 to "ahora")),
            ),
            "pt" to lang(
                "em {0} {u}", "há {0} {u}",
                I18nRelativeUnit.YEAR to RelUnit(oo("ano", "anos"), lnt("ano passado", "este ano", "próximo ano")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("trimestre", "trimestres"), lnt("último trimestre", "este trimestre", "próximo trimestre")),
                I18nRelativeUnit.MONTH to RelUnit(oo("mês", "meses"), lnt("mês passado", "este mês", "próximo mês")),
                I18nRelativeUnit.WEEK to RelUnit(oo("semana", "semanas"), lnt("semana passada", "esta semana", "próxima semana")),
                I18nRelativeUnit.DAY to RelUnit(oo("dia", "dias"), mapOf(-2 to "anteontem", -1 to "ontem", 0 to "hoje", 1 to "amanhã", 2 to "depois de amanhã")),
                I18nRelativeUnit.HOUR to RelUnit(oo("hora", "horas"), mapOf(0 to "esta hora")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("minuto", "minutos"), mapOf(0 to "este minuto")),
                I18nRelativeUnit.SECOND to RelUnit(oo("segundo", "segundos"), mapOf(0 to "agora")),
            ),
            "it" to lang(
                "tra {0} {u}", "{0} {u} fa",
                I18nRelativeUnit.YEAR to RelUnit(oo("anno", "anni"), lnt("anno scorso", "quest’anno", "anno prossimo")),
                I18nRelativeUnit.QUARTER to RelUnit(oo("trimestre", "trimestri"), lnt("trimestre scorso", "questo trimestre", "trimestre prossimo")),
                I18nRelativeUnit.MONTH to RelUnit(oo("mese", "mesi"), lnt("mese scorso", "questo mese", "mese prossimo")),
                I18nRelativeUnit.WEEK to RelUnit(oo("settimana", "settimane"), lnt("settimana scorsa", "questa settimana", "settimana prossima")),
                I18nRelativeUnit.DAY to RelUnit(oo("giorno", "giorni"), mapOf(-2 to "l’altro ieri", -1 to "ieri", 0 to "oggi", 1 to "domani", 2 to "dopodomani")),
                I18nRelativeUnit.HOUR to RelUnit(oo("ora", "ore"), mapOf(0 to "quest’ora")),
                I18nRelativeUnit.MINUTE to RelUnit(oo("minuto", "minuti"), mapOf(0 to "questo minuto")),
                I18nRelativeUnit.SECOND to RelUnit(oo("secondo", "secondi"), mapOf(0 to "ora")),
            ),
            "ja" to lang(
                "{0} {u}後", "{0} {u}前",
                I18nRelativeUnit.YEAR to RelUnit(only("年"), lnt("昨年", "今年", "来年")),
                I18nRelativeUnit.QUARTER to RelUnit(only("四半期"), lnt("前四半期", "今四半期", "翌四半期")),
                I18nRelativeUnit.MONTH to RelUnit(only("か月"), lnt("先月", "今月", "来月")),
                I18nRelativeUnit.WEEK to RelUnit(only("週間"), lnt("先週", "今週", "来週")),
                I18nRelativeUnit.DAY to RelUnit(only("日"), mapOf(-2 to "一昨日", -1 to "昨日", 0 to "今日", 1 to "明日", 2 to "明後日")),
                I18nRelativeUnit.HOUR to RelUnit(only("時間"), mapOf(0 to "1 時間以内")),
                I18nRelativeUnit.MINUTE to RelUnit(only("分"), mapOf(0 to "1 分以内")),
                I18nRelativeUnit.SECOND to RelUnit(only("秒"), mapOf(0 to "今")),
            ),
            "zh" to lang(
                "{0}{u}后", "{0}{u}前",
                I18nRelativeUnit.YEAR to RelUnit(only("年"), lnt("去年", "今年", "明年")),
                I18nRelativeUnit.QUARTER to RelUnit(only("个季度"), lnt("上季度", "本季度", "下季度")),
                I18nRelativeUnit.MONTH to RelUnit(only("个月"), lnt("上个月", "本月", "下个月")),
                I18nRelativeUnit.WEEK to RelUnit(only("周"), lnt("上周", "本周", "下周")),
                I18nRelativeUnit.DAY to RelUnit(only("天"), mapOf(-2 to "前天", -1 to "昨天", 0 to "今天", 1 to "明天", 2 to "后天")),
                I18nRelativeUnit.HOUR to RelUnit(only("小时"), mapOf(0 to "这一时间 / 此时")),
                I18nRelativeUnit.MINUTE to RelUnit(only("分钟"), mapOf(0 to "此刻")),
                I18nRelativeUnit.SECOND to RelUnit(only("秒钟"), mapOf(0 to "现在")),
            ),
        )
    }
}
