package dev.urgencia.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** The evidence a run keeps for the session that owns it: null when the run keeps none, which is every run but a replay. */
fun interface RunEvidence {
    /** The caller must know that the run is the session's own: nothing here checks whose it is. */
    @RequiresOwnedRun
    fun of(runId: String): Map<String, Any?>?
}

/** The import of a JSONL file into a new replay run, and the evidence that run keeps. */
@Component
class ReplayService(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val clock: Clock,
    private val opening: RunOpening,
) : RunEvidence {
    @Autowired
    constructor(
        processor: EventProcessor,
        store: EventStore,
        queue: ObjectProvider<QueueRecorder>,
        clocks: ObjectProvider<Clock>,
        opening: RunOpening,
    ) : this(processor, store, queue.getIfAvailable { QueueRecorder.NONE }, clocks.getIfAvailable { Clock.systemUTC() }, opening)

    private val json = JsonMapper()

    /** The events of a file that passed every check, with the digest of its bytes. */
    private class Parsed(val events: List<IncomingEvent>, val sha256: String, val lines: Int)

    private class Rejected(val reply: Reply) : RuntimeException()

    /**
     * Opens another run for [session] and reads [bytes] into it as a replay, all in one transaction. A file that is
     * refused, at any row, leaves no run behind and changes nothing the opening did, such as the active run of the
     * session. The answer is stored under [key]: the same file under the same key answers the same and opens no run
     * again, and another file under that key is a conflict.
     */
    fun import(session: String, key: String, bytes: ByteArray): Reply = try {
        val file = parse(bytes)
        store.transaction {
            if (!store.lockSession(session)) throw Rejected(failure(401, "session_required"))
            val digest = digest(file.sha256)
            val earlier = store.action(session, key)
            when {
                earlier == null -> apply(session, key, digest, file)
                earlier.digest == digest -> Reply(earlier.status, earlier.body)
                else -> failure(409, "idempotency_conflict")
            }
        }
    } catch (rejected: Rejected) {
        rejected.reply
    }

    private fun apply(session: String, key: String, digest: String, file: Parsed): Reply {
        val opened = opening.open(session)
        when (val code = processor.replay(opened.runId, file.sha256, file.lines, file.events)) {
            null -> Unit
            "run_not_empty" -> throw Rejected(failure(409, code))
            else -> throw Rejected(failure(422, code))
        }
        val reply = Reply(202, json.writeValueAsString(mapOf("runId" to opened.runId)))
        val revision = store.run(opened.runId, now()).revision
        store.record(session, key, opened, revision, StoredReply(digest, reply.status, reply.body))
        return reply
    }

    /**
     * The evidence of an imported run: its totals, its two cuts and the projections of its last revision, which
     * share one runId and one revision. A run that was not imported has none.
     */
    @RequiresOwnedRun
    override fun of(runId: String): Map<String, Any?>? = store.transaction {
        val profile = queue.profile(runId)
        if (profile == null || profile.mode != RunMode.REPLAY || profile.source != SOURCE) return@transaction null
        val state = store.run(runId, now())
        val events = store.events(runId, state.receipts)
        val records = queue.records(runId)
        val expected = profile.lines ?: 0
        val snapshots = queue.snapshots(runId).mapValues { json.readValue(it.value, Map::class.java) }
        val document = linkedMapOf<String, Any?>(
            "runId" to runId,
            "status" to if (events.size == expected) "passed" else "failed",
            "revision" to state.revision,
            "accepted" to events.count { it.outcome == Outcome.ACCEPTED },
            "duplicates" to events.count { it.outcome == Outcome.DUPLICATE },
            "rejected" to events.count { it.outcome == Outcome.REJECTED },
            "queue" to QueueView.queue(state, events, records, RunMode.REPLAY),
            "alerts" to QueueView.alerts(state, records, RunMode.REPLAY),
            "history" to QueueView.history(state, events, records),
            "lines" to events.map {
                linkedMapOf("line" to it.receipt, "eventId" to it.eventId, "outcome" to it.outcome.wire, "reason" to it.reason)
            },
            "source" to SOURCE,
            "mode" to RunMode.REPLAY.wire,
            "snapshots" to linkedMapOf("noon" to snapshots["noon"], "final" to snapshots["final"]),
            "inputSha256" to profile.inputSha256,
            "checks" to listOf(
                linkedMapOf("name" to "rows", "passed" to (events.size == expected), "expected" to "$expected", "observed" to "${events.size}"),
            ),
        )
        document
    }

    private fun parse(bytes: ByteArray): Parsed {
        if (bytes.size > MAX_BYTES) throw Rejected(failure(413, "payload_too_large"))
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw Rejected(failure(400, "malformed_body"))
        }
        val lines = text.split('\n').let { if (it.last().isEmpty()) it.dropLast(1) else it }.map { it.removeSuffix("\r") }
        if (lines.isEmpty() || lines.size > MAX_LINES) throw Rejected(failure(422, "invalid_import"))
        val events = lines.map { line ->
            JsonlEventAdapter.normalizeLine(line)?.let(EventInput::event) ?: throw Rejected(failure(422, "invalid_import"))
        }
        return Parsed(events, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), lines.size)
    }

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun digest(sha256: String): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest("POST /api/v1/imports $sha256".toByteArray()),
    )

    private fun failure(status: Int, code: String) = Reply(status, json.writeValueAsString(mapOf("code" to code)))

    private companion object {
        const val SOURCE = "import"
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_LINES = 5000
    }
}
