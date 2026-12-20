package dev.urgencia.assignments

import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What one order may do: its budget, its key, its holder and its doubts. Every criterion names its scenario. */
abstract class AssignmentScenariosTest : ServiceScenarios() {
    /** The storage under test, where a change can land just before the next lock is granted, as another transaction would. */
    private class Interleaved(private val inner: AssignmentStore) : AssignmentStore by inner {
        var beforeLock: () -> Unit = {}

        override fun lock(runId: String): Circuit {
            val change = beforeLock
            beforeLock = {}
            change()
            return inner.lock(runId)
        }
    }

    /** A reading that fails is not a reading: the doubt is read again later, and nothing is sent before. */
    @Test
    fun aReadingThatFailsBeforeASendSendsNothingUntilOneSucceeds() {
        beds.script("op-1", Expired, Expired, Expired)
        val key = admit("op-1")
        beds.reading = { Unreadable }
        work(key)
        assertEquals(1, sends(key).size, "the doubt is read before another send")
        assertTrue(operation(key).verify)
        assertState(key, Status.PROCESSING, Resolution.UNCERTAIN, 1)
        later()
        work(key)
        assertEquals(1, sends(key).size)
        assertEquals(2, beds.readings.size)

        beds.reading = { Listed(emptyList()) }
        later()
        work(key)
        assertEquals(3, sends(key).size, "the same key, and no fourth send")
        assertEquals(1, sends(key).toSet().size)
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)
        assertNull(operation(key).box)
    }

    @Test
    fun silentWritesAndReadsEndPendingOnceAndOnlyAHolderSettlesTheOrder() {
        beds.script("op-1", Expired)
        val key = admit("op-1")
        beds.reading = { Unreadable }
        assertTrue(service.step(key), "the expired send needs verification")
        for (delay in listOf(250L, 500L)) {
            assertFalse(open().step(key), "another unreadable result requires backoff")
            val reads = beds.readings.size
            later(Duration.ofMillis(delay - 1))
            assertFalse(service.step(key))
            assertEquals(reads, beds.readings.size)
            later(Duration.ofMillis(1))
        }
        assertTrue(open().step(key), "the terminal notice is ready for delivery")
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 1)
        val version = operation(key).version
        work(key)
        assertEquals(3, beds.readings.size)
        assertEquals(1, urgency.results(key).count { it["status"] == "pending" })
        beds.reading = { Listed(emptyList()) }
        service.reconcile(key)
        assertEquals(version, operation(key).version)
        beds.reading = { Listed(listOf(Entry("PAC-op-1", "BOX-1"))) }
        service.reconcile(key)
        work(key)
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 1)
        assertEquals("BOX-1", operation(key).box)
        assertEquals(1, sends(key).size)
    }

    /** The worker stores the end of its send while a reconciliation waits for the lock: it decides on what it finds then. */
    @Test
    fun aReconciliationDecidesOnTheOrderAsItIsUnderTheLock() {
        var sending: Operation? = null
        beds.onSend("op-1", { sending = operation(Key("run-1", "op-1")); Expired })
        val key = admit("op-1")
        assertTrue(service.step(key))
        val doubtful = operation(key)
        assertEquals(listOf(true, false), listOf(doubtful.doubt, doubtful.inFlight))
        store.transaction {
            store.lock(key.runId)
            store.save(requireNotNull(sending))
        }
        val interleaved = Interleaved(store)
        interleaved.beforeLock = { interleaved.save(doubtful) }
        val reconciled = Assignments(interleaved, beds, urgency, Resilience4jCircuitBreaker(time, time), time).reconcile(key)

        assertEquals(1, beds.readings.size, "an order in doubt is read")
        assertEquals(Resolution.UNCERTAIN, (reconciled as Reconciled).operation.resolution)
    }

    /** The protection opens while an ordinary reading goes on: the reading is dropped, and no probe is said to run. */
    @Test
    fun aReadingDuringWhichTheProtectionOpensSaysThatItIsOpen() {
        beds.script("op-1", Expired, NoCapacity)
        val key = admit("op-1").also { work(it) }
        val before = operation(key)
        beds.reading = {
            service.simulate("run-1", Mode.OFFLINE)
            exhaust("op-2")
            Listed(listOf(Entry("PAC-op-1", "BOX-1")))
        }
        assertEquals(CircuitOpen, service.reconcile(key))
        assertEquals(listOf(true, null), circuit().let { listOf(it.open, it.probe) })
        assertEquals(before, operation(key), "the reading changed nothing")
    }
    @Test
    fun scn005_ca5_twoFailuresAndASuccessReserveOnce() {
        beds.script("op-21", Failed, Failed, Assigned("BOX-01"))
        val key = admit("op-21", "PAC-103")
        work(key)

        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 3)
        assertEquals("BOX-01", operation(key).box)
        assertEquals(List(3) { Identity("run-1", "op-21", "visit-op-21", "PAC-103") }, sends(key))
        assertEquals(listOf(Ending.FAILED, Ending.FAILED, Ending.ASSIGNED), endings(key))

        val results = urgency.results(key)
        assertEquals(listOf(0, 1, 2, 3, 3), results.map { it["attempts"] })
        assertEquals((1..5).toList(), results.map { it["resultVersion"] })
        assertEquals(
            mapOf(
                "runId" to "run-1", "visitId" to "visit-op-21", "status" to "reserved", "attempts" to 3, "box" to "BOX-01",
                "reservations" to 1, "resultVersion" to 5, "resolution" to "confirmed",
            ),
            results.last(),
        )
        later()
        work(key)
        assertEquals(3, sends(key).size)
    }

    @Test
    fun scn026_b7_theEightSequencesOfThreeFailuresExhaustTheBudget() {
        val answers = listOf(Failed, Expired)
        val triples = answers.flatMap { a -> answers.flatMap { b -> answers.map { c -> listOf(a, b, c) } } }
        assertEquals(8, triples.size)
        triples.forEachIndexed { index, triple ->
            // Each sequence has its own run, so that the protection of one does not hold the others.
            val id = "op-b7-$index"
            beds.script(id, *triple.toTypedArray())
            val key = admit(id, run = "run-b7-$index")
            work(key)
            later(Duration.ofMinutes(5))
            work(key)

            assertEquals(1, sends(key).toSet().size, "one key for the whole sequence $triple")
            assertEquals(3, sends(key).size, "no fourth send in $triple")
            assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)
            assertEquals(1, urgency.results(key).count { it["status"] == "pending" }, "one pending result for $triple")
            assertNull(operation(key).box)
        }
    }

    @Test
    fun aDoubtIsReadBeforeTheNextSendAndARefusalIsNot() {
        beds.script("op-1", Failed, Expired, Assigned("BOX-1"))
        val key = admit("op-1")
        val before = ArrayList<Int>()
        beds.reading = { Listed(emptyList()).also { before += beds.sends.size } }
        work(key)

        assertEquals(listOf(2), before, "only the expired send leaves a doubt")
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 3)
    }

    @Test
    fun aReadingThatNamesTheHolderSavesTheRestOfTheBudget() {
        beds.script("op-1", Expired)
        beds.reading = { Listed(listOf(Entry("PAC-9", "BOX-9"), Entry("PAC-op-1", "BOX-4"))) }
        val key = admit("op-1")
        work(key)

        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 1)
        assertEquals("BOX-4", operation(key).box)
        assertEquals(1, sends(key).size)
    }

    @Test
    fun scn022_b3_theLateAnswerIsADoubtThatALaterReadingConfirmsOnce() {
        beds.script("op-1", Expired, Expired, Expired)
        val key = admit("op-1")
        work(key)
        assertState(key, Status.PENDING, Resolution.UNCERTAIN, 3)

        beds.reading = { Listed(listOf(Entry("PAC-op-1", "BOX-7"))) }
        val confirmed = service.reconcile(key) as Reconciled
        assertEquals("BOX-7", confirmed.operation.box)
        assertFalse(confirmed.probed)
        val version = confirmed.operation.version
        assertEquals(version, (service.reconcile(key) as Reconciled).operation.version)
        work(key)
        assertEquals(1, urgency.results(key).count { it["status"] == "reserved" })
        assertEquals(3, sends(key).size)
    }

    @Test
    fun scn023_b4_twoOrdersForTheLastBoxHaveOneHolder() {
        beds.script("op-1", Assigned("BOX-10"))
        beds.script("op-2", NoCapacity)
        val first = admit("op-1")
        val second = admit("op-2")
        val gate = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            listOf(first, second).map { pool.submit { gate.await(10, TimeUnit.SECONDS); work(it) } }.forEach { it.get(30, TimeUnit.SECONDS) }
        }

        assertState(first, Status.RESERVED, Resolution.CONFIRMED, 1)
        assertState(second, Status.PENDING, Resolution.NO_CAPACITY, 1)
        assertNull(operation(second).box)
    }

    /**
     * Both orders are answered with the same box before either answer is recorded, so the two records compete for it.
     * The lock of the run takes them one at a time: the first holds the box and the second is a doubt that never gets it.
     */
    @Test
    fun scn023_b4_twoAnswersThatNameTheSameBoxAtOnceLeaveOneHolder() {
        val answered = CyclicBarrier(2)
        for (id in listOf("op-1", "op-2")) {
            beds.onSend(id, { answered.await(10, TimeUnit.SECONDS); Assigned("BOX-10") })
            beds.script(id, Assigned("BOX-10"), Assigned("BOX-10"))
        }
        val keys = listOf(admit("op-1"), admit("op-2"))
        Executors.newFixedThreadPool(2).use { pool ->
            keys.map { pool.submit { work(it) } }.forEach { it.get(30, TimeUnit.SECONDS) }
        }

        val (holders, others) = keys.partition { operation(it).box != null }
        assertEquals(1, holders.size, "one holder of BOX-10")
        val holder = holders.single()
        val other = others.single()
        assertEquals("BOX-10", operation(holder).box)
        assertState(holder, Status.RESERVED, Resolution.CONFIRMED, 1)
        assertState(other, Status.PENDING, Resolution.UNCERTAIN, 3)
        assertNull(operation(other).box)
        assertEquals(1, keys.sumOf { key -> urgency.results(key).count { it["status"] == "reserved" } })
    }

    /** The bed system names a box that another order of the run still holds: the service never records two holders. */
    @Test
    fun scn023_b4_aBoxAlreadyHeldIsNeverGivenToASecondHolder() {
        beds.script("op-1", Assigned("BOX-1"))
        beds.script("op-2", Assigned("BOX-1"), Assigned("BOX-1"), Assigned("BOX-1"))
        val first = admit("op-1").also { work(it) }
        val second = admit("op-2").also { work(it) }

        assertEquals("BOX-1", operation(first).box)
        assertState(second, Status.PENDING, Resolution.UNCERTAIN, 3)
        assertNull(operation(second).box)
    }

    @Test
    fun scn024_b5_careThatStartedStopsEverySendAndKeepsTheResultInFlight() {
        val late = order("op-late")
        urgency.order(late.key).waiting = false
        assertEquals(Status.CANCELLED, (service.admit(late) as Admitted).operation.status)
        work(late.key)
        assertEquals(0, sends(late.key).size)

        // Care starts while the first send is in flight and that send fails: there is no second one.
        val stopped = order("op-stopped")
        beds.onSend("op-stopped", { urgency.order(stopped.key).waiting = false; Failed })
        service.admit(stopped)
        work(stopped.key)
        assertState(stopped.key, Status.CANCELLED, Resolution.CANCELLED, 1)
        assertEquals(1, sends(stopped.key).size)

        // The same with an answer that never came: the doubt stays open to be reconciled.
        val unsure = order("op-unsure")
        beds.onSend("op-unsure", { urgency.order(unsure.key).waiting = false; Expired })
        service.admit(unsure)
        work(unsure.key)
        assertState(unsure.key, Status.PENDING, Resolution.UNCERTAIN, 1)

        // And with the reservation made: it is recorded once, for Urgencia to decide.
        val made = order("op-made")
        beds.onSend("op-made", { urgency.order(made.key).waiting = false; Assigned("BOX-2") })
        service.admit(made)
        work(made.key)
        assertState(made.key, Status.RESERVED, Resolution.CONFIRMED, 1)
        assertEquals(1, sends(made.key).size)
    }

    @Test
    fun scn028_d2_noCapacityAfterAnExpiredSendKeepsTheDoubt() {
        beds.script("op-1", Expired, NoCapacity)
        beds.script("op-2", Failed, NoCapacity)
        val doubtful = admit("op-1").also { work(it) }
        val clear = admit("op-2").also { work(it) }

        assertState(doubtful, Status.PENDING, Resolution.UNCERTAIN, 2)
        assertState(clear, Status.PENDING, Resolution.NO_CAPACITY, 2)
        assertFalse(circuit().open, "a lack of capacity is not an outage")
        assertEquals(0, circuit().streak)
    }

    @Test
    fun aDefinitiveRefusalStopsTheOrderUnlessThereIsADoubt() {
        beds.script("op-1", Rejected("patient_conflict"))
        beds.script("op-2", Expired, Rejected("key_conflict"))
        val refused = admit("op-1").also { work(it) }
        val doubtful = admit("op-2").also { work(it) }

        assertState(refused, Status.PENDING, Resolution.PERMANENT_ERROR, 1)
        assertEquals("patient_conflict", operation(refused).errorCode)
        assertState(doubtful, Status.PENDING, Resolution.UNCERTAIN, 2)
        assertNull(operation(doubtful).errorCode)
        assertEquals(1, sends(refused).size)
    }

    @Test
    fun anOrderIsVerifiedWithUrgencyBeforeAnythingIsStored() {
        val unknown = Identity("run-1", "op-unknown", "visit-1", "PAC-1")
        assertEquals(Conflict("unknown_operation"), service.admit(unknown))
        val known = order("op-1")
        assertEquals(Conflict("identity_mismatch"), service.admit(known.copy(patientId = "PAC-OTHER")))
        assertEquals(Conflict("identity_mismatch"), service.admit(known.copy(visitId = "visit-other")))
        urgency.reachable = false
        assertEquals(Unverified, service.admit(known))
        assertNull(service.find(known.key))
        assertEquals(0, beds.sends.size)
    }

    @Test
    fun aRedeliveredOrderAnswersItsStateAndAnotherIdentityIsRefused() {
        beds.script("op-1", Assigned("BOX-1"))
        val key = admit("op-1").also { work(it) }
        val identity = operation(key).identity

        assertEquals(operation(key), (service.admit(identity) as Admitted).operation)
        assertEquals(Conflict("identity_mismatch"), service.admit(identity.copy(patientId = "PAC-OTHER")))
        work(key)
        assertEquals(1, sends(key).size)
    }

    @Test
    fun aPauseHoldsTheOrderAndOnlyAResumeLetsItGoOnWithItsBalance() {
        beds.onSend("op-1", { urgency.paused = true; Failed })
        beds.script("op-1", Failed, Assigned("BOX-1"))
        val key = admit("op-1")
        work(key)
        assertEquals(Hold.MANUAL_PAUSE, operation(key).hold)
        assertState(key, Status.PROCESSING, Resolution.PROCESSING, 1)

        // Lifting the pause is not enough: the hold asks for a resume that comes after it.
        urgency.paused = false
        later()
        work(key)
        assertEquals(1, sends(key).size)
        val held = operation(key).version
        assertEquals(1, urgency.results(key).count { it["blockedReason"] == "manual_pause" }, "waiting does not add versions")

        urgency.resume()
        later()
        work(key)
        assertTrue(operation(key).version > held)
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 3)
        assertEquals(1, sends(key).toSet().size)
        assertNull(urgency.results(key).last()["blockedReason"])
    }

    @Test
    fun whileUrgencyIsUnreachableNothingIsSentAndTheResultsWaitInOrder() {
        val key = admit("op-1")
        urgency.reachable = false
        work(key)
        later()
        work(key)
        assertEquals(0, sends(key).size)
        assertState(key, Status.PROCESSING, Resolution.PROCESSING, 0)

        urgency.reachable = true
        beds.onSend("op-1", { urgency.reachable = false; Assigned("BOX-1") })
        later()
        work(key)
        assertState(key, Status.RESERVED, Resolution.CONFIRMED, 1)
        val told = urgency.results(key).size
        urgency.reachable = true
        later()
        work(key)
        assertTrue(urgency.results(key).size > told)
        assertEquals(urgency.results(key).map { it["resultVersion"] }, (1..operation(key).version).toList())
        assertEquals(1, sends(key).size)
    }

    @Test
    fun anEmptyListKeepsTheDoubtAndAnAmbiguousOneConfirmsNobody() {
        beds.script("op-1", Expired, Expired, Expired)
        val key = admit("op-1", "PAC-7").also { work(it) }
        assertEquals(operation(key), (service.reconcile(key) as Reconciled).operation)

        // The same person appears twice, or in a box that another order holds: neither names this order.
        beds.reading = { Listed(listOf(Entry("PAC-7", "BOX-1"), Entry("PAC-7", "BOX-2"))) }
        assertEquals(Resolution.UNCERTAIN, (service.reconcile(key) as Reconciled).operation.resolution)
        beds.script("op-2", Assigned("BOX-3"))
        admit("op-2").also { work(it) }
        beds.reading = { Listed(listOf(Entry("PAC-7", "BOX-3"))) }
        assertEquals(Resolution.UNCERTAIN, (service.reconcile(key) as Reconciled).operation.resolution)

        // Two uncertain orders of the same person: the list names people, not keys.
        beds.script("op-3", Expired, NoCapacity)
        admit("op-3", "PAC-7").also { work(it) }
        beds.reading = { Listed(listOf(Entry("PAC-7", "BOX-5"))) }
        assertEquals(Resolution.UNCERTAIN, (service.reconcile(key) as Reconciled).operation.resolution)
        assertEquals(3, sends(key).size)
    }

    @Test
    fun aReadingThatFailsChangesNothing() {
        beds.script("op-1", Expired, Expired, Expired)
        val key = admit("op-1").also { work(it) }
        val before = operation(key)
        beds.reading = { Unreadable }
        assertEquals(NoReading, service.reconcile(key))
        assertEquals(before, operation(key))
        assertEquals(Missing, service.reconcile(Key("run-1", "op-none")))
        assertEquals(Missing, service.reconcile(Key("run-2", "op-1")))
    }

    @Test
    fun scn027_noReadingEndsADoubtUnlessItNamesTheHolder() {
        beds.script("op-1", Expired, Expired, Expired)
        beds.script("op-2", Expired, NoCapacity)
        val doubt = admit("op-1").also { work(it) }
        val found = admit("op-2").also { work(it) }
        for (reading in listOf(NotFound, Listed(emptyList()), NotFound)) {
            beds.reading = { reading }
            later()
            val after = (service.reconcile(doubt) as Reconciled).operation
            assertEquals(listOf(Status.PENDING, Resolution.UNCERTAIN, null), listOf(after.status, after.resolution, after.box))
        }
        work(doubt)
        assertEquals(3, sends(doubt).size)

        beds.reading = { if (it == found) Found("BOX-6") else NotFound }
        assertEquals("BOX-6", (service.reconcile(found) as Reconciled).operation.box)
        assertEquals(Resolution.UNCERTAIN, operation(doubt).resolution)
        assertEquals(setOf("processing", "uncertain"), urgency.results(doubt).map { it["resolution"] }.toSet())
    }

    @Test
    fun theModeOfARunChangesOnlyWhenTheBedSystemAgrees() {
        assertEquals(Command.DONE, service.simulate("run-1", Mode.OFFLINE))
        assertEquals(Mode.OFFLINE, circuit().mode)
        beds.command = Command.UNAVAILABLE
        assertEquals(Command.UNAVAILABLE, service.simulate("run-1", Mode.SUCCESS))
        assertEquals(Mode.OFFLINE, circuit().mode)
        assertEquals(Mode.NORMAL, circuit("run-2").mode)
    }

    @Test
    fun onlyTheHolderReleasesItsBoxAndOnlyOnce() {
        beds.script("op-1", Assigned("BOX-1"))
        val key = admit("op-1").also { work(it) }
        assertNull(service.release(Key("run-2", "op-1"), "visit-op-1", "BOX-1"))
        assertEquals(Command.REFUSED, service.release(key, "visit-other", "BOX-1"))
        assertEquals(Command.REFUSED, service.release(key, "visit-op-1", "BOX-2"))
        assertEquals(0, beds.releases.size)

        beds.command = Command.UNAVAILABLE
        assertEquals(Command.UNAVAILABLE, service.release(key, "visit-op-1", "BOX-1"))
        assertTrue(operation(key).holds)
        beds.command = Command.DONE
        assertEquals(Command.DONE, service.release(key, "visit-op-1", "BOX-1"))
        assertEquals(Command.DONE, service.release(key, "visit-op-1", "BOX-1"))
        assertEquals(2, beds.releases.size)
        assertFalse(operation(key).holds)

        // The box is free for someone else, and the old order does not hold it any more.
        beds.script("op-2", Assigned("BOX-1"))
        val next = admit("op-2").also { work(it) }
        assertEquals("BOX-1", operation(next).box)
    }
}
