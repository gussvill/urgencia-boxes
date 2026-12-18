package dev.urgencia.app

import java.time.Duration
import java.time.Instant

/** What a case does to its new run: the events it applies, the instant it moves the clock to and the outcomes it expects. */
class CaseScript(val events: List<IncomingEvent>, val until: Instant, val allowed: Set<Outcome> = setOf(Outcome.ACCEPTED))

/**
 * The runs the cases start from. Their events are synthetic and say nothing of any person. A case that orders a box
 * has its mode for the simulator of Camas in [simulation]; the day of the official package has no script, because the
 * package is not in the repository.
 */
object CaseScripts {
    fun of(case: CaseId): CaseScript? = when (case) {
        // The isolated queue at 11:05: PAC-104 waited 245 min in C4, so it has risen to C3.
        CaseId.CA1, CaseId.CA2 -> CaseScript(
            person(104, "06:55", "07:00", 4) + person(101, "09:55", "10:00", 3) + person(102, "10:00", "10:05", 4) +
                person(103, "10:15", "10:20", 2),
            wall("11:05"),
        )
        // The triage of PAC-101 arrives twice with the same identifier and content.
        CaseId.CA3 -> CaseScript(
            person(101, "09:55", "10:00", 3) + person(101, "09:55", "10:00", 3).last(),
            wall("11:05"),
            setOf(Outcome.ACCEPTED, Outcome.DUPLICATE),
        )
        // The discharge of a visit that has no triage yet is not a valid step.
        CaseId.CA4 -> CaseScript(
            listOf(
                IncomingEvent("visit-104", "PAC-104", EventKind.ARRIVAL, wall("10:00"), null, null),
                IncomingEvent("discharge-104", "PAC-104", EventKind.DISCHARGE, wall("10:10"), null, null),
            ),
            wall("10:30"),
            setOf(Outcome.ACCEPTED, Outcome.REJECTED),
        )
        // The visit of the order with the clock five minutes later.
        CaseId.CA5, CaseId.CA6 -> order(wall("01:05"))
        // Five C3 at 10:55 and the clock one hour later: two saturation alerts.
        CaseId.R7 -> CaseScript(
            listOf(201 to "10:30", 202 to "10:35", 203 to "10:40", 204 to "10:45", 205 to "10:55")
                .flatMap { (number, triage) -> person(number, wall(triage).minusSeconds(300), wall(triage), 3) },
            wall("11:55"),
        )
        CaseId.JORNADA -> null
    }

    /**
     * One visit in C2 for the order of a box, PAC-103 triaged at 01:00, early in the day as in the timeline of the outage,
     * with the clock at [until]. The scenarios `retry` and `outage` start from it with the clock at the triage.
     */
    fun order(until: Instant = wall("01:00")): CaseScript = CaseScript(person(103, "00:55", "01:00", 2), until)

    /** The mode that Camas has to simulate before the order of the case, or null when the case orders nothing. */
    fun simulation(case: CaseId): String? = when (case) {
        CaseId.CA5 -> "fail_twice"
        CaseId.CA6 -> "offline"
        else -> null
    }

    /** The arrival and the triage of PAC-[number]. */
    private fun person(number: Int, arrival: String, triage: String, category: Int): List<IncomingEvent> =
        person(number, wall(arrival), wall(triage), category)

    private fun person(number: Int, arrival: Instant, triage: Instant, category: Int): List<IncomingEvent> = listOf(
        IncomingEvent("visit-$number", "PAC-$number", EventKind.ARRIVAL, arrival, null, null),
        IncomingEvent("triage-$number", "PAC-$number", EventKind.TRIAGE, triage, category, null),
    )

    /** The instant of `HH:mm` on the day of the shift, in Santiago time. */
    private fun wall(time: String): Instant =
        RunClock.ORIGIN + Duration.ofHours(time.substringBefore(':').toLong()) + Duration.ofMinutes(time.substringAfter(':').toLong())
}
