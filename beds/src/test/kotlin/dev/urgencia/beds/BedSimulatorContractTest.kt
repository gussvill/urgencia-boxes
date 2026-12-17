package dev.urgencia.beds

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * URG-004 contract of the bed simulator engine.
 *
 * SCN-020: waits of 0 to 6 s, HTTP 503 one call in five, repeatable seed, fast mode, isolation by turn.
 * SCN-021: a reservation that took effect without a reply is never duplicated when the key is repeated.
 *
 * No test sleeps: the wait is a recorded request to an injected [Pause].
 */
class BedSimulatorContractTest {
    private val waits = mutableListOf<Long>()

    private fun simulator(
        store: RunStore = MemoryRunStore(),
        pause: Pause = Pause { waits.add(it) },
        seed: Long = 7,
        fast: Boolean = false,
        capacity: Int = 10,
        mode: SimulationMode = SimulationMode.NORMAL,
    ) = BedSimulator(store, pause, seed, fast, capacity, mode)

    private fun assigned(result: Assignment): Assignment.Assigned = result as Assignment.Assigned

    private fun boxes(simulator: BedSimulator, run: String) = simulator.status(run)!!.map { it.patient to it.box }

    // ---------------------------------------------------------------- SCN-020: latency, errors, seed

    @Test
    @Tag("SCN-020")
    fun scn_020_normal_waits_fall_between_zero_and_six_seconds() {
        val simulator = simulator(capacity = 500)
        repeat(200) { simulator.assign("run-a", "PAC-$it", "op-$it") }
        assertEquals(200, waits.size)
        assertTrue(waits.all { it in 0L..6000L }, waits.toString())
        assertTrue(waits.any { it < 1000 } && waits.any { it > 5000 }, "the waits do not span the 0 to 6 s range")
        assertTrue(waits.toSet().size > 100, "the waits are not varied")
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_fast_mode_divides_every_wait_by_ten() {
        simulator(capacity = 500).also { simulator -> repeat(60) { simulator.assign("run-a", "PAC-$it", "op-$it") } }
        val normal = waits.toList()
        waits.clear()
        simulator(fast = true, capacity = 500).also { simulator -> repeat(60) { simulator.assign("run-a", "PAC-$it", "op-$it") } }
        assertEquals(normal.map { it / 10 }, waits.toList())
        assertTrue(waits.all { it <= 600 })
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_exactly_one_call_in_every_block_of_five_answers_503() {
        val simulator = simulator(capacity = 500)
        val outcomes = (0 until 100).map { simulator.assign("run-a", "PAC-$it", "op-$it") }
        outcomes.chunked(5).forEachIndexed { block, calls ->
            assertEquals(1, calls.count { it == Assignment.Unavailable }, "block $block: $calls")
        }
        assertEquals(20, outcomes.count { it == Assignment.Unavailable })
        assertEquals(80, simulator.status("run-a")!!.size)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_failed_call_has_no_effect_and_the_retry_with_the_same_key_succeeds() {
        val simulator = simulator()
        var failed = 0
        for (attempt in 1..5) {
            val before = boxes(simulator, "run-a")
            val result = simulator.assign("run-a", "PAC-103", "op-21")
            if (result == Assignment.Unavailable) {
                failed += 1
                assertEquals(before, boxes(simulator, "run-a"))
                assertNull(simulator.find("run-a", "op-21"))
            }
        }
        assertEquals(1, failed)
        assertEquals(1, simulator.status("run-a")!!.size)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_same_seed_repeats_the_sequence_and_another_seed_changes_it() {
        fun sequence(seed: Long): Pair<List<Boolean>, List<Long>> {
            waits.clear()
            val simulator = simulator(seed = seed, capacity = 500)
            val failures = (0 until 40).map { simulator.assign("run-a", "PAC-$it", "op-$it") == Assignment.Unavailable }
            return failures to waits.toList()
        }
        assertEquals(sequence(11), sequence(11))
        assertNotEquals(sequence(11), sequence(12))
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_sequence_of_a_turn_continues_after_a_restart_without_replaying_draws() {
        fun outcomes(simulator: BedSimulator, from: Int, to: Int) =
            (from until to).map { simulator.assign("run-a", "PAC-$it", "op-$it") == Assignment.Unavailable }

        val reference = outcomes(simulator(capacity = 50), 0, 20)
        waits.clear()
        val store = MemoryRunStore()
        val first = outcomes(simulator(store = store, capacity = 50), 0, 7)
        val second = outcomes(simulator(store = store, capacity = 50), 7, 20)
        assertEquals(reference, first + second)
        assertEquals(20, waits.size)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_default_seed_clears_the_first_two_calls_of_the_startup_run() {
        // The startup suite sends exactly two assignments (the same key twice) to a fresh turn.
        val simulator = simulator(seed = BedSimulator.DEFAULT_SEED)
        val first = assigned(simulator.assign("ops-startup", "PAC-103", "op-21"))
        assertEquals(first, simulator.assign("ops-startup", "PAC-103", "op-21"))
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_success_mode_neither_waits_nor_fails() {
        val simulator = simulator(mode = SimulationMode.SUCCESS, capacity = 100)
        repeat(30) { assertTrue(simulator.assign("run-a", "PAC-$it", "op-$it") is Assignment.Assigned) }
        assertTrue(waits.isEmpty())
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_fail_twice_fails_two_attempts_of_each_new_key_and_then_succeeds() {
        val store = MemoryRunStore()
        var simulator = simulator(store = store, mode = SimulationMode.FAIL_TWICE)
        assertEquals(Assignment.Unavailable, simulator.assign("run-a", "PAC-103", "op-21"))
        simulator = simulator(store = store, mode = SimulationMode.FAIL_TWICE) // the attempt counter survives a restart
        assertEquals(Assignment.Unavailable, simulator.assign("run-a", "PAC-103", "op-21"))
        val box = assigned(simulator.assign("run-a", "PAC-103", "op-21"))
        assertEquals(box, simulator.assign("run-a", "PAC-103", "op-21"))
        assertEquals(Assignment.Unavailable, simulator.assign("run-a", "PAC-104", "op-22"))
        assertTrue(waits.isEmpty())
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_an_offline_turn_answers_503_and_has_no_readable_status_while_another_turn_works() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        simulator.configure("run-a", SimulationMode.OFFLINE)
        assertEquals(SimulationMode.OFFLINE, simulator.mode("run-a"))
        assertEquals(Assignment.Unavailable, simulator.assign("run-a", "PAC-103", "op-21"))
        assertNull(simulator.status("run-a"))
        assertTrue(simulator.assign("run-b", "PAC-103", "op-21") is Assignment.Assigned)
        assertNotNull(simulator.status("run-b"))
        simulator.configure("run-a", SimulationMode.SUCCESS)
        assertEquals(emptyList<Holding>(), simulator.status("run-a"))
    }

    // ---------------------------------------------------------------- SCN-021: one reservation per key

    @Test
    @Tag("SCN-021")
    fun scn_021_the_same_key_always_returns_the_same_box_without_a_second_holding() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        val first = assigned(simulator.assign("run-a", "PAC-103", "op-21"))
        repeat(3) { assertEquals(first, simulator.assign("run-a", "PAC-103", "op-21")) }
        assertEquals(listOf("PAC-103" to first.box), boxes(simulator, "run-a"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_key_with_another_patient_or_visit_is_rejected_and_nothing_changes() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        val first = assigned(simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        val before = simulator.status("run-a")
        assertEquals(Assignment.Conflict("key_conflict"), simulator.assign("run-a", "PAC-104", "op-21", "visit-1"))
        assertEquals(Assignment.Conflict("key_conflict"), simulator.assign("run-a", "PAC-103", "op-21", "visit-2"))
        assertEquals(Assignment.Conflict("key_conflict"), simulator.assign("run-a", "PAC-103", "op-21"))
        assertEquals(before, simulator.status("run-a"))
        assertEquals(first, simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        assertTrue(waits.isEmpty())
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_rejected_key_does_not_consume_the_failure_sequence() {
        val simulator = simulator(capacity = 50)
        val outcomes = mutableListOf<Boolean>()
        for (attempt in 0 until 10) {
            outcomes.add(simulator.assign("run-a", "PAC-$attempt", "op-$attempt") == Assignment.Unavailable)
            // A conflicting call between two draws must not move the sequence.
            if (outcomes.last().not()) assertTrue(simulator.assign("run-a", "PAC-X", "op-$attempt") is Assignment.Conflict)
        }
        assertEquals(2, outcomes.count { it })
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_patient_never_holds_two_boxes_at_once() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        val first = assigned(simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        assertEquals(Assignment.Conflict("patient_conflict"), simulator.assign("run-a", "PAC-103", "op-22", "visit-1"))
        assertEquals(1, simulator.status("run-a")!!.size)
        assertEquals(Release.RELEASED, simulator.release("run-a", "op-21", "visit-1", first.box))
        assertTrue(simulator.assign("run-a", "PAC-103", "op-22", "visit-1") is Assignment.Assigned)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_lost_reply_keeps_the_reservation_and_the_repeated_key_returns_it() {
        val seen = mutableListOf<List<Holding>?>()
        lateinit var simulator: BedSimulator
        simulator = simulator(pause = Pause { millis -> waits.add(millis); seen.add(simulator.status("run-a")) }, mode = SimulationMode.LOST_REPLY)
        val answer = assigned(simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        // While the reply is withheld the reservation already stands, and the withheld time is the largest wait of the package.
        assertEquals(listOf(6000L), waits)
        assertEquals(listOf("PAC-103"), seen.single()!!.map { it.patient })
        // Repeating the key returns the same reservation at once, never a second one.
        assertEquals(answer, simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        assertEquals(listOf(6000L), waits)
        assertEquals(1, simulator.status("run-a")!!.size)
        // A new key loses its first reply too.
        simulator.assign("run-a", "PAC-104", "op-22", "visit-2")
        assertEquals(listOf(6000L, 6000L), waits)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_withheld_reply_is_scaled_by_the_fast_mode() {
        simulator(mode = SimulationMode.LOST_REPLY, fast = true).assign("run-a", "PAC-103", "op-21")
        assertEquals(listOf(600L), waits)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_no_capacity_refuses_new_keys_without_effect_and_is_not_an_outage() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        val holder = assigned(simulator.assign("run-a", "PAC-103", "op-21"))
        simulator.configure("run-a", SimulationMode.NO_CAPACITY)
        assertEquals(Assignment.NoCapacity, simulator.assign("run-a", "PAC-104", "op-22"))
        assertEquals(listOf("PAC-103" to holder.box), boxes(simulator, "run-a"))
        // A reservation that already took effect is still returned: no capacity does not undo it.
        assertEquals(holder, simulator.assign("run-a", "PAC-103", "op-21"))
        assertNotNull(simulator.status("run-a"))
        // Another turn keeps its own capacity.
        assertTrue(simulator.assign("run-b", "PAC-104", "op-22") is Assignment.Assigned)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_running_out_of_boxes_reports_no_capacity_and_a_release_frees_the_lowest_box() {
        val simulator = simulator(mode = SimulationMode.SUCCESS, capacity = 2)
        val first = assigned(simulator.assign("run-a", "PAC-101", "op-1", "visit-1"))
        val second = assigned(simulator.assign("run-a", "PAC-102", "op-2", "visit-2"))
        assertEquals(setOf("BOX-1", "BOX-2"), setOf(first.box, second.box))
        assertEquals(Assignment.NoCapacity, simulator.assign("run-a", "PAC-103", "op-3", "visit-3"))
        assertEquals(Release.RELEASED, simulator.release("run-a", "op-1", "visit-1", first.box))
        val third = assigned(simulator.assign("run-a", "PAC-103", "op-3", "visit-3"))
        assertEquals(first.box, third.box)
        assertEquals(listOf("PAC-102", "PAC-103"), simulator.status("run-a")!!.map { it.patient })
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_release_only_works_for_the_holder_of_that_key_visit_and_box() {
        val simulator = simulator(mode = SimulationMode.SUCCESS, capacity = 2)
        val holder = assigned(simulator.assign("run-a", "PAC-101", "op-1", "visit-1"))
        assertEquals(Release.UNKNOWN_KEY, simulator.release("run-a", "op-9", "visit-1", holder.box))
        assertEquals(Release.NOT_HOLDER, simulator.release("run-a", "op-1", "visit-2", holder.box))
        assertEquals(Release.NOT_HOLDER, simulator.release("run-a", "op-1", "visit-1", "BOX-2"))
        assertEquals(Release.UNKNOWN_KEY, simulator.release("run-b", "op-1", "visit-1", holder.box))
        // A reservation made without a visit (the official interface) cannot prove its holder.
        assertTrue(simulator.assign("run-a", "PAC-102", "op-2") is Assignment.Assigned)
        assertEquals(Release.NOT_HOLDER, simulator.release("run-a", "op-2", "visit-2", "BOX-2"))
        assertEquals(2, simulator.status("run-a")!!.size)

        assertEquals(Release.RELEASED, simulator.release("run-a", "op-1", "visit-1", holder.box))
        assertEquals(listOf("PAC-102"), simulator.status("run-a")!!.map { it.patient })
        assertNull(simulator.find("run-a", "op-1"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_stale_release_never_frees_a_box_that_another_visit_now_holds() {
        val simulator = simulator(mode = SimulationMode.SUCCESS, capacity = 1)
        val old = assigned(simulator.assign("run-a", "PAC-101", "op-1", "visit-1"))
        assertEquals(Release.RELEASED, simulator.release("run-a", "op-1", "visit-1", old.box))
        val current = assigned(simulator.assign("run-a", "PAC-102", "op-2", "visit-2"))
        assertEquals(old.box, current.box)
        // The old operation repeats its release: acknowledged, without effect on the new holder.
        assertEquals(Release.RELEASED, simulator.release("run-a", "op-1", "visit-1", old.box))
        assertEquals(listOf("PAC-102" to current.box), boxes(simulator, "run-a"))
        assertEquals(Assignment.NoCapacity, simulator.assign("run-a", "PAC-103", "op-3", "visit-3"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_released_key_is_closed_and_never_recycled() {
        val simulator = simulator(mode = SimulationMode.SUCCESS)
        val holder = assigned(simulator.assign("run-a", "PAC-101", "op-1", "visit-1"))
        simulator.release("run-a", "op-1", "visit-1", holder.box)
        assertEquals(Assignment.Conflict("key_closed"), simulator.assign("run-a", "PAC-101", "op-1", "visit-1"))
        assertEquals(emptyList<Holding>(), simulator.status("run-a"))
    }

    // ---------------------------------------------------------------- isolation by turn and durability

    @Test
    @Tag("SCN-020")
    fun scn_020_two_turns_with_the_same_patient_share_no_reservation_key_or_draw() {
        val simulator = simulator(mode = SimulationMode.SUCCESS, capacity = 2)
        val inA = assigned(simulator.assign("run-a", "PAC-103", "op-21", "visit-1"))
        assertEquals(emptyList<Holding>(), simulator.status("run-b"))
        assertNull(simulator.find("run-b", "op-21"))
        val inB = assigned(simulator.assign("run-b", "PAC-103", "op-21", "visit-9"))
        assertEquals(inA.box, inB.box)
        // Releasing in one turn does not free the box of the other turn.
        assertEquals(Release.RELEASED, simulator.release("run-a", "op-21", "visit-1", inA.box))
        assertEquals(listOf("PAC-103" to inB.box), boxes(simulator, "run-b"))
        // Filling the capacity of one turn leaves the other with its own boxes.
        simulator.assign("run-a", "PAC-1", "op-1")
        simulator.assign("run-a", "PAC-2", "op-2")
        assertEquals(Assignment.NoCapacity, simulator.assign("run-a", "PAC-3", "op-3"))
        assertTrue(simulator.assign("run-b", "PAC-3", "op-3") is Assignment.Assigned)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_failure_sequence_of_a_turn_does_not_depend_on_calls_made_in_another_turn() {
        fun failures(simulator: BedSimulator) =
            (0 until 10).map { simulator.assign("run-b", "PAC-$it", "op-$it") == Assignment.Unavailable }

        val alone = failures(simulator(capacity = 50))
        val busy = simulator(capacity = 50)
        repeat(7) { busy.assign("run-a", "PAC-$it", "op-$it") }
        busy.configure("run-a", SimulationMode.OFFLINE)
        assertEquals(alone, failures(busy))
        assertEquals(SimulationMode.NORMAL, busy.mode("run-b"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_reservations_modes_and_boxes_survive_a_restart() {
        val store = MemoryRunStore()
        val before = simulator(store = store, mode = SimulationMode.SUCCESS)
        val holder = assigned(before.assign("run-a", "PAC-103", "op-21", "visit-1"))
        before.configure("run-b", SimulationMode.LOST_REPLY)
        before.assign("run-b", "PAC-103", "op-21")

        val after = simulator(store = store, mode = SimulationMode.SUCCESS)
        assertEquals(holder, after.assign("run-a", "PAC-103", "op-21", "visit-1"))
        assertEquals(listOf("PAC-103" to holder.box), boxes(after, "run-a"))
        assertEquals(SimulationMode.LOST_REPLY, after.mode("run-b"))
        assertEquals(1, after.status("run-b")!!.size)
        assertEquals(Release.RELEASED, after.release("run-a", "op-21", "visit-1", holder.box))
        assertEquals(emptyList<Holding>(), simulator(store = store).status("run-a"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_corrupt_stored_state_is_refused_instead_of_being_replaced() {
        val store = MemoryRunStore()
        store.save("run-a", "not a stored state")
        val simulator = simulator(store = store)
        assertThrows(IllegalStateException::class.java) { simulator.assign("run-a", "PAC-103", "op-21") }
        assertThrows(IllegalStateException::class.java) { simulator.status("run-a") }
        assertEquals("not a stored state", store.load("run-a"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_stored_state_round_trips() {
        val store = MemoryRunStore()
        val simulator = simulator(store = store, mode = SimulationMode.SUCCESS)
        simulator.assign("run-a", "PAC-103", "op-21", "visit-1")
        simulator.assign("run-a", "PAC-104", "op-22")
        val stored = store.load("run-a")!!
        assertTrue(stored.lines().first().startsWith("v1"), stored)
        assertEquals(stored, RunState.parse(stored).format())
        assertEquals(2, RunState.parse(stored).holdings.size)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_stored_state_rejects_malformed_lines() {
        val valid = "v1\nmode normal\ndraws 0\n"
        assertEquals(SimulationMode.NORMAL, RunState.parse(valid).mode)
        for (broken in listOf(
            "",
            "v2\nmode normal\ndraws 0\n",
            "v1\nmode sideways\ndraws 0\n",
            "v1\nmode normal\ndraws many\n",
            "v1\nmode normal\ndraws 0\nattempt op-1\n",
            "v1\nmode normal\ndraws 0\nhold op-1 PAC-1 ~ BOX-1\n",
            "v1\nmode normal\ndraws 0\nhold op-1 PAC-1 ~ BOX-1 maybe\n",
            "v1\nmode normal\ndraws 0\nunknown line\n",
            "v1\nmode normal\ndraws 0\nhold op-1 PAC-1 ~ BOX-1 0\nhold op-1 PAC-2 ~ BOX-2 0\n",
        )) {
            assertThrows(IllegalStateException::class.java, { RunState.parse(broken) }, broken)
        }
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_pause_of_the_service_really_sleeps() {
        val started = System.nanoTime()
        Pause.SYSTEM.sleep(30)
        assertTrue(System.nanoTime() - started >= 25_000_000L)
    }
}
