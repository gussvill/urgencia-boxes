package dev.urgencia.app

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** The import of a JSONL file into a new replay run, and the evidence that run keeps. */
@Component
class ReplayService(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val clock: Clock,
) {
    @Autowired
    constructor(
        processor: EventProcessor,
        store: EventStore,
        queue: ObjectProvider<QueueRecorder>,
        clocks: ObjectProvider<Clock>,
    ) : this(processor, store, queue.getIfAvailable { QueueRecorder.NONE }, clocks.getIfAvailable { Clock.systemUTC() })

    private val json = JsonMapper()

    /** The events of a file that passed every check, with the digest of its bytes. */
    private class Parsed(val events: List<IncomingEvent>, val sha256: String, val lines: Int)

    private class Rejected(val reply: Reply) : RuntimeException()

    /** Null when [bytes] is a file that can be imported, and the refusal that explains it otherwise. */
    fun check(bytes: ByteArray): Reply? = try {
        parse(bytes)
        null
    } catch (rejected: Rejected) {
        rejected.reply
    }

    /** Checks the file, then reads it into the empty run [runId] as a replay. A refused file changes nothing. */
    fun import(runId: String, bytes: ByteArray): Reply = try {
        val file = parse(bytes)
        when (val code = processor.replay(runId, file.sha256, file.lines, file.events)) {
            null -> Reply(202, json.writeValueAsString(mapOf("runId" to runId)))
            "run_not_empty" -> failure(409, code)
            else -> failure(422, code)
        }
    } catch (rejected: Rejected) {
        rejected.reply
    }

    /**
     * The evidence of an imported run: its totals, its two cuts and the projections of its last revision, which
     * share one runId and one revision. A run that was not imported has none.
     */
    fun evidence(runId: String): Reply = store.transaction {
        val profile = queue.profile(runId)
        if (profile == null || profile.mode != RunMode.REPLAY || profile.source != SOURCE) return@transaction failure(404, "evidence_not_found")
        val state = store.run(runId, clock.instant().truncatedTo(ChronoUnit.MICROS))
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
        Reply(200, json.writeValueAsString(document))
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
        // A file whose dates leave the limits of the clock is refused whole, before any run changes.
        var latest = RunClock.ORIGIN
        for (event in events) {
            if (event.at > RunClock.ORIGIN + RunClock.HORIZON) throw Rejected(failure(422, "clock_horizon_exceeded"))
            if (event.at > latest && Duration.between(latest, event.at) > RunClock.MAX_ADVANCE) {
                throw Rejected(failure(422, "clock_advance_exceeded"))
            }
            latest = maxOf(latest, event.at)
        }
        return Parsed(events, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), lines.size)
    }

    private fun failure(status: Int, code: String) = Reply(status, json.writeValueAsString(mapOf("code" to code)))

    private companion object {
        const val SOURCE = "import"
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_LINES = 5000
    }
}
