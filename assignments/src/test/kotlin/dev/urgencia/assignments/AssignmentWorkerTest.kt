package dev.urgencia.assignments

import java.time.Clock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException

/** The loop that moves the orders without anybody asking, in real time. */
@Tag("assignment")
class AssignmentWorkerTest {
    private val clock = Clock.systemUTC()
    private val beds = FakeBeds()
    private val urgency = FakeUrgency()
    private val memory = MemoryAssignmentStore()
    private var worker: AssignmentWorker? = null

    private fun run(store: AssignmentStore = memory, width: Int = 8): Assignments {
        val service = Assignments(store, beds, urgency, Resilience4jCircuitBreaker(clock) { System.nanoTime() }, clock)
        worker = AssignmentWorker(service, store, clock, width).apply { start() }
        return service
    }

    private fun Assignments.order(id: String): Key {
        val identity = urgency.register(Identity("run-1", id, "visit-$id", "PAC-$id"))
        assertTrue(admit(identity) is Admitted)
        return identity.key
    }

    private fun Assignments.reserved(key: Key) = find(key)?.status == Status.RESERVED

    @AfterEach
    fun stop() {
        worker?.stop()
    }

    @Test
    fun everyAdmittedOrderGoesOnByItself() {
        val service = run()
        assertTrue(worker!!.isRunning)
        beds.script("op-2", Failed, Failed)
        val keys = listOf("op-1", "op-2", "op-3").map { service.order(it) }
        await().atMost(Duration.ofSeconds(10)).until { keys.all { service.reserved(it) } }
        await().atMost(Duration.ofSeconds(10)).until { keys.all { key -> urgency.results(key).last()["status"] == "reserved" } }
        assertEquals(listOf(1, 3, 1), keys.map { key -> beds.sends.count { it.key == key } })
    }

    @Test
    fun aSlowOrderDoesNotStopTheOthersAndAStopWaitsForIt() {
        val service = run()
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        beds.onSend("op-slow", { sent.countDown(); answer.await(5, TimeUnit.SECONDS); Assigned("BOX-9") })
        val slow = service.order("op-slow")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        val quick = service.order("op-quick")
        await().atMost(Duration.ofSeconds(5)).until { service.reserved(quick) }
        assertEquals(Status.PROCESSING, service.find(slow)?.status)
        Thread.startVirtualThread { Thread.sleep(300); answer.countDown() }
        worker!!.stop()
        assertFalse(worker!!.isRunning)
        assertTrue(service.reserved(slow), "the answer that was on its way is stored before the process ends")
        assertEquals(1, beds.sends.count { it.key == slow })
    }

    @Test
    fun aFailureOfTheStorageDoesNotEndTheLoop() {
        val failures = AtomicInteger(3)
        val unstable = object : AssignmentStore by memory {
            override fun due(now: java.time.Instant, limit: Int): List<Key> {
                if (failures.getAndDecrement() > 0) throw DataAccessResourceFailureException("down")
                return memory.due(now, limit)
            }
        }
        val service = run(unstable)
        val key = service.order("op-1")
        await().atMost(Duration.ofSeconds(10)).until { service.reserved(key) }
        assertTrue(failures.get() < 0)
    }

    @Test
    fun theWidthLimitsTheSendsAtTheSameTime() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        val service = run(width = 2)
        val keys = (1..6).map { number ->
            beds.onSend("op-$number", {
                most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                Thread.sleep(60)
                now.decrementAndGet()
                Assigned("BOX-$number")
            })
            service.order("op-$number")
        }
        await().atMost(Duration.ofSeconds(10)).until { keys.all { service.reserved(it) } }
        assertTrue(most.get() in 1..2, "${most.get()} at once")
    }
}
