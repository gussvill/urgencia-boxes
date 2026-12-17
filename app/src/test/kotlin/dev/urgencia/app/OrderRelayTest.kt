package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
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

/** The loop that tells Asignaciones what it still has to know, in real time and over a store that locks for real. */
@Tag("assignment")
class OrderRelayTest {
    /** One transaction at a time, as the lock of a run gives in the database. */
    private class OneAtATime(private val memory: EventStore) : EventStore by memory {
        @Synchronized
        override fun <T> transaction(work: () -> T): T = memory.transaction(work)
    }

    private val clock = Clock.systemUTC()
    private val events = OneAtATime(EventProcessorTest.MemoryStore())
    private val orders = MemoryOrderStore()
    private val told: MutableList<String> = Collections.synchronizedList(ArrayList())

    @Volatile
    private var answer: (Order) -> GatewayAnswer? = ::accepted
    private val assignments = object : AssignmentsGateway {
        override fun request(runId: String, order: Order): GatewayAnswer? {
            told += "request ${order.operationId}"
            return answer(order)
        }

        override fun release(runId: String, order: Order): GatewayAnswer? {
            told += "release ${order.operationId}"
            return GatewayAnswer(204)
        }

        override fun reconcile(runId: String, operationId: String): GatewayAnswer? = null

        override fun simulate(runId: String, mode: String): GatewayAnswer? = null
    }
    private val service = OrderService(events, QueueRecorder(QueueScenariosTest.MemoryQueueStore(), orders), orders, assignments, clock)
    private var relay: OrderRelay? = null

    private fun accepted(order: Order) =
        GatewayAnswer(202, OrderScenariosTest.state("processing", "processing", 0, 1) + ("operationId" to order.operationId))

    private fun run(store: OrderStore = orders) {
        relay = OrderRelay(service, events, store, listOf(100L, 200L).map(Duration::ofMillis)).apply { start() }
    }

    private fun order(id: String, order: Order = Order(id, "visit-$id", "PAC-$id")) = events.transaction {
        events.lock("run-1", Instant.now())
        orders.add("run-1", order)
    }

    private fun status(id: String) = events.transaction { orders.order("run-1", id) }?.status

    private fun times(line: String) = synchronized(told) { told.count { it == line } }

    @AfterEach
    fun stop() {
        relay?.stop()
    }

    @Test
    fun everyOrderAndEveryReleaseIsToldWithoutAnybodyAsking() {
        order("op-1")
        order("op-2", Order("op-2", "visit-2", "PAC-2", OrderStatus.RESERVED, OrderResolution.CONFIRMED, 1, "BOX-1", version = 2, release = Release.WANTED))
        run()
        assertTrue(relay!!.isRunning)
        await().atMost(Duration.ofSeconds(5)).until { status("op-1") == OrderStatus.PROCESSING }
        await().atMost(Duration.ofSeconds(5)).until { events.transaction { orders.untold(10) }.isEmpty() }
        order("op-3")
        await().atMost(Duration.ofSeconds(5)).until { status("op-3") == OrderStatus.PROCESSING }
        assertEquals(listOf(1, 1, 1), listOf("request op-1", "release op-2", "request op-3").map(::times))
    }

    @Test
    fun aSilenceIsRepeatedWithTheSameKeyAndLongerWaits() {
        answer = { null }
        order("op-1")
        run()
        await().atMost(Duration.ofSeconds(5)).until { times("request op-1") >= 3 }
        val before = times("request op-1")
        Thread.sleep(1_000)
        assertTrue(times("request op-1") - before <= 6, "it waits between two requests")
        assertEquals(OrderStatus.TRANSPORT_PENDING, status("op-1"))
        answer = ::accepted
        await().atMost(Duration.ofSeconds(5)).until { status("op-1") == OrderStatus.PROCESSING }
        assertEquals(setOf("request op-1"), told.toSet())
    }

    @Test
    fun ordersRefusedForGoodDoNotDelayTheNextOne() {
        answer = { order ->
            if (order.operationId.startsWith("op-refused-")) GatewayAnswer(409, mapOf("code" to "identity_mismatch")) else accepted(order)
        }
        val refused = (1..257).map { "op-refused-$it" }
        refused.forEach(::order)
        order("op-next")
        run()
        await().atMost(Duration.ofSeconds(5)).until { status("op-next") == OrderStatus.PROCESSING }
        // Some more turns of the loop, with both waits of a silence over.
        Thread.sleep(600)
        relay!!.stop()
        assertEquals(List(257) { 1 }, refused.map { times("request $it") }, "each refusal is heard once")
        assertEquals(OrderStatus.TRANSPORT_PENDING, status(refused.last()))
        assertEquals(emptyList<Any>(), events.transaction { orders.untold(1_000) })
    }

    @Test
    fun aSlowRequestDoesNotStopTheOthersAndAStopWaitsForIt() {
        val sent = CountDownLatch(1)
        val end = CountDownLatch(1)
        answer = { order ->
            if (order.operationId == "op-slow") {
                sent.countDown()
                end.await(5, TimeUnit.SECONDS)
            }
            accepted(order)
        }
        order("op-slow")
        run()
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        order("op-quick")
        await().atMost(Duration.ofSeconds(5)).until { status("op-quick") == OrderStatus.PROCESSING }
        assertEquals(OrderStatus.TRANSPORT_PENDING, status("op-slow"))
        Thread.startVirtualThread { Thread.sleep(300); end.countDown() }
        relay!!.stop()
        assertFalse(relay!!.isRunning)
        assertEquals(OrderStatus.PROCESSING, status("op-slow"), "the answer that was on its way is stored before the process ends")
        assertEquals(1, times("request op-slow"))
    }

    @Test
    fun aFailureOfTheStorageDoesNotEndTheLoop() {
        val failures = AtomicInteger(3)
        order("op-1")
        run(object : OrderStore by orders {
            override fun untold(limit: Int): List<Pair<String, String>> {
                if (failures.getAndDecrement() > 0) throw DataAccessResourceFailureException("down")
                return orders.untold(limit)
            }
        })
        await().atMost(Duration.ofSeconds(5)).until { status("op-1") == OrderStatus.PROCESSING }
    }
}
