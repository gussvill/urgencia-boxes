package dev.urgencia.app

import org.springframework.stereotype.Component

/**
 * Opens another run for a session and makes it the active one, as one step with whatever the caller does next in
 * its transaction. The caller holds the lock of the session. A session that used its quota of runs is refused.
 */
fun interface RunOpening {
    fun open(session: String): RunRef
}

/** The runs of a session are the ones the session layer keeps, so opening one is that layer's step. */
@Component
class SessionRunOpening(private val sessions: Sessions) : RunOpening {
    override fun open(session: String): RunRef = sessions.nextRun(session).let { RunRef(it.runId, it.ordinal) }
}
