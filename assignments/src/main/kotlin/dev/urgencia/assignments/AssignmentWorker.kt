package dev.urgencia.assignments

import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle

/**
 * Finds the operations with work to do and takes each one, several at the same time. What keeps two workers away from
 * one operation is its stored lease. The set of taken keys only avoids asking again for what this process is doing.
 */
class AssignmentWorker(
    private val service: Assignments,
    private val store: AssignmentStore,
    private val clock: Clock,
    private val width: Int = 8,
) : SmartLifecycle {
    private val taken = ConcurrentHashMap.newKeySet<Key>()
    private val places = Semaphore(width)
    private var threads: ExecutorService? = null

    @Volatile
    private var running = false

    @Synchronized
    override fun start() {
        if (running) return
        running = true
        threads = Executors.newVirtualThreadPerTaskExecutor().also { it.execute(::poll) }
    }

    /** Lets the calls on their way finish, so that their answers are stored instead of becoming a doubt. */
    @Synchronized
    override fun stop() {
        running = false
        threads?.run {
            shutdown()
            if (!awaitTermination(LAST_CALLS_SECONDS, TimeUnit.SECONDS)) shutdownNow()
        }
        threads = null
    }

    override fun isRunning(): Boolean = running

    private fun poll() {
        while (running) {
            guarded("poll") { store.transaction { store.due(clock.instant(), width) }.forEach(::take) }
            Thread.sleep(PAUSE_MILLIS)
        }
    }

    private fun take(key: Key) {
        if (!places.tryAcquire()) return
        if (!taken.add(key)) return places.release()
        val work = Runnable {
            try {
                guarded("step") {
                    var more = true
                    while (running && more) more = service.step(key)
                }
            } finally {
                taken.remove(key)
                places.release()
            }
        }
        requireNotNull(threads).execute(work)
    }

    /** A failure leaves the operation as it was stored. Its lease ends and the work is taken again. */
    private fun guarded(work: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: RuntimeException) {
            log.warn("worker_{}_failed {}", work, failure.javaClass.simpleName)
        }
    }

    private companion object {
        const val PAUSE_MILLIS = 200L
        const val LAST_CALLS_SECONDS = 10L
        val log: Logger = LoggerFactory.getLogger(AssignmentWorker::class.java)
    }
}
