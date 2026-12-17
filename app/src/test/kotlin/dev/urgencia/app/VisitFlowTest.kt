package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The transitions of a visit and what ends one (E1, E3). */
class VisitFlowTest {
    private val ten = Instant.parse("2026-12-16T13:00:00Z")

    private fun event(kind: EventKind, at: Instant = ten, id: String = "EV-N") =
        IncomingEvent(id, "PAC-1", kind, at, if (kind == EventKind.TRIAGE) 3 else null, if (kind == EventKind.CARE_START) "BOX-1" else null)

    private fun accepted(kind: EventKind, visit: String = "EV-1", at: Instant = ten) = StoredEvent(
        1, "EV-1", true, "PAC-1", kind, at, null, null, Outcome.ACCEPTED, null, visit, 1, kind.from, kind.to, null,
    )

    @Test
    fun aPatientWithoutAVisitCanOnlyArrive() {
        assertEquals(Admit("EV-N", "none", "waiting_triage"), VisitFlow.decide(null, event(EventKind.ARRIVAL)))
        for (kind in EventKind.entries - EventKind.ARRIVAL) {
            assertEquals(Refuse(VisitFlow.INVALID_TRANSITION), VisitFlow.decide(null, event(kind)), kind.name)
        }
    }

    @Test
    fun eachStateAcceptsExactlyTheNextEventOfTheVisit() {
        val steps = listOf(
            EventKind.ARRIVAL to EventKind.TRIAGE,
            EventKind.TRIAGE to EventKind.CARE_START,
            EventKind.CARE_START to EventKind.DISCHARGE,
            EventKind.CARE_START to EventKind.HOSPITALIZATION,
        )
        for ((last, next) in steps) {
            val verdict = VisitFlow.decide(accepted(last), event(next, ten.plusSeconds(60)))
            assertEquals(Admit("EV-1", next.from, next.to), verdict, "$last then $next")
        }
        for (last in listOf(EventKind.ARRIVAL, EventKind.TRIAGE, EventKind.CARE_START)) {
            for (next in EventKind.entries.filter { it.from != last.to }) {
                assertEquals(Refuse(VisitFlow.INVALID_TRANSITION), VisitFlow.decide(accepted(last), event(next, ten.plusSeconds(60))), "$last then $next")
            }
        }
    }

    @Test
    fun aClosedVisitAcceptsOnlyAnArrivalWhichStartsAnotherVisit() {
        for (closing in listOf(EventKind.DISCHARGE, EventKind.HOSPITALIZATION)) {
            val last = accepted(closing)
            assertEquals(Admit("EV-N", "none", "waiting_triage"), VisitFlow.decide(last, event(EventKind.ARRIVAL, ten.plusSeconds(60))))
            assertEquals(Refuse(VisitFlow.INVALID_TRANSITION), VisitFlow.decide(last, event(EventKind.DISCHARGE, ten.plusSeconds(60))))
        }
    }

    @Test
    fun theSameInstantIsAllowedAndAnEarlierOneIsNot() {
        val last = accepted(EventKind.ARRIVAL)

        assertEquals(Admit("EV-1", "waiting_triage", "waiting"), VisitFlow.decide(last, event(EventKind.TRIAGE, ten)))
        assertEquals(Refuse(VisitFlow.TIME_REGRESSION), VisitFlow.decide(last, event(EventKind.TRIAGE, ten.minusNanos(1000))))
        // The state is checked first: a wrong event is an invalid transition whatever its date.
        assertEquals(Refuse(VisitFlow.INVALID_TRANSITION), VisitFlow.decide(last, event(EventKind.DISCHARGE, ten.minusSeconds(60))))
    }
}
