package ai.shipeasy

import ai.shipeasy.i18n.I18nMessage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-renderer golden vectors for i18n message formatting. The fixture
 * (`src/test/resources/i18n-message-vectors.json`) is copied byte-identically
 * from the shipeasy monorepo's `packages/core/src/i18n/__fixtures__/message-vectors.json`
 * — sdk-ts `i18n.t`, the CDN loader's `window.i18n.t` and every server SDK's
 * `t` must produce exactly `expected` for each case. Never edit the copy.
 */
class I18nMessageVectorsTest {
    private val cases: JsonArray by lazy {
        val text = this::class.java.getResourceAsStream("/i18n-message-vectors.json")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("i18n-message-vectors.json missing from test resources")
        (Json.parseToJsonElement(text) as JsonObject)["cases"] as JsonArray
    }

    /** A JSON value as the Kotlin value a caller would pass in `vars`. */
    private fun value(e: JsonElement): Any? = when (e) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            e.isString -> e.content
            e.booleanOrNull != null -> e.booleanOrNull
            e.content.any { it == '.' || it == 'e' || it == 'E' } -> e.content.toDouble()
            else -> e.content.toLong()
        }
        else -> e.toString()
    }

    @Test
    fun everyVectorRendersExactly() {
        assertEquals(64, cases.size, "vector count drift")
        val failures = mutableListOf<String>()
        for (c in cases) {
            val o = c as JsonObject
            val name = (o["name"] as JsonPrimitive).content
            val message = (o["message"] as JsonPrimitive).content
            val locale = (o["locale"] as JsonPrimitive).content
            val expected = (o["expected"] as JsonPrimitive).content
            val vars = (o["vars"] as JsonObject).mapValues { (_, v) -> value(v) }
            val actual = I18nMessage.format(message, vars, locale)
            if (actual != expected) failures += "$name: expected <$expected> got <$actual>"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}
