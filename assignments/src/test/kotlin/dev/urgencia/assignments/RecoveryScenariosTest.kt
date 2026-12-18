package dev.urgencia.assignments

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What has to survive: the budget, the doubt, the protection of the run and the results, across stops and replicas. */
abstract class RecoveryScenariosTest : ServiceScenarios() {
    private fun crashOnSend(id: String, after: Int): Key {
        beds.script(id, *Array<Answer>(after - 1) { Failed })
        beds.onSend(id, { throw Crash() })
        val key = admit(id)
        assertThrows(Crash::class.java) { work(key) }
        assertEquals(after, sends(key).size)
        return key
    }

    @Test
    fun scn025_b6_aStopInTheFirstAttemptLeavesAtMostTwoSends() {
        val key = crashOnSend("op-1", after = 1)
        start()
        assertTrue(operation(key).inFlight)
        assertEquals(1, operation(key).attempts)
        work(key)
        assertEquals(1, sends(key).size, "the lease of the stopped process has not ended")

        beds.script("op-1", Failed, Failed)
        later()
        work(key)
        assertEquals(3, sends(key).size)
        assertEquals(1, sends(key).toSet().size)
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)
        assertEquals(listOf(Ending.INTERRUPTED, Ending.FAILED, Ending.FAILED), endings(key))
    }

    @Test
    fun scn025_b6_aStopInTheThirdAttemptLeavesNoSend() {
        val key = crashOnSend("op-1", after = 3)
        start()
        later()
        work(key)
        assertEquals(3, sends(key).size)
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)
    }

    /** A stop between the calls: the result of the first send is stored, and the second one has not started. */
    @Test
    fun scn025_aStopBetweenCallsKeepsTheBudgetAndTheKey() {
        beds.script("op-1", Failed, Assigned("BOX-1"))
        val key = admit("op-1")
        assertTrue(service.step(key))
        assertEquals(1, operation(key).attempts)
        start()
        work(key)
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 2)
        assertEquals(2, sends(key).size)
        assertEquals(1, sends(key).toSet().size)
    }

    @Test
    fun theAnswerThatArrivesAfterTheLeaseConfirmsWithoutTakingASecondBox() {
        val arrived = CountDownLatch(1)
        val answer = CountDownLatch(1)
        beds.onSend("op-1", { arrived.countDown(); answer.await(20, TimeUnit.SECONDS); Assigned("BOX-1") }, { Failed }, { Failed })
        val key = admit("op-1")
        Executors.newSingleThreadExecutor().use { pool ->
            val slow = pool.submit { work(key) }
            assertTrue(arrived.await(20, TimeUnit.SECONDS))
            later()
            work(key, open())
            assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)
            answer.countDown()
            slow.get(20, TimeUnit.SECONDS)
        }
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 3)
        assertEquals(3, sends(key).size)
        work(key)
        assertEquals(1, urgency.results(key).count { it["status"] == "reserved" })
    }

    @Test
    fun severalWorkersSpendOneBudget() {
        val keys = (1..6).map { "op-$it" }.onEach { beds.script(it, Failed, Failed, Failed) }.map { admit(it, run = "run-$it") }
        val workers = 4
        val gate = CyclicBarrier(workers)
        Executors.newFixedThreadPool(workers).use { pool ->
            List(workers) { open() }.map { replica ->
                pool.submit {
                    gate.await(20, TimeUnit.SECONDS)
                    repeat(60) { keys.forEach { replica.step(it) } }
                }
            }.forEach { it.get(60, TimeUnit.SECONDS) }
        }
        keys.forEach {
            assertEquals(3, sends(it).size)
            assertState(it, Status.PENDING, Resolution.UNCERTAIN, 3)
            assertEquals((1..operation(it).version).toList(), urgency.results(it).map { result -> result["resultVersion"] })
        }
    }

    @Test
    fun theSameOrderAdmittedByTwoReplicasIsOneOperation() {
        val identity = order("op-1")
        val gate = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            List(2) { open() }.map { replica -> pool.submit<Admission> { gate.await(20, TimeUnit.SECONDS); replica.admit(identity) } }
                .forEach { assertTrue(it.get(30, TimeUnit.SECONDS) is Admitted) }
        }
        work(identity.key)
        assertEquals(1, sends(identity.key).size)
        assertEquals(1, store.transaction { store.operations("run-1") }.size)
    }

    @Test
    fun scn036_cb1_twoExhaustedInARowOpenInNormalAndOneInAnOutage() {
        exhaust("op-1")
        assertEquals(listOf(false, 0, 1), circuit().let { listOf(it.open, it.revision, it.streak) })
        // An order that gets an answer in between starts the count again.
        beds.script("op-2", NoCapacity)
        admit("op-2").also { work(it) }
        exhaust("op-3")
        assertFalse(circuit().open)
        val last = exhaust("op-4")
        assertEquals(listOf(true, 1), circuit().let { listOf(it.open, it.revision) })
        assertEquals(listOf(true, 1), urgency.results(last).last().let { listOf(it["circuitOpen"], it["circuitRevision"]) })
        assertNull(urgency.results(last).first()["circuitRevision"])

        service.simulate("run-2", Mode.OFFLINE)
        exhaust("op-5", run = "run-2")
        assertTrue(circuit("run-2").open)
        assertFalse(circuit("run-3").open)
        // Changing the mode does not close an open protection.
        service.simulate("run-2", Mode.SUCCESS)
        assertTrue(circuit("run-2").open)
    }

    @Test
    fun scn036_cb1_theProtectionSurvivesARestartAndIsProbedOnceAfterThirtyRealSeconds() {
        service.simulate("run-1", Mode.OFFLINE)
        beds.onSend("op-held", { exhaust("op-1"); Failed })
        val held = admit("op-held").also { work(it) }
        val exhausted = Key("run-1", "op-1")
        assertEquals(Hold.CIRCUIT_OPEN, operation(held).hold)
        assertState(held, Status.PROCESSING, Resolution.PROCESSING, 1)

        time.pass(Duration.ofMillis(12_300))
        start()
        assertTrue(circuit().open)
        assertEquals(TooSoon(18), service.reconcile(exhausted))
        time.pass(Duration.ofMillis(17_699))
        assertEquals(TooSoon(1), service.reconcile(exhausted))
        assertEquals(0, beds.readings.size)
        time.pass(Duration.ofMillis(1))

        // Two replicas ask at the same moment: one probe reaches the bed system.
        val reading = CountDownLatch(1)
        val asked = CountDownLatch(1)
        beds.reading = { asked.countDown(); reading.await(20, TimeUnit.SECONDS); Listed(emptyList()) }
        Executors.newSingleThreadExecutor().use { pool ->
            val first = pool.submit<Reconciliation> { service.reconcile(exhausted) }
            assertTrue(asked.await(20, TimeUnit.SECONDS))
            assertEquals(ProbeRunning, open().reconcile(exhausted))
            reading.countDown()
            val answered = first.get(20, TimeUnit.SECONDS) as Reconciled
            assertTrue(answered.probed)
            assertEquals(Resolution.UNCERTAIN, answered.operation.resolution)
        }
        assertEquals(1, beds.readings.size)
        assertEquals(listOf(false, 2), circuit().let { listOf(it.open, it.revision) })
        val sent = beds.sends.size

        // The protection closed, but the held order still needs its resume. Then it goes on with its own balance.
        beds.reading = { Listed(emptyList()) }
        later()
        work(held)
        work(exhausted)
        assertEquals(sent, beds.sends.size)
        assertEquals(listOf(false, 2), urgency.results(exhausted).last().let { listOf(it["circuitOpen"], it["circuitRevision"]) })
        urgency.resume()
        later()
        work(held)
        assertState(held, Status.RESERVED, Resolution.CONFIRMED, 2)
        assertEquals(1, sends(held).toSet().size)
        assertEquals(3, sends(exhausted).size)
    }

    /**
     * CA6 after the outage: restore, the verified probe, reconcile and resume come one after the other. Urgencia has to
     * know that the protection closed when the probe answers, not after the next turn of the worker, or the resume
     * that follows still sees it open.
     */
    @Test
    fun scn036_cb1_theProbeThatClosesTheProtectionTellsUrgenciaBeforeItAnswers() {
        service.simulate("run-1", Mode.OFFLINE)
        val key = exhaust("op-1")
        assertEquals(listOf(true, 1), urgency.results(key).last().let { listOf(it["circuitOpen"], it["circuitRevision"]) })
        val told = urgency.results(key).size
        later(Duration.ofSeconds(30))
        beds.reading = { Listed(emptyList()) }

        val answer = service.reconcile(key) as Reconciled
        assertTrue(answer.probed)
        assertEquals(listOf(false, 2), circuit().let { listOf(it.open, it.revision) })
        val closing = urgency.results(key).drop(told)
        assertEquals(
            listOf(listOf(false, 2, answer.operation.version)),
            closing.map { listOf(it["circuitOpen"], it["circuitRevision"], it["resultVersion"]) },
        )
        // The worker finds nothing left to tell.
        later()
        work(key)
        assertEquals(told + 1, urgency.results(key).size)
        assertNull(store.transaction { store.nextNotice(key) })
    }

    @Test
    fun scn036_cb1_aProbeThatFailsWaitsAnotherThirtySeconds() {
        service.simulate("run-1", Mode.OFFLINE)
        val key = exhaust("op-1")
        later(Duration.ofSeconds(30))
        beds.reading = { Unreadable }
        assertEquals(ProbeLost, service.reconcile(key))
        assertEquals(listOf(true, 1), circuit().let { listOf(it.open, it.revision) })
        assertEquals(TooSoon(30), service.reconcile(key))
        assertEquals(1, beds.readings.size)
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)

        // A process that stops in the middle of its probe does not keep the next one waiting for ever.
        later(Duration.ofSeconds(30))
        beds.reading = { throw Crash() }
        assertThrows(Crash::class.java) { service.reconcile(key) }
        beds.reading = { Listed(listOf(Entry("PAC-op-1", "BOX-1"))) }
        start()
        assertEquals(ProbeRunning, service.reconcile(key))
        later()
        assertEquals("BOX-1", (service.reconcile(key) as Reconciled).operation.box)
        assertFalse(circuit().open)
        assertEquals(3, sends(key).size)
    }

    @Test
    fun scn027_d1_afterTwoHoursTheUnambiguousReservationIsRecognisedAndTheDoubtStays() {
        service.simulate("run-1", Mode.OFFLINE)
        beds.script("op-a", Expired, Expired, Expired)
        beds.onSend("op-b", { exhaustWith("op-a"); Expired })
        val b = admit("op-b").also { work(it) }
        val a = Key("run-1", "op-a")
        assertTrue(circuit().open)
        later(Duration.ofHours(1))
        start()
        work(b)
        later(Duration.ofHours(1))
        val sent = beds.sends.size

        beds.reading = { Listed(listOf(Entry("PAC-op-a", "BOX-8"))) }
        val answer = service.reconcile(b) as Reconciled
        assertTrue(answer.probed)
        assertEquals(Resolution.UNCERTAIN, answer.operation.resolution)
        assertEquals("BOX-8", operation(a).box)
        assertNull(operation(b).box)
        work(a)
        work(b)
        assertEquals(1, urgency.results(a).count { it["status"] == "reserved" })
        assertEquals(sent, beds.sends.size, "nothing is sent until someone resumes")
        assertTrue(beds.sends.groupBy { it.key }.values.all { it.size <= Budget.SENDS })
    }

    private fun exhaustWith(id: String) {
        admit(id).also { work(it) }
    }

    @Test
    fun scn009_aResultThatCouldNotBeDeliveredSurvivesTheRestart() {
        val key = admit("op-1")
        beds.onSend("op-1", { urgency.reachable = false; Assigned("BOX-1") })
        work(key)
        start()
        urgency.reachable = true
        later()
        assertEquals(listOf(key), store.transaction { store.due(time.now, 10) })
        work(key)
        assertEquals("BOX-1", urgency.results(key).last()["box"])
        assertEquals(emptyList<Key>(), store.transaction { store.due(time.now, 10) })
        assertEquals(1, sends(key).size)
    }
}
