package dev.urgencia.assignments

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

/** A whole answer of another service. [json] is null when the body is not one JSON document. */
class Exchange(val status: Int, val json: Any?) {
    fun field(name: String): Any? = (json as? Map<*, *>)?.get(name)
}

/** An answer counts when its last byte arrived within the limit, the limit included. */
internal fun inTime(elapsed: Duration, limit: Duration): Boolean = elapsed <= limit

/**
 * Calls another service within a limit that covers the whole answer, its body included. It follows no redirect and
 * repeats nothing: a second request would be a send that the budget does not know about.
 */
class HttpCaller(base: String, private val limit: Duration) {
    private val base = base.trimEnd('/').also {
        val address = URI.create(it)
        require(address.scheme in setOf("http", "https") && address.host != null && address.userInfo == null) { "invalid base address" }
    }
    private val client = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(limit)
        .build()

    fun get(path: String, headers: Map<String, String>): Exchange? = call(request(path, headers).GET())

    fun post(path: String, headers: Map<String, String>, body: String): Exchange? = call(
        request(path, headers).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)),
    )

    private fun request(path: String, headers: Map<String, String>): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create(base + path)).also { headers.forEach(it::header) }

    /** Null when there was no whole answer in time, whatever the reason. The other service may have done its work. */
    private fun call(request: HttpRequest.Builder): Exchange? {
        val begun = System.nanoTime()
        val pending = client.sendAsync(request.build()) { Bounded() }
        return try {
            val response = pending.get(limit.toNanos(), TimeUnit.NANOSECONDS)
            val elapsed = Duration.ofNanos(System.nanoTime() - begun)
            if (inTime(elapsed, limit)) Exchange(response.statusCode(), JsonText.read(response.body())) else null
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
        const val LARGEST_BODY = 256 * 1024
    }
}

/**
 * The bed system over HTTP. By default it uses only the two routes of the official interface. The private extension,
 * which reads one key, is used when the deployment asks for it. Neither can prove that a key will never get a box.
 */
class HttpBeds(
    base: String,
    private val token: String,
    private val shared: Boolean,
    private val extension: Boolean,
    limit: Duration = Budget.WAIT,
) : Beds {
    private val http = HttpCaller(base, limit)

    override fun assign(identity: Identity): Answer {
        val body = JsonText.write(linkedMapOf("paciente_id" to identity.patientId, "clave" to identity.operationId))
        val answer = http.post("/asignar", context(identity.runId), body) ?: return Expired
        return when (answer.status) {
            200 -> box(answer.field("box"))?.takeIf { answer.field("paciente_id") == identity.patientId }?.let(::Assigned) ?: Expired
            // A refused credential, or a turn the bed system cannot serve now, reserved nothing and can be repaired.
            403, 503 -> Failed
            409 -> when (val code = answer.field("code")) {
                "no_capacity" -> NoCapacity
                in REASONS -> Rejected(code as String)
                else -> Rejected("conflict")
            }
            400, 415, 422 -> Rejected("invalid_operation")
            else -> Expired
        }
    }

    override fun read(key: Key): Reading = if (extension) readKey(key) else readList(key.runId)

    private fun readList(runId: String): Reading {
        val answer = http.get("/estado", context(runId))
        val list = (answer?.json as? List<*>)?.takeIf { answer.status == 200 } ?: return Unreadable
        val entries = list.map {
            val entry = it as? Map<*, *>
            Entry(entry?.get("paciente_id") as? String ?: return Unreadable, box(entry["box"]) ?: return Unreadable)
        }
        return Listed(entries)
    }

    private fun readKey(key: Key): Reading {
        val answer = http.get("/internal/v1/reservations/${key.operationId}?runId=${key.runId}", context(key.runId)) ?: return Unreadable
        if (answer.status == 404 && answer.field("code") == "reservation_not_found") return NotFound
        if (answer.status != 200 || answer.field("operationId") != key.operationId) return Unreadable
        box(answer.field("box"))?.let { return Found(it) }
        // It refused the key without reserving. As with an absence, that does not close the key.
        return if (answer.field("resolution") in setOf("no_capacity", "permanent_error")) NotFound else Unreadable
    }

    override fun release(identity: Identity, box: String): Command = command(
        "/internal/v1/reservations/${identity.operationId}/release",
        identity.runId,
        linkedMapOf("runId" to identity.runId, "visitId" to identity.visitId, "box" to box),
    )

    override fun simulate(runId: String, mode: Mode): Command =
        command("/internal/v1/simulation", runId, linkedMapOf("runId" to runId, "mode" to mode.wire))

    /**
     * The private commands do not exist in the isolated profile, which only knows the official interface. A refused
     * credential, or a turn the bed system cannot serve now, changed nothing and can be asked again, as with a send.
     */
    private fun command(path: String, runId: String, body: Map<String, String>): Command {
        if (!shared) return Command.REFUSED
        return when (http.post(path, context(runId), JsonText.write(body))?.status) {
            in 200..299 -> Command.DONE
            403 -> Command.UNAVAILABLE
            in 400..499 -> Command.REFUSED
            else -> Command.UNAVAILABLE
        }
    }

    private fun context(runId: String): Map<String, String> =
        if (shared) mapOf("X-Run-Id" to runId, "X-Service-Token" to token) else emptyMap()

    private companion object {
        val REASONS = setOf("key_conflict", "patient_conflict", "key_closed")
    }
}

/** Urgencia over HTTP, through its private routes. */
class HttpUrgency(base: String, token: String, limit: Duration = Budget.WAIT) : Urgency {
    private val http = HttpCaller(base, limit)
    private val headers = mapOf("X-Service-Token" to token)

    override fun eligibility(key: Key): Eligibility {
        val answer = http.get("/internal/v1/operations/${key.operationId}/eligibility?runId=${key.runId}", headers) ?: return Unreachable
        if (answer.status == 404) return UnknownOperation
        if (answer.status != 200) return Unreachable
        val (run, operation, visit, patient) = listOf("runId", "operationId", "visitId", "patientId")
            .map { identifier(answer.field(it)) ?: return Unreachable }
        val eligible = answer.field("eligible") as? Boolean ?: return Unreachable
        val reason = answer.field("blockedReason")
        val hold = Hold.entries.find { it.wire == reason }
        if (reason != null && (eligible || hold == null)) return Unreachable
        return Known(Identity(run, operation, visit, patient), eligible, hold)
    }

    override fun deliver(notice: Notice): Command =
        when (http.post("/internal/v1/operations/${notice.key.operationId}/results", headers, notice.body)?.status) {
            in 200..299 -> Command.DONE
            // Repeating the same document cannot change these. A refused credential or an excess of calls can be repaired.
            400, 404, 409, 415, 422 -> Command.REFUSED
            else -> Command.UNAVAILABLE
        }
}
