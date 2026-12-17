package dev.urgencia.app

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodySubscribers
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import tools.jackson.databind.json.JsonMapper

/**
 * Asignaciones over HTTP, with the credential that it expects from Urgencia. Each call waits for the whole answer
 * within one limit, follows no redirect and repeats nothing: whether to ask again is the decision of the caller.
 */
class HttpAssignments(base: String, private val token: String, private val limit: Duration = Duration.ofSeconds(5)) : AssignmentsGateway {
    private val base = base.trim().trimEnd('/').also {
        val address = URI.create(it)
        require(address.scheme in setOf("http", "https") && address.host != null && address.userInfo == null) { "invalid base address" }
    }
    private val client = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(limit)
        .build()
    private val json = JsonMapper()

    /** The operation is the key of the order, so a repeated request reaches the same reservation. */
    override fun request(runId: String, order: Order): GatewayAnswer? = post(
        "/internal/v1/assignments",
        linkedMapOf("runId" to runId, "visitId" to order.visitId, "operationId" to order.operationId, "patientId" to order.patientId),
        order.operationId,
    )

    override fun reconcile(runId: String, operationId: String): GatewayAnswer? =
        post("/internal/v1/assignments/$operationId/reconcile", linkedMapOf("runId" to runId))

    override fun release(runId: String, order: Order): GatewayAnswer? = post(
        "/internal/v1/assignments/${order.operationId}/release",
        linkedMapOf("runId" to runId, "visitId" to order.visitId, "box" to order.box),
    )

    override fun simulate(runId: String, mode: String): GatewayAnswer? =
        post("/internal/v1/simulation", linkedMapOf("runId" to runId, "mode" to mode))

    private fun post(path: String, body: Map<String, Any?>, key: String? = null): GatewayAnswer? {
        if (!SAFE.matches(path)) return null
        val request = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(limit)
            .header("X-Service-Token", token)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
        key?.let { request.header("Idempotency-Key", it) }
        return call(request.build())
    }

    /** Null when there was no whole answer in time, whatever the reason. Asignaciones may have done its work. */
    private fun call(request: HttpRequest): GatewayAnswer? {
        val pending = client.sendAsync(request) { Bounded() }
        return try {
            val response = pending.get(limit.toNanos(), TimeUnit.NANOSECONDS)
            val fields = runCatching { EventInput.fields(response.body().decodeToString()) }.getOrNull()
            GatewayAnswer(response.statusCode(), fields.orEmpty())
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            pending.cancel(true)
        }
    }

    /** Keeps a body in memory up to a size that no valid answer reaches. */
    private class Bounded : HttpResponse.BodySubscriber<ByteArray> {
        private val whole = BodySubscribers.ofByteArray()
        private var left = LARGEST_BODY
        private var source: Flow.Subscription? = null

        override fun getBody() = whole.body

        override fun onSubscribe(subscription: Flow.Subscription) {
            source = subscription
            whole.onSubscribe(subscription)
        }

        override fun onNext(item: List<ByteBuffer>) {
            left -= item.sumOf { it.remaining() }
            if (left >= 0) return whole.onNext(item)
            source?.cancel()
            whole.onError(IOException("answer too large"))
        }

        override fun onError(failure: Throwable) = whole.onError(failure)

        override fun onComplete() = whole.onComplete()
    }

    private companion object {
        const val LARGEST_BODY = 64 * 1024

        /** The operations come from this service, but a path is only built from the characters of an identifier. */
        val SAFE = Regex("/internal/v1/[A-Za-z0-9_/-]+")
    }
}

/** No address of Asignaciones: nothing leaves, so every order waits and every control that needs it is refused. */
object NoAssignments : AssignmentsGateway {
    override fun request(runId: String, order: Order): GatewayAnswer? = null

    override fun reconcile(runId: String, operationId: String): GatewayAnswer? = null

    override fun release(runId: String, order: Order): GatewayAnswer? = null

    override fun simulate(runId: String, mode: String): GatewayAnswer? = null
}
