package ai.shipeasy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * JSON <-> plain Kotlin values (Map / List / String / Long / Double / Boolean /
 * null) for the wire: the blobs core and the modules read, and the `/collect`
 * bodies they send. One codec so every module decodes a blob the same way.
 */
internal object Wire {
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to toJson(vv) })
        is List<*> -> JsonArray(v.map { toJson(it) })
        else -> JsonPrimitive(v.toString())
    }

    fun fromJson(e: JsonElement?): Any? = when (e) {
        null, is JsonNull -> null
        is JsonPrimitive -> when {
            e.isString -> e.contentOrNull
            e.contentOrNull?.lowercase() == "true" -> true
            e.contentOrNull?.lowercase() == "false" -> false
            e.longOrNull != null -> e.longOrNull
            e.doubleOrNull != null -> e.doubleOrNull
            else -> e.contentOrNull
        }
        is JsonObject -> e.mapValues { fromJson(it.value) }
        is JsonArray -> e.map { fromJson(it) }
    }

    fun encode(v: Any?): String = json.encodeToString(JsonElement.serializer(), toJson(v))

    fun encodeBytes(v: Any?): ByteArray = encode(v).toByteArray()

    @Suppress("UNCHECKED_CAST")
    fun decodeObject(body: String): Map<String, Any?>? = fromJson(json.parseToJsonElement(body)) as? Map<String, Any?>

    /** A `/collect` body carrying one event. */
    fun collectBody(event: Map<String, Any?>): ByteArray = encodeBytes(mapOf("events" to listOf(event)))
}
