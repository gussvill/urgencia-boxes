package dev.urgencia.app

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle

/**
 * Tells Asignaciones every order it has not heard of and every release it still has to make, until it answers. The
 * orders are in the database before they are told, so a restart only delays them. A silence is repeated with the same
 * key after the next of [waits], the last one again and again; a slow answer holds only its own order.
 */
class OrderRelay(
    private val service: OrderService,
    private val events: EventStore,
    private val orders: OrderStore,
    private val waits: List<Duration>,
    private val poll: Duration = Duration.ofMillis(200),
    private val width: Int = 8,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val silences = ConcurrentHashMap<String, Silence>()
    private val guard = Any()

    @Volatile
    private var running = false
    private var stopping = CountDownLatch(1)
    private var loop: Thread? = null
    private var workers: ExecutorService? = null

    /** How many times an order got no answer, and when it may be told again. */
    private class Silence(val times: Int, val due: Long)

    init {
        require(waits.isNotEmpty() && width > 0)
    }

    override fun start() {
        synchronized(guard) {
            if (running) return
            val number = AtomicInteger()
            val pool = Executors.newFixedThreadPool(width) { work ->
                Thread(work, "order-relay-" + number.incrementAndGet()).apply { isDaemon = true }
            }
            val end = CountDownLatch(1)
            stopping = end
            workers = pool
            running = true
            loop = Thread({ relay(pool, end) }, "order-relay").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Ends the loop and waits for the answers already on their way, so that each one is stored before the end. */
    override fun stop() {
        synchronized(guard) {
            if (!running) return
            running = false
            stopping.countDown()
            loop?.join(STOP.toMillis())
            workers?.let {
                it.shutdown()
                if (!it.awaitTermination(STOP.toMillis(), TimeUnit.MILLISECONDS)) it.shutdownNow()
            }
            loop = null
            workers = null
        }
    }

    override fun isRunning(): Boolean = running

    private fun relay(pool: ExecutorService, stopping: CountDownLatch) {
        val slots = Semaphore(width)
        while (running) {
            try {
                round(pool, slots)
            } catch (failure: RuntimeException) {
                // The detail of a storage failure can quote data, so it is logged by type only.
                log.warn("Order relay could not read the orders: {}", failure.javaClass.simpleName)
            }
            if (stopping.await(poll.toMillis(), TimeUnit.MILLISECONDS)) return
        }
    }

    private fun round(pool: ExecutorService, slots: Semaphore) {
        val due = events.transaction { orders.untold(LIMIT) }
        silences.keys.retainAll(due.map { it.second }.toSet())
        val now = System.nanoTime()
        for ((runId, operationId) in due) {
            if (!running) return
            val silence = silences[operationId]
            if (silence != null && now - silence.due < 0) continue
            if (!busy.add(operationId)) continue
            // A full width waits for the first answer instead of the next round, so a long read is told at its pace.
            if (!slots.tryAcquire(poll.toMillis(), TimeUnit.MILLISECONDS)) {
                busy.remove(operationId)
                return
            }
            pool.execute {
                try {
                    tell(runId, operationId)
                } finally {
                    busy.remove(operationId)
                    slots.release()
                }
            }
        }
    }

    private fun tell(runId: String, operationId: String) {
        val told = try {
            service.tell(runId, operationId)
        } catch (failure: RuntimeException) {
            log.warn("Order relay could not tell an order: {}", failure.javaClass.simpleName)
            false
        }
        if (told) {
            silences.remove(operationId)
            return
        }
        val times = (silences[operationId]?.times ?: 0) + 1
        silences[operationId] = Silence(times, System.nanoTime() + waits[minOf(times, waits.size) - 1].toNanos())
    }

    private companion object {
        const val LIMIT = 256
        val STOP: Duration = Duration.ofSeconds(10)
    }
}
