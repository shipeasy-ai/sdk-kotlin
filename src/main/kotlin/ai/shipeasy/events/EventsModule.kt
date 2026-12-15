package ai.shipeasy.events

import ai.shipeasy.ClientEventsFeature
import ai.shipeasy.Engine
import ai.shipeasy.EventsFeature
import ai.shipeasy.Log
import ai.shipeasy.ShipeasyClient
import ai.shipeasy.ShipeasyModule
import ai.shipeasy.Wire
import java.time.Instant

/**
 * The events module: `track()` — conversion / metric events sent to `/collect`
 * (private attributes stripped). Fetches nothing.
 *
 * ```kotlin
 * import ai.shipeasy.events.EventsModule
 *
 * configure(apiKey, modules = listOf(EventsModule))
 * Client(user).track("checkout_completed", mapOf("total" to 42))
 * ```
 */
object EventsModule : ShipeasyModule("events") {
    override fun install(engine: Engine): Any = ServerEvents(engine)

    override fun installClient(client: ShipeasyClient): Any = ClientEvents(client)
}

internal class ServerEvents(private val engine: Engine) : EventsFeature {
    override fun track(userId: String, eventName: String, properties: Map<String, Any?>?) {
        if (engine.offline) return
        // Fire-and-forget: an unexpected throwable must never surface to the caller.
        runCatching {
            val safeProps = engine.stripPrivate(properties)
            val event = buildMap<String, Any?> {
                put("type", "metric"); put("event_name", eventName); put("user_id", userId)
                put("ts", Instant.now().toEpochMilli())
                if (!safeProps.isNullOrEmpty()) put("properties", safeProps)
            }
            engine.eventSender(Wire.collectBody(event))
        }.onFailure { Log.error("track('$eventName') failed: ${it.message}") }
    }
}

internal class ClientEvents(private val client: ShipeasyClient) : ClientEventsFeature {
    override fun track(event: String, props: Map<String, Any?>) {
        runCatching {
            val ev = buildMap<String, Any?> {
                put("type", "metric")
                put("event_name", event)
                client.boundUserId?.let { put("user_id", it) }
                put("anonymous_id", client.anonymousId)
                put("ts", System.currentTimeMillis())
                val safe = client.stripPrivate(props)
                if (safe.isNotEmpty()) put("properties", safe)
            }
            client.send(ev)
        }.onFailure { Log.error("ShipeasyClient.track('$event') failed: ${it.message}") }
    }
}
