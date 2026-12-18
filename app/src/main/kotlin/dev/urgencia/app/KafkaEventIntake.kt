package dev.urgencia.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Clock
import dev.urgencia.app.Intake.Isolated
import dev.urgencia.app.Intake.Processed

/**
 * One message of the events topic as the consumer hands it over: the run it names (the key of the record), the
 * values of its `Idempotency-Key` header, which is the identity of the reception, and its body.
 */
class EventMessage(val runId: String?, val keys: List<String?>, val body: ByteArray?)

/** What became of a message that reached the intake. */
sealed interface Intake {
    /** The message went through the event processor, and [reply] is what HTTP would have answered. */
    class Processed(val reply: Reply) : Intake

    /** The message cannot be applied now or ever. It is set aside under [code] and the messages behind it go on. */
    class Isolated(val code: String) : Intake
}

/** Finds the session that owns a run and keeps it locked until the transaction ends, as the routes of HTTP do. */
fun interface RunSessions {
    fun lockOwnerOf(runId: String): StoredSession?
}

/**
 * The entry of the events topic. It asks of a message what the HTTP route asks of a request (the same key, the same
 * body limit, the same reading of the event) and gives the event to the same [EventProcessor], so a message and a
 * request that carry the same event have the same effects. The key of the reception is the idempotency key of the
 * session: a redelivery finds the reply stored the first time and changes nothing.
 *
 * The session of the run must be active by the rule of [Sessions.isActive], which HTTP applies to every request. A
 * message does not count as activity of the session. Nothing here echoes a message: what cannot be read is reported by
 * a code, never by its content.
 */
class KafkaEventIntake(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val runs: RunSessions,
    private val clock: Clock,
    private val maxBody: Long = DEFAULT_MAX_BODY,
) {
    fun receive(message: EventMessage): Intake {
        val runId = OrderRoutes.identifier(message.runId) ?: return Isolated("run_required")
        val key = message.keys.singleOrNull()?.takeIf { isReceipt(it) } ?: return Isolated("idempotency_key_required")
        val bytes = message.body ?: return Isolated("malformed_body")
        if (bytes.size > maxBody) return Isolated("payload_too_large")
        val fields = utf8(bytes)?.let(EventInput::fields) ?: return Isolated("malformed_body")
        val event = EventInput.event(fields) ?: return Isolated("invalid_event")
        return store.transaction {
            val owner = runs.lockOwnerOf(runId) ?: return@transaction Isolated("run_not_found")
            // HTTP answers 401 to every request of a session that is no longer active, so a message is not applied to
            // one either, not even a redelivery. The rule is the one of the sessions, and the message does not renew
            // the session: only what a person does over HTTP keeps it alive.
            if (!Sessions.isActive(owner, clock.instant())) return@transaction Isolated("session_expired")
            val session = owner.digest
            // The run must be the one its session acts on, as the route of HTTP applies the event to that run. A key
            // that the session already holds is answered from its record, whichever run is active now.
            if (store.action(session, key) == null && store.activeRun(session)?.runId != runId) return@transaction Isolated("run_not_active")
            Processed(processor.record(session, key, event))
        }
    }

    // What the header of a request may hold: one to 256 characters, and no control character but the tab.
    private fun isReceipt(key: String): Boolean = key.length in 1..256 && key.none { it < ' ' && it != '\t' || it == '\u007f' }

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private companion object {
        /** The limit of the body of a request: 16 KiB. */
        const val DEFAULT_MAX_BODY = 16_384L
    }
}
