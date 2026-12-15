package ai.shipeasy

import ai.shipeasy.i18n.I18nMessage
import ai.shipeasy.i18n.I18nPlurals
import ai.shipeasy.i18n.i18nLabelsOf
import ai.shipeasy.i18n.localeFromProfile

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Server-side i18n (shipeasy ops #743 / #744 / #740 parity): t() with plurals,
// locale(), the locale-bound formatters and the head tags. Vectors ported from
// sdk-ruby spec/shipeasy/i18n_*_spec.rb and sdk-ts i18n-format.test.ts.
class I18nTest {
    private val engines = mutableListOf<Engine>()

    @AfterTest
    fun tearDown() {
        engines.forEach { it.close() }
        resetConfigureForTests()
    }

    /** A network-enabled engine whose strings fetch is served by [serve]. */
    private fun engine(
        profile: String = "en:prod",
        ttl: Long = 60,
        serve: (String, String) -> String,
    ): Engine = Engine(
        apiKey = "sk_server",
        isNetworkEnabled = true,
        disableTelemetry = true,
        disableInternalErrorReporting = true,
        clientKey = "sdk_client_abc",
        profile = profile,
        i18nCacheTtlSeconds = ttl,
    ).also {
        i18nLabelsOf(it)!!.httpGet = serve
        engines += it
    }

    private fun blob(locale: String?, strings: Map<String, String>): String {
        val s = strings.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" }
        return if (locale == null) "{\"strings\":{$s}}" else "{\"locale\":\"$locale\",\"strings\":{$s}}"
    }

    private val ru = mapOf(
        "q.count.one" to "{{count}} вопрос",
        "q.count.few" to "{{count}} вопроса",
        "q.count.many" to "{{count}} вопросов",
        "q.count.other" to "{{count}} вопроса",
    )

    // ---- t() ----

    @Test
    fun picksTheRussianOneFewManyFormByCount() {
        val e = engine("ru:prod") { _, _ -> blob("ru", ru) }
        assertEquals("1 вопрос", e.t("q.count", mapOf("count" to 1)))
        assertEquals("3 вопроса", e.t("q.count", mapOf("count" to 3)))
        assertEquals("5 вопросов", e.t("q.count", mapOf("count" to 5)))
        assertEquals("11 вопросов", e.t("q.count", mapOf("count" to 11)))
        assertEquals("21 вопрос", e.t("q.count", mapOf("count" to 21)))
        assertEquals("1.5 вопроса", e.t("q.count", mapOf("count" to 1.5)))
    }

    @Test
    fun fallsBackToOtherThenBareKeyAndIgnoresNonNumericCount() {
        val e = engine { _, _ -> blob("en", mapOf("a.other" to "{{count}} things", "b" to "{{count}} b")) }
        assertEquals("1 things", e.t("a", mapOf("count" to 1)))
        assertEquals("2 b", e.t("b", mapOf("count" to 2)))
        assertEquals("2 b", e.t("b", mapOf("count" to "2")))
    }

    @Test
    fun expandsIcuPluralBlocksWithTheLocaleRule() {
        val e = engine("ru:prod") { _, _ ->
            blob("ru", mapOf("q" to "У вас {count, plural, =0 {нет вопросов} one {# вопрос} few {# вопроса} many {# вопросов} other {# вопроса}}"))
        }
        assertEquals("У вас нет вопросов", e.t("q", mapOf("count" to 0)))
        assertEquals("У вас 2 вопроса", e.t("q", mapOf("count" to 2)))
        assertEquals("У вас 25 вопросов", e.t("q", mapOf("count" to 25)))
    }

    @Test
    fun interpolatesAndFallsBackToTheKey() {
        val e = engine { _, _ -> blob(null, mapOf("cart.count" to "{{count}} items", "hi" to "Hi {{name}}")) }
        assertEquals("3 items", e.t("cart.count", mapOf("count" to 3)))
        assertEquals("Hi Sam", e.t("hi", mapOf("name" to "Sam")))
        assertEquals("missing.key", e.t("missing.key"))
    }

    @Test
    fun usesTheProfileLanguageWhenTheBlobHasNoLocale() {
        val e = engine("ru:prod") { _, _ -> blob(null, ru) }
        assertEquals("5 вопросов", e.t("q.count", mapOf("count" to 5)))
    }

    @Test
    fun testModeReturnsTheKeyVerbatim() {
        configureForTesting(profile = "ru:prod")
        assertEquals("checkout.cta", t("checkout.cta", mapOf("name" to "Sam")))
        assertEquals("ru", i18nLocale())
        assertEquals("", i18nInlineData())
    }

    @Test
    fun fetchFailureReturnsTheKeyAndNeverThrows() {
        val e = engine { _, _ -> throw RuntimeException("boom") }
        assertEquals("a.b", e.t("a.b", mapOf("count" to 1)))
        assertEquals("en", e.i18nLocale())
        assertEquals("", e.i18nInlineData())
    }

    @Test
    fun noClientKeyFetchesNothing() {
        val e = Engine(apiKey = "sk", isNetworkEnabled = true, disableTelemetry = true, disableInternalErrorReporting = true)
        engines += e
        var calls = 0
        i18nLabelsOf(e)!!.httpGet = { _, _ -> calls++; blob("en", mapOf("k" to "v")) }
        assertEquals("k", e.t("k"))
        assertEquals(0, calls)
    }

    // ---- fallback (sdk-ts i18n.t(key, fallback, vars) / sdk-ruby Shipeasy::I18n.t parity) ----

    @Test
    fun aMissingKeyRendersTheFallbackWithVarsAndPlurals() {
        val e = engine("ru:prod") { _, _ -> blob("ru", ru) }
        assertEquals("Welcome, Sam", e.t("email.subject", "Welcome, {{name}}", mapOf("name" to "Sam")))
        assertEquals(
            "5 вопросов",
            e.t("nope", "{count, plural, one {# вопрос} few {# вопроса} many {# вопросов} other {# вопроса}}", mapOf("count" to 5)),
        )
        // a published key wins over the fallback
        assertEquals("21 вопрос", e.t("q.count", "{{count}} questions", mapOf("count" to 21)))
        // no fallback → the key, as before
        assertEquals("nope", e.t("nope"))
    }

    @Test
    fun anUnfetchableProfileRendersTheFallback() {
        val failing = engine("ru:prod") { _, _ -> throw RuntimeException("cdn down") }
        // locale still comes from the profile, so the ru plural rule applies
        assertEquals("2 штуки", failing.t("k", "{count, plural, one {# штука} few {# штуки} other {# штук}}", mapOf("count" to 2)))
        assertEquals("k", failing.t("k"))
        val noKey = Engine(apiKey = "sk", isNetworkEnabled = true, disableTelemetry = true, disableInternalErrorReporting = true)
        engines += noKey
        assertEquals("Hi Sam", noKey.t("k", "Hi {{name}}", mapOf("name" to "Sam")))
    }

    @Test
    fun testModeReturnsTheKeyEvenWithAFallback() {
        configureForTesting(profile = "ru:prod")
        assertEquals("email.subject", t("email.subject", "Welcome, {{name}}", mapOf("name" to "Sam")))
        assertEquals("email.subject", t("email.subject", mapOf("name" to "Sam")))
    }

    @Test
    fun facadeTakesFallbackThenVarsThenProfile() {
        val e = engine { url, _ ->
            if (url.endsWith("ru%3Aprod")) blob("ru", ru) else blob("en", mapOf())
        }
        installEngineForTests(e)
        assertEquals("5 вопросов", t("q.count", "{{count}} questions", mapOf("count" to 5), "ru:prod"))
        assertEquals("5 questions", t("q.count", "{{count}} questions", mapOf("count" to 5)))
        assertEquals("q.count", t("q.count", mapOf("count" to 5)))
        assertEquals("Hello", t("greeting", "Hello"))
    }

    // ---- ICU message syntax through the public t() ----

    @Test
    fun tRendersSelectAndDateArgumentsInTheProfileLocale() {
        val e = engine { url, _ ->
            if (url.endsWith("de%3Aprod")) {
                blob("de", mapOf("due" to "{who, select, female {Sie} other {Es}} ist fällig am {d, date}"))
            } else {
                blob("en", mapOf("reply" to "{g, select, female {She} male {He} other {They}} replied on {d, date}"))
            }
        }
        installEngineForTests(e)
        val d = "2026-03-05T12:00:00Z"
        assertEquals("She replied on 3/5/2026", t("reply", mapOf("g" to "female", "d" to d)))
        assertEquals("They replied on 3/5/2026", t("reply", mapOf("g" to "robot", "d" to d)))
        assertEquals("Sie ist fällig am 5.3.2026", t("due", null, mapOf("who" to "female", "d" to d), "de:prod"))
        // a java.time value works as well as an ISO string; a bad one stays verbatim
        assertEquals("Es ist fällig am 5.3.2026", t("due", null, mapOf("who" to 1, "d" to java.time.LocalDate.of(2026, 3, 5)), "de:prod"))
        assertEquals("{g, select, female {She} male {He} other {They}} replied on 3/5/2026", t("reply", mapOf("g" to null, "d" to d)))
        assertEquals("They replied on {d, date}", t("reply", mapOf("g" to "x", "d" to "soon")))
        // the fallback goes through the same formatter
        assertEquals("1st place", t("missing", "{n, selectordinal, one {#st} two {#nd} few {#rd} other {#th}} place", mapOf("n" to 1)))
    }

    @Test
    fun aMissingVariableStaysVerbatimAndValuesAreNeverParsed() {
        val e = engine { _, _ -> blob("en", mapOf("hi" to "Hi {{name}}, {n, number, percent} done")) }
        assertEquals("Hi {{name}}, 25% done", e.t("hi", mapOf("n" to 0.25)))
        assertEquals("Hi {x}, {n, number, percent} done", e.t("hi", mapOf("name" to "{x}", "x" to "no")))
    }

    @Test
    fun ordinalRulesCoverTheCardinalLocales() {
        assertEquals("one", I18nPlurals.ordinalCategory("en", 21))
        assertEquals("two", I18nPlurals.ordinalCategory("en", 42))
        assertEquals("few", I18nPlurals.ordinalCategory("en", 3))
        assertEquals("other", I18nPlurals.ordinalCategory("en", 13))
        assertEquals("one", I18nPlurals.ordinalCategory("fr", 1))
        assertEquals("other", I18nPlurals.ordinalCategory("fr", 21))
        assertEquals("many", I18nPlurals.ordinalCategory("it", 8))
        assertEquals("one", I18nPlurals.ordinalCategory("sv", 22))
        assertEquals("few", I18nPlurals.ordinalCategory("ca", 4))
        assertEquals("few", I18nPlurals.ordinalCategory("uk", 23))
        assertEquals("one", I18nPlurals.ordinalCategory("hu", 5))
        assertEquals("other", I18nPlurals.ordinalCategory("ru", 1))
        assertEquals("other", I18nPlurals.ordinalCategory("de", 1))
        assertEquals("other", I18nPlurals.ordinalCategory("en", 1.5))
    }

    // ---- the fetch + cache ----

    @Test
    fun requestsTheStringsEndpointWithThePublicKey() {
        val seen = mutableListOf<Pair<String, String>>()
        val e = engine { url, key -> seen += url to key; blob("ru", mapOf()) }
        e.t("x", profile = "ru:prod")
        assertEquals(
            listOf("https://cdn.shipeasy.ai/sdk/i18n/strings?profile=ru%3Aprod" to "sdk_client_abc"),
            seen,
        )
    }

    @Test
    fun cachesPerProfileForTheTtl() {
        var now = 0L
        val calls = mutableMapOf<String, Int>()
        val e = engine(ttl = 60) { url, _ ->
            calls.merge(url.substringAfter("profile="), 1, Int::plus)
            blob(null, mapOf("k" to "v"))
        }
        i18nLabelsOf(e)!!.clock = { now }
        repeat(5) { e.t("k") }
        e.t("k", profile = "ru:prod")
        assertEquals(mapOf("en%3Aprod" to 1, "ru%3Aprod" to 1), calls)
        now = 59_999
        e.t("k")
        assertEquals(1, calls["en%3Aprod"])
        now = 60_000
        e.t("k")
        assertEquals(2, calls["en%3Aprod"])
    }

    @Test
    fun aFailedRefreshKeepsServingTheLastGoodBlob() {
        var now = 0L
        var fail = false
        val e = engine(ttl = 60) { _, _ ->
            if (fail) throw RuntimeException("cdn down") else blob("en", mapOf("k" to "v"))
        }
        i18nLabelsOf(e)!!.clock = { now }
        assertEquals("v", e.t("k"))
        fail = true
        now = 61_000
        assertEquals("v", e.t("k"))
    }

    // ---- plural table + ICU parser ----

    @Test
    fun leavesMalformedBlocksAndMissingVariablesVerbatim() {
        assertEquals("{n, plural, one {x}", I18nMessage.format("{n, plural, one {x}", mapOf("n" to 1), "en"))
        assertEquals(
            "{n, plural, one {x} other {y}}",
            I18nMessage.format("{n, plural, one {x} other {y}}", emptyMap(), "en"),
        )
        assertEquals(
            "a 3 ms",
            I18nMessage.format(
                "{n, plural, one {a {m, plural, one {# m} other {# ms}}} other {# n}}",
                mapOf("n" to 1, "m" to 3),
                "en",
            ),
        )
    }

    @Test
    fun coversOtherLocaleFamilies() {
        assertEquals("few", I18nPlurals.category("pl", 22))
        assertEquals("many", I18nPlurals.category("pl", 25))
        assertEquals("few", I18nPlurals.category("cs", 3))
        assertEquals("one", I18nPlurals.category("fr", 0))
        assertEquals("two", I18nPlurals.category("ar", 2))
        assertEquals("other", I18nPlurals.category("ja", 1))
        assertEquals("one", I18nPlurals.category("xx-unknown", 1))
        assertEquals("many", I18nPlurals.category("ru:prod", 5))
        assertEquals("one", I18nPlurals.category("en", 1.0))
        assertEquals("other", I18nPlurals.category("en", 1.5))
    }

    // ---- locale ----

    @Test
    fun localeComesFromTheBlobThenTheProfileThenEnglish() {
        val e = engine("ru:prod") { url, _ ->
            if (url.endsWith("marketing")) blob(null, mapOf()) else blob("pt-BR", mapOf())
        }
        assertEquals("pt-BR", e.i18nLocale())
        assertEquals("en", e.i18nLocale("marketing"))
        assertEquals("ru", Engine.forTesting(profile = "ru:prod").also { engines += it }.i18nLocale())
    }

    @Test
    fun localeFromProfileMatchesSdkTs() {
        assertEquals("ru", localeFromProfile("ru:prod"))
        assertEquals("pt-BR", localeFromProfile("pt-BR:staging"))
        assertEquals("zh-Hant", localeFromProfile("zh-Hant:prod"))
        assertEquals(null, localeFromProfile("marketing"))
        assertEquals(null, localeFromProfile(""))
        assertEquals(null, localeFromProfile(null))
    }

    // ---- tags ----

    @Test
    fun scriptTagHonoursPerCallProfileAndHideUntilReady() {
        val e = Engine.forTesting(clientKey = "sdk_client_abc", profile = "en:prod").also { engines += it }
        val tag = e.i18nScriptTag()
        assertTrue(tag.endsWith("></script>"))
        assertFalse(tag.contains("/>"))
        assertTrue(tag.contains("data-profile=\"en:prod\""))
        assertTrue(e.i18nScriptTag(profile = "ru:prod").contains("data-profile=\"ru:prod\""))
        assertFalse(tag.contains("data-hide-until-ready"))
        assertTrue(e.i18nScriptTag(hideUntilReady = true).contains("data-hide-until-ready=\"true\""))
    }

    @Test
    fun headTagsCarryTheSameProfileOnBothHalves() {
        val profiles = mutableListOf<String>()
        val e = engine { url, _ ->
            profiles += url.substringAfter("profile=")
            blob("ru", mapOf("greeting" to "Привет"))
        }
        val head = e.i18nHeadTags("ru:prod") + "\n<script src=\"/bootstrap.js\"></script>"
        assertEquals(listOf("ru%3Aprod"), profiles)
        assertTrue(head.contains("<script id=\"i18n-data\" type=\"application/json\">"))
        assertTrue(head.contains("data-profile=\"ru:prod\""))
        assertFalse(head.contains("data-profile=\"en:prod\""))
        assertEquals(Regex("<script").findAll(head).count(), Regex("</script>").findAll(head).count())
        assertFalse(head.contains("/>"))
        assertTrue(e.i18nHeadTags().contains("data-profile=\"en:prod\""))
    }

    @Test
    fun inlineDataEscapesScriptBreakouts() {
        val e = engine { _, _ ->
            "{\"locale\":\"en\",\"strings\":{\"x\":\"</script><!-- & \u2028\"}}"
        }
        val tag = e.i18nInlineData()
        val body = tag.removePrefix("<script id=\"i18n-data\" type=\"application/json\">").removeSuffix("</script>")
        assertFalse(body.contains("<"))
        assertFalse(body.contains(">"))
        assertFalse(body.contains("&"))
        assertFalse(body.contains("\u2028"))
        assertTrue(body.contains("\\u003c/script\\u003e\\u003c!-- \\u0026 \\u2028"))
    }

    @Test
    fun facadeDelegatesToTheConfiguredEngine() {
        val e = engine("ru:prod") { _, _ -> blob("ru", ru) }
        installEngineForTests(e)
        assertEquals("21 вопрос", t("q.count", mapOf("count" to 21)))
        assertEquals("ru", i18nLocale())
        assertEquals("a и b", i18nFormat().list(listOf("a", "b")))
        assertTrue(i18nHeadTags().contains("i18n-data"))
        assertTrue(i18nInlineData("ru:prod").contains("вопрос"))
    }

    // ---- formatters ----

    private val d = Instant.parse("2026-12-11T12:00:00Z")
    private val utc = ZoneOffset.UTC

    @Test
    fun formatsDatesAndTimesInTheLocale() {
        val f = I18nFormat("ru")
        assertTrue(f.date(d, FormatStyle.FULL, utc).contains("декабря"))
        assertEquals("11.12.2026", f.date(d, zone = utc))
        assertEquals("12/11/2026", I18nFormat("en-US").date(d, zone = utc))
        assertEquals("12:00", f.time(d, zone = utc))
        assertEquals(f.date(d.toEpochMilli(), zone = utc), f.date(d.toString(), zone = utc))
        assertEquals("2026-12-11", f.date(d, zone = utc, pattern = "yyyy-MM-dd"))
    }

    @Test
    fun formatsNumbersCurrencyAndListsInTheLocale() {
        val f = I18nFormat("ru")
        assertEquals(java.text.NumberFormat.getNumberInstance(Locale("ru")).format(1234567.5), f.number(1234567.5))
        assertEquals("1,234,567.5", I18nFormat("en").number(1234567.5))
        assertEquals("1.23", I18nFormat("en").number(1.2345, maxFractionDigits = 2))
        val eur = f.currency(10, "EUR")
        assertTrue(eur.contains("10,00") && eur.contains("€"), eur)
        assertEquals("$10.00", I18nFormat("en-US").currency(10, "USD"))
        assertEquals("портале пациента и email", f.list(listOf("портале пациента", "email")))
        assertEquals("a или b", f.list(linkedSetOf("a", "b"), I18nListType.DISJUNCTION))
        assertEquals("a, b и c", f.list(listOf("a", "b", "c")))
        assertEquals("a, b, and c", I18nFormat("en").list(listOf("a", "b", "c")))
        assertEquals("a, b and c", I18nFormat("en-GB").list(listOf("a", "b", "c")))
        assertEquals("a, b, c", I18nFormat("en").list(listOf("a", "b", "c"), I18nListType.UNIT))
    }

    @Test
    fun formatsRelativeTimeFromADateOrAnAmount() {
        val f = I18nFormat("ru")
        val now = d.toEpochMilli()
        val day = 24 * 3600 * 1000L
        assertEquals("в прошлом месяце", f.relative(now - 31 * day, now))
        assertEquals("3 дня назад", f.relative(now - 3 * day, now))
        assertEquals("через 2 часа", f.relative(now + 2 * 3600 * 1000L, now))
        assertEquals("сейчас", f.relative(now, now))
        assertEquals("вчера", f.relative(-1, I18nRelativeUnit.DAY))
        assertEquals("1 день назад", f.relative(-1, I18nRelativeUnit.DAY, I18nNumeric.ALWAYS))
        val en = I18nFormat("en")
        assertEquals("yesterday", en.relative(-1, I18nRelativeUnit.DAY))
        assertEquals("3 days ago", en.relative(-3, I18nRelativeUnit.DAY))
        assertEquals("in 1 hour", en.relative(1, I18nRelativeUnit.HOUR))
        assertEquals("in 5 minutes", en.relative(d.plusSeconds(300), d))
        // unknown locale → English phrasing
        assertEquals("2 weeks ago", I18nFormat("xx").relative(-2, I18nRelativeUnit.WEEK))
    }

    @Test
    fun followsALocaleChangeOnTheNextCall() {
        var locale = "ru"
        val f = I18nFormat { locale }
        assertEquals("a и b", f.list(listOf("a", "b")))
        locale = "en"
        assertEquals("a and b", f.list(listOf("a", "b")))
    }

    @Test
    fun neverThrowsOnBadInput() {
        val f = I18nFormat("ru")
        assertEquals("Invalid Date", f.date("not a date"))
        assertEquals("Invalid Date", f.date(null))
        assertEquals("Invalid Date", f.time(Any()))
        assertEquals("Invalid Date", f.relative("not a date"))
        assertEquals("Invalid Date", f.date(d, pattern = "{{bad pattern"))
        assertTrue(f.currency(10, "NOT_A_CODE").endsWith(" NOT_A_CODE"))
        val bad = I18nFormat("not_a_locale!")
        bad.number(1)
        bad.date(d)
        bad.list(listOf("a", "b"))
        val throwing = I18nFormat { throw IllegalStateException("no locale") }
        assertEquals(java.text.NumberFormat.getNumberInstance(Locale.getDefault()).format(1.5), throwing.number(1.5))
    }
}
