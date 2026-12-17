package dev.urgencia.app

import org.junit.jupiter.api.Tag

/** The scenarios of [OrderScenariosTest] over the in-memory stores. */
@Tag("assignment")
class OrdersTest : OrderScenariosTest() {
    private val events = EventProcessorTest.MemoryStore()
    private val memory = Stores(events, QueueScenariosTest.MemoryQueueStore(), MemoryOrderStore(), events.directory::add, events.directory::add)

    override fun stores(): Stores = memory
}

/** Everything about the orders, kept in memory with the limits the database also enforces. */
class MemoryOrderStore : OrderStore {
    private val runs = LinkedHashMap<String, OrderRecords>()
    private val refused = HashSet<Pair<String, String>>()

    override fun records(runId: String): OrderRecords = runs[runId] ?: OrderRecords()

    private fun change(runId: String, work: (OrderRecords) -> OrderRecords) {
        runs[runId] = work(records(runId))
    }

    override fun control(runId: String): RunControl = records(runId).control

    override fun save(runId: String, control: RunControl) = change(runId) { it.copy(control = control) }

    override fun orders(runId: String): List<Order> = records(runId).orders

    override fun order(runId: String, operationId: String): Order? = orders(runId).find { it.operationId == operationId }

    override fun add(runId: String, order: Order) = change(runId) { records ->
        check(records.orders.none { it.operationId == order.operationId })
        check(records.orders.none { it.visitId == order.visitId && !it.settled }) { "a second order for the visit" }
        records.copy(orders = records.orders + order)
    }

    override fun save(runId: String, order: Order) = change(runId) { records ->
        check(!order.holds || records.orders.none { it.operationId != order.operationId && it.holds && it.box == order.box }) { "two holders" }
        refused -= runId to order.operationId
        records.copy(orders = records.orders.map { if (it.operationId == order.operationId) order else it })
    }

    override fun refuse(runId: String, operationId: String, code: String) {
        refused += runId to operationId
    }

    override fun add(runId: String, transition: OrderTransition) = change(runId) { it.copy(transitions = it.transitions + transition) }

    override fun add(runId: String, activity: OrderActivity) = change(runId) { it.copy(activity = it.activity + activity) }

    override fun add(runId: String, conflict: BoxConflict) = change(runId) { it.copy(conflicts = it.conflicts + conflict) }

    override fun untold(limit: Int): List<Pair<String, String>> = runs.flatMap { (run, records) ->
        records.orders.filter { it.status == OrderStatus.TRANSPORT_PENDING || it.release == Release.WANTED }.map { run to it.operationId }
    }.filter { it !in refused }.take(limit)
}
