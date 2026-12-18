package dev.urgencia.app

import java.time.Instant
import java.util.UUID
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.kafka.support.Acknowledgment

/**
 * The listener over the in-memory store: the offset is acknowledged after the data transaction has committed and
 * never before, so whatever stops in between leaves the message to be delivered again, which changes nothing.
 */
@OptIn(RequiresOwnedRun::class)
class KafkaEventListenerTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val store = EventProcessorTest.MemoryStore()
    private val sessions = KafkaRunSessions(clock)
    private val order = ArrayList<String>()
    private var failures = 0

    // Reports each transaction that ends, whether it is the one of the intake or the processor joined to it.
    private val observed = object : EventStore by store {
        override fun <T> transaction(work: () -> T): T = store.transaction(work).also { order += "commit" }

        override fun record(session: String, key: String, run: RunRef, revision: Int, reply: StoredReply) {
            if (failures > 0) {
                failures--
                throw IllegalStateException("the database went away")
            }
            store.record(session, key, run, revision, reply)
        }
    }
    private val processor = EventProcessor(observed, clock)
    private val listener = KafkaEventListener(KafkaEventIntake(processor, observed, sessions, clock))
    private var acknowledged = 0
    private var storedAtAcknowledgment = emptyList<String>()

    private val acknowledgment = Acknowledgment {
        order += "ack"
        acknowledged++
        storedAtAcknowledgment = store.events("run-a", Long.MAX_VALUE).map { it.eventId }
    }

    private fun enroll(run: String) {
        val session = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)
        store.directory.add(session, run)
        sessions.enroll(run, session)
    }

    private fun record(run: String?, body: String?, vararg keys: String?, offset: Long = 0): ConsumerRecord<String?, ByteArray?> {
        val record = ConsumerRecord<String?, ByteArray?>("urgency.events", 0, offset, run, body?.toByteArray())
        keys.forEach { record.headers().add("Idempotency-Key", it?.toByteArray()) }
        return record
    }

    /** A record whose receipt is the given bytes, which a producer may send in any encoding. */
    private fun recordWithReceipt(run: String, body: String, receipt: ByteArray, offset: Long = 0): ConsumerRecord<String?, ByteArray?> {
        val record = ConsumerRecord<String?, ByteArray?>("urgency.events", 0, offset, run, body.toByteArray())
        record.headers().add("Idempotency-Key", receipt)
        return record
    }

    private fun history(run: String) = processor.historyOfRun(run)

    @Test
    fun scn012_theOffsetIsAcknowledgedOnlyAfterTheDataTransactionHasCommitted() {
        enroll("run-a")

        listener.on(record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1"), acknowledgment)

        assertEquals(1, acknowledged)
        assertEquals(listOf("EV-1"), storedAtAcknowledgment)
        assertEquals("ack", order.last())
        assertEquals(1, order.count { it == "ack" })
        assertEquals(true, order.dropLast(1).isNotEmpty() && order.dropLast(1).all { it == "commit" })
    }

    @Test
    fun scn012_aCrashAfterTheCommitAndBeforeTheAcknowledgmentRedeliversWithoutNewEffects() {
        enroll("run-a")
        val delivery = record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1")
        val crashing = Acknowledgment { throw IllegalStateException("the consumer stopped before the offset was committed") }

        assertThrows(IllegalStateException::class.java) { listener.on(delivery, crashing) }
        val committed = history("run-a")
        listener.on(delivery, acknowledgment)

        assertEquals(1, acknowledged)
        assertEquals(committed, history("run-a"))
        assertEquals(listOf("EV-1"), storedAtAcknowledgment)
    }

    @Test
    fun scn012_aStorageFailureLeavesTheOffsetUnacknowledgedAndTheRetryAppliesTheMessage() {
        enroll("run-a")
        val delivery = record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1")
        failures = 1

        assertThrows(IllegalStateException::class.java) { listener.on(delivery, acknowledgment) }
        assertEquals(0, acknowledged)
        assertEquals(emptyList<StoredEvent>(), store.events("run-a", Long.MAX_VALUE))

        listener.on(delivery, acknowledgment)

        assertEquals(1, acknowledged)
        assertEquals(listOf("EV-1"), storedAtAcknowledgment)
    }

    @Test
    fun scn004_aMessageThatIsSetAsideIsAcknowledgedSoThePartitionKeepsMoving() {
        enroll("run-a")

        listener.on(record("run-a", "not json", "rcpt-1", offset = 0), acknowledgment)
        listener.on(record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-2", offset = 1), acknowledgment)

        assertEquals(2, acknowledged)
        assertEquals(listOf("EV-1"), storedAtAcknowledgment)
    }

    @Test
    fun scn004_theKeyOfTheRecordIsTheRunAndNoOtherRunSeesTheMessage() {
        enroll("run-a")
        enroll("run-b")

        listener.on(record("run-b", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1"), acknowledgment)

        assertEquals(emptyList<StoredEvent>(), store.events("run-a", Long.MAX_VALUE))
        assertEquals(listOf("EV-1"), store.events("run-b", Long.MAX_VALUE).map { it.eventId })
    }

    @Test
    fun scn003_aRecordWithNoReceiptOrWithSeveralOrWithAnEmptyOneIsSetAsideAndAcknowledged() {
        enroll("run-a")
        val body = KafkaEvents.arrival("EV-1", "PAC-1", "10:00")

        listener.on(record("run-a", body), acknowledgment)
        listener.on(record("run-a", body, "rcpt-1", "rcpt-2"), acknowledgment)
        listener.on(record("run-a", body, null), acknowledgment)
        listener.on(record(null, body, "rcpt-1"), acknowledgment)
        listener.on(record("run-a", null, "rcpt-1"), acknowledgment)

        assertEquals(5, acknowledged)
        assertEquals(emptyList<StoredEvent>(), store.events("run-a", Long.MAX_VALUE))
    }

    @Test
    fun scn003_aReplyThatIsNotAnAcceptanceIsAcknowledgedToo() {
        enroll("run-a")
        listener.on(record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1"), acknowledgment)

        listener.on(record("run-a", KafkaEvents.arrival("EV-9", "PAC-9", "10:30"), "rcpt-1"), acknowledgment)
        listener.on(record("run-a", KafkaEvents.discharge("EV-2", "PAC-1", "10:40"), "rcpt-2"), acknowledgment)

        assertEquals(3, acknowledged)
        assertEquals(listOf("EV-1", "EV-2"), store.events("run-a", Long.MAX_VALUE).map { it.eventId })
    }

    @Test
    fun scn003_aMessageForASessionThatExpiredIsSetAsideAndAcknowledgedSoItIsNotRetried() {
        val start = clock.now
        enroll("run-a")
        clock.now = start.plusSeconds(3_600)

        listener.on(record("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1"), acknowledgment)

        assertEquals(1, acknowledged)
        assertEquals(emptyList<StoredEvent>(), store.events("run-a", Long.MAX_VALUE))
    }

    @Test
    fun scn003_theBytesOfTheReceiptAreReadAsLatin1LikeTheHeaderOfAnHttpRequest() {
        enroll("run-a")
        val utf8Accent = byteArrayOf(0x63, 0xc3.toByte(), 0xa9.toByte())

        listener.on(recordWithReceipt("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), utf8Accent), acknowledgment)

        assertEquals(1, acknowledged)
        assertNotNull(store.action(sessions.digestOf("run-a"), "c\u00c3\u00a9"))
        assertNull(store.action(sessions.digestOf("run-a"), "c\u00e9"))
    }

    @Test
    fun scn003_twoReceiptsThatAreNotUtf8AndDifferInOneByteAreTwoReceiptsNotOne() {
        enroll("run-a")
        val first = byteArrayOf(0x61, 0xff.toByte())
        val second = byteArrayOf(0x61, 0xfe.toByte())

        listener.on(recordWithReceipt("run-a", KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), first, offset = 0), acknowledgment)
        listener.on(recordWithReceipt("run-a", KafkaEvents.triage("EV-2", "PAC-1", "10:05"), second, offset = 1), acknowledgment)

        assertEquals(2, acknowledged)
        assertEquals(listOf("EV-1", "EV-2"), store.events("run-a", Long.MAX_VALUE).map { it.eventId })
    }
}
