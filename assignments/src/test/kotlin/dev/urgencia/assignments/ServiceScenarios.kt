package dev.urgencia.assignments

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** What the scenarios share: one service over a storage that outlives it, and the two systems it talks to. */
abstract class ServiceScenarios {
    protected val time = TestTime()
    protected val beds = FakeBeds()
    protected val urgency = FakeUrgency()
    protected lateinit var store: AssignmentStore
    protected lateinit var service: Assignments

    /** New connections over the same stored data, as a process that starts again has. */
    protected abstract fun connect(): AssignmentStore

    protected fun start() {
        store = connect()
        service = open()
    }

    /** A second process over the same storage, or the same one after a restart: it remembers nothing but what is stored. */
    protected fun open(): Assignments = Assignments(store, beds, urgency, Resilience4jCircuitBreaker(time, time), time)

    protected fun order(id: String, patient: String = "PAC-$id", run: String = "run-1") = urgency.register(Identity(run, id, "visit-$id", patient))

    protected fun admit(id: String, patient: String = "PAC-$id", run: String = "run-1"): Key =
        order(id, patient, run).also { assertTrue(service.admit(it) is Admitted) }.key

    /** Works until the operation waits for someone or ends. */
    protected fun work(key: Key, with: Assignments = service) {
        repeat(40) { if (!with.step(key)) return }
        throw AssertionError("the operation never rests")
    }

    /** Lets the waits between questions pass, which is also more than any lease. */
    protected fun later(time: Duration = Duration.ofSeconds(20)) = this.time.pass(time)

    protected fun operation(key: Key): Operation = requireNotNull(service.find(key))

    protected fun sends(key: Key): List<Identity> = beds.sends.filter { it.key == key }

    protected fun circuit(run: String = "run-1"): Circuit = store.transaction { store.lock(run) }

    protected fun endings(key: Key): List<Ending?> = store.transaction { store.attempts(key) }

    protected fun assertState(key: Key, status: Status, resolution: Resolution, attempts: Int) {
        val found = operation(key)
        assertEquals(listOf(status, resolution, attempts), listOf(found.status, found.resolution, found.attempts))
    }

    /** Exhausts an operation with three failures. */
    protected fun exhaust(id: String, run: String = "run-1"): Key {
        beds.script(id, Failed, Failed, Failed)
        return admit(id, run = run).also { work(it) }
    }
}
