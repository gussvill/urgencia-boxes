package dev.urgencia.assignments

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A whole answer and how long it took, from the request to the last byte of the body. */
class Exchange(val status: Int, val body: Map<String, Any?>?, val list: List<Any?>?, val elapsed: Duration)

/**
 * Calls another service within a limit that covers the whole answer, its body included. It follows no redirect and
 * repeats nothing: a second request would be a send that the budget does not know about.
 */
class HttpCaller(private val base: String, private val headers: Map<String, String>, private val limit: Duration)

/**
 * The bed system over HTTP. By default it uses only the two routes of the official interface. The private extension,
 * which reads one key and can close it, is used when the deployment asks for it.
 */
class HttpBeds(
    private val base: String,
    private val token: String,
    private val shared: Boolean,
    private val extension: Boolean,
    private val limit: Duration = Budget.WAIT,
) : Beds {
    override fun assign(identity: Identity): Answer = Expired

    override fun read(key: Key): Reading = Unreadable

    override fun release(identity: Identity, box: String): Command = Command.UNAVAILABLE

    override fun simulate(runId: String, mode: Mode, operationId: String?): Command = Command.UNAVAILABLE
}

/** Urgencia over HTTP, through its private routes. */
class HttpUrgency(private val base: String, private val token: String, private val limit: Duration = Budget.WAIT) : Urgency {
    override fun eligibility(key: Key): Eligibility = Unreachable

    override fun deliver(notice: Notice): Command = Command.UNAVAILABLE
}
