package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory

/**
 * The scenarios of [EventScenariosTest] over an in-memory store, which also stands in for the database in the
 * tests of the HTTP layer. The store keeps every rule the SQL schema enforces except the unique indexes.
 */
class EventProcessorTest : EventScenariosTest() {
    /** The runs of one session, the last one being the active one. */
    open class Directory {
        private val runs = HashMap<String, MutableList<RunRef>>()

        open fun active(session: String): RunRef? = runs[session]?.lastOrNull()

        /** Every run of the session, the first one first. */
        fun of(session: String): List<RunRef> = runs[session].orEmpty().toList()

        /** Gives the session a new active run, which is its first one if it had none. */
        fun add(session: String, runId: String) {
            val owned = runs.getOrPut(session) { ArrayList() }
            owned.add(RunRef(runId, owned.size + 1))
        }

        /** Remembers the runs now and returns what puts them back, as a failed transaction does. */
        fun checkpoint(): () -> Unit {
            val before = runs.mapValues { ArrayList(it.value) }
            return {
                runs.clear()
                runs.putAll(before)
            }
        }
    }

    /** [directory] says which sessions exist and which run each one acts on. */
    class MemoryStore(val directory: Directory = Directory()) : EventStore {
        private val guard = ReentrantLock()
        private val states = HashMap<String, RunState>()
        private val created = HashMap<String, Instant>()
        private val actions = HashMap<Pair<String, String>, StoredReply>()
        private val received = HashMap<String, MutableList<StoredEvent>>()
        private val released = HashSet<Pair<String, Long>>()
        private val participants = ArrayList<Restorable>()
        private var depth = 0

        /** Something stored next to the events that a failed transaction must leave as it was, as a database would. */
        fun interface Restorable {
            /** Remembers the state now and returns what puts it back. */
            fun checkpoint(): () -> Unit
        }

        fun enlist(participant: Restorable) {
            participants.add(participant)
        }

        /** Whether the run has a row of its own, which only a lock creates. */
        fun has(runId: String): Boolean = runId in states

        // The outermost transaction is the one that rolls back, as with a database where the inner ones join it.
        override fun <T> transaction(work: () -> T): T = guard.withLock {
            if (depth > 0) return@withLock work()
            val before = checkpoint()
            depth++
            try {
                work()
            } catch (failure: Throwable) {
                before()
                throw failure
            } finally {
                depth--
            }
        }

        private fun checkpoint(): () -> Unit {
            val states = HashMap(states)
            val actions = HashMap(actions)
            val received = HashMap(received.mapValues { ArrayList(it.value) })
            val released = HashSet(released)
            val others = participants.map { it.checkpoint() } + directory.checkpoint()
            return {
                this.states.clear()
                this.states.putAll(states)
                this.actions.clear()
                this.actions.putAll(actions)
                this.received.clear()
                this.received.putAll(received)
                this.released.clear()
                this.released.addAll(released)
                others.forEach { it() }
            }
        }

        override fun lockSession(session: String): Boolean = directory.active(session) != null

        override fun activeRun(session: String): RunRef? = directory.active(session)

        // Reading a run that has no state yet answers its origin and stores no state; only the lock creates it. The
        // directory does not date its runs, so the first time this store sees one stands for its creation.
        override fun run(runId: String, now: Instant): RunState =
            states[runId] ?: RunState(runId, 0, RunClock.ORIGIN, created.getOrPut(runId) { now }, 0, 0)

        override fun lock(runId: String, now: Instant): RunState = states.getOrPut(runId) { run(runId, now) }

        override fun save(state: RunState) {
            states[state.runId] = state
        }

        override fun action(session: String, key: String): StoredReply? = actions[session to key]

        override fun record(session: String, key: String, run: RunRef, revision: Int, reply: StoredReply) {
            actions[session to key] = reply
        }

        override fun original(runId: String, eventId: String): StoredEvent? =
            rows(runId).firstOrNull { it.original && it.eventId == eventId }

        override fun lastAccepted(runId: String, patientId: String): StoredEvent? =
            rows(runId).lastOrNull { it.patientId == patientId && it.outcome == Outcome.ACCEPTED }

        override fun occupant(runId: String, box: String): String? =
            rows(runId).firstOrNull { it.box == box && it.holder != null && (runId to it.receipt) !in released }?.visitId

        override fun add(runId: String, event: StoredEvent) {
            received.getOrPut(runId) { ArrayList() }.add(event)
        }

        override fun release(runId: String, visitId: String, receipt: Long) {
            rows(runId).filter { it.visitId == visitId && it.holder != null }.forEach { released.add(runId to it.receipt) }
        }

        override fun events(runId: String, upTo: Long): List<StoredEvent> = rows(runId).filter { it.receipt <= upTo }

        private fun rows(runId: String): List<StoredEvent> = received[runId].orEmpty()
    }

    private val store = MemoryStore()

    override fun open(): EventProcessor = EventProcessor(store, clock)

    override fun enroll(session: String, runId: String) = store.directory.add(session, runId)

    override fun startRun(session: String, runId: String) = store.directory.add(session, runId)

    @Test
    fun theRunIsDatedWithTheClockReadOnceTheSessionIsLockedNotBeforeWaitingForIt() {
        val waiting = object : EventStore by store {
            // Another request held the session while this one waited, so the clock moved on meanwhile.
            override fun lockSession(session: String): Boolean {
                clock.now = clock.now.plusSeconds(5)
                return store.lockSession(session)
            }
        }
        val processor = EventProcessor(waiting, clock)
        val arrived = clock.now

        assertEquals("accepted" to null, outcome(processor.record(session, "key-1", arrival("EV-1", "PAC-1", "10:00"))))

        assertEquals(arrived.plusSeconds(5).toString(), requireNotNull(processor.history(session))["serverTime"])
    }

    @Test
    fun thePrimaryConstructorTakesTheClockOfTheApplicationOrFallsBackToUtc() {
        val withoutClock = StaticListableBeanFactory().getBeanProvider(Clock::class.java)
        val fallback = EventProcessor(store, withoutClock)

        assertEquals("accepted" to null, outcome(fallback.record(session, "key-1", arrival("EV-1", "PAC-1", "10:00"))))
        val confirmed = Instant.parse(requireNotNull(fallback.history(session))["serverTime"] as String)
        assertTrue(Duration.between(confirmed, Instant.now()).abs() < Duration.ofMinutes(5))
    }
}
