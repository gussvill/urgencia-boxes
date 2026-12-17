package dev.urgencia.app

import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * The scenarios of [OrderScenariosTest] over PostgreSQL, and what only the database can show: requests that really
 * race, and its own refusal of a second order, a second holder or a state that nobody can reach. A restart replaces
 * the services, the stores and the connections by new ones over the stored rows.
 */
@Tag("recovery")
class PostgresOrdersTest : OrderScenariosTest() {
    override fun stores(): Stores {
        PostgresEventProcessorTest.Database.migrate()
        val source = PostgresEventProcessorTest.Database.dataSource()
        val jdbc = JdbcClient.create(source)
        val transactions = TransactionTemplate(DataSourceTransactionManager(source))
        val sessions = JdbcSessionStore(jdbc, transactions)
        val enroll = { session: String, runId: String ->
            sessions.transaction {
                sessions.addSession(StoredSession(session, clock.now, clock.now, Budget(clock.now, 0)))
                sessions.addRun(session, Run(runId, 1, 0))
            }
        }
        val startRun = { session: String, runId: String ->
            sessions.transaction { sessions.addRun(session, Run(runId, sessions.activeRun(session).ordinal + 1, 0)) }
        }
        return Stores(JdbcEventStore(jdbc, transactions), JdbcQueueStore(jdbc), JdbcOrderStore(jdbc), enroll, startRun)
    }

    private fun <T> together(tasks: List<() -> T>): List<T> {
        val ready = CountDownLatch(tasks.size)
        Executors.newFixedThreadPool(tasks.size).use { pool ->
            return tasks.map { task ->
                pool.submit(Callable { ready.countDown(); check(ready.await(10, TimeUnit.SECONDS)); task() })
            }.map { it.get(30, TimeUnit.SECONDS) }
        }
    }

    @Test
    fun twoHundredFiftySevenRefusedOrdersDoNotDelayTheNextOne() {
        waiting("PAC-103", "01:00", 2)
        // Older than the next one: the delivery reads 256 orders at most, the oldest first.
        val refused = (1..257).map { Order("refused-$it", "visit-refused-$it", "PAC-R$it") }
        stores.events.transaction {
            stores.events.lock(run, clock.instant())
            refused.forEach { stores.orders.add(run, it) }
        }
        val operation = ordered(told = false)
        assignments.refusal = { order -> if (order.operationId.startsWith("refused-")) GatewayAnswer(409, mapOf("code" to "identity_mismatch")) else null }
        val relay = OrderRelay(orders, stores.events, stores.orders, listOf(100L, 200L).map(Duration::ofMillis))
        relay.start()
        try {
            await().atMost(Duration.ofSeconds(20)).until { order(operation).status == OrderStatus.PROCESSING }
        } finally {
            relay.stop()
        }
        val heard = synchronized(assignments.requests) { assignments.requests.groupingBy { it.operationId }.eachCount() }
        assertEquals(List(257) { 1 }, refused.map { heard[it.operationId] }, "each refusal is heard once")
        assertEquals(1, heard[operation])
        assertEquals(OrderStatus.TRANSPORT_PENDING, order("refused-257").status)
        assertEquals(emptyList<Any>(), stores.events.transaction { stores.orders.untold(100_000) }.filter { it.first == run })
    }

    @Test
    fun scn023_tabsThatDispatchAtOnceGetOneOrder() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val seen = revision()
        val replies = together((1..8).map { tab -> { dispatch("tab-$tab", revision = seen) } })
        assertEquals(listOf(202) + List(7) { 409 }, replies.map { it.status }.sorted())
        assertEquals(setOf("stale_dispatch"), replies.filter { it.status == 409 }.map { body(it)["code"] }.toSet())
        assertEquals(1, stored().size)
    }

    @Test
    fun scn023_theSameRequestSentAtOnceGetsTheSameOrder() {
        waiting("PAC-103", "01:00", 2)
        val seen = revision()
        val replies = together(List(8) { { dispatch("one-key", revision = seen) } })
        assertEquals(setOf(202), replies.map { it.status }.toSet())
        assertEquals(1, replies.map { it.body }.toSet().size)
        assertEquals(1, stored().size)
    }

    @Test
    fun scn035_aPauseAndADispatchThatRaceLeaveOneOfTheTwoOrders() {
        waiting("PAC-103", "01:00", 2)
        val seen = revision()
        val (pause, sent) = together(listOf({ control("pause", key = "race-pause") }, { dispatch("race-dispatch", revision = seen) }))
        assertEquals(200, pause.status)
        // The dispatch was first and its order waits for the resume, or it was late and there is no order.
        when (sent.status) {
            202 -> assertPermission(body(sent)["operationId"] as String, false, "manual_pause")
            else -> assertEquals(409 to 0, sent.status to stored().size)
        }
    }

    @Test
    fun scn025_twoResultsForOneBoxLeaveOneHolder() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val operations = listOf(ordered(), ordered())
        val replies = together(operations.map { { result(it, state("reserved", "confirmed", 1, 2, "BOX-01")) } })
        assertEquals(listOf(204, 409), replies.map { it.status }.sorted())
        assertEquals(1, stored().count { it.holds })
        assertEquals(listOf("none>processing", "processing>reserved"), steps(stored().single { it.holds }.operationId))
    }

    @Test
    fun scn005_theSameResultDeliveredAtOnceCountsOnce() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered(told = false)
        val confirmed = state("reserved", "confirmed", 3, 5, "BOX-01")
        val replies = together(List(6) { { result(operation, confirmed) } })
        assertEquals(setOf(204), replies.map { it.status }.toSet())
        assertEquals(listOf("none>processing", "processing>reserved"), steps(operation))
        assertEquals(listOf(3, 2), metrics())
    }

    @Test
    fun theDatabaseRefusesWhatTheRulesNeverStore() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        uncertain(operation)
        val doubt = order(operation)
        val change = { work: (OrderStore) -> Unit -> stores.events.transaction { work(stores.orders) } }
        assertThrows(DuplicateKeyException::class.java, { change { it.add(run, Order("op-second", doubt.visitId, doubt.patientId)) } }, "a second order")
        val box = { id: String, visit: String ->
            Order(id, visit, "PAC-$visit", OrderStatus.RESERVED, OrderResolution.CONFIRMED, 1, "BOX-01", version = 2)
        }
        change { it.add(run, box("op-holder-$run", "V1")) }
        assertThrows(DuplicateKeyException::class.java, { change { it.add(run, box("op-other-$run", "V2")) } }, "a second holder")
        for (wrong in listOf(
            doubt.copy(attempts = 4), doubt.copy(box = "BOX-02"), doubt.copy(status = OrderStatus.CANCELLED), doubt.copy(version = 0),
            doubt.copy(hold = "manual_pause"), doubt.copy(errorCode = "access_denied"), doubt.copy(conflict = true),
            doubt.copy(resolution = OrderResolution.CONFIRMED),
        )) {
            assertThrows(DataIntegrityViolationException::class.java, { change { it.save(run, wrong) } }, wrong.toString())
        }
        val twice = OrderActivity(ActivityKind.ATTEMPT, Instant.now(), Place(1, 3), operation, doubt.visitId, doubt.patientId, attempt = 3)
        assertThrows(DuplicateKeyException::class.java, { change { it.add(run, twice) } }, "a unit of budget counted twice")
        assertEquals(doubt, order(operation))
        assertTrue(steps(operation).isNotEmpty())
    }
}
