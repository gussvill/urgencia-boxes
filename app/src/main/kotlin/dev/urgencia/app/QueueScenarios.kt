package dev.urgencia.app

import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

/**
 * The scenarios a session can start besides the empty one: what the run holds when it begins. A loader is asked first
 * whether it offers the scenario, so a scenario that nobody offers opens no run, and then it fills the run that the
 * session layer just opened, in the transaction that opens it.
 */
interface ScenarioLoader {
    fun offers(scenario: String): Boolean

    /** Fills the new live run [runId] with the scenario. It must offer it. */
    fun load(runId: String, scenario: String)

    companion object {
        /** The loader of a session layer that has no scenario to offer. */
        val NONE: ScenarioLoader = object : ScenarioLoader {
            override fun offers(scenario: String) = false

            override fun load(runId: String, scenario: String) = throw IllegalArgumentException("unknown scenario")
        }

        /** The [loaders] as one: a scenario is offered when one of them offers it, and that one loads it. */
        fun of(loaders: List<ScenarioLoader>): ScenarioLoader = loaders.singleOrNull() ?: object : ScenarioLoader {
            override fun offers(scenario: String) = loaders.any { it.offers(scenario) }

            override fun load(runId: String, scenario: String) =
                (loaders.firstOrNull { it.offers(scenario) } ?: NONE).load(runId, scenario)
        }
    }
}

/**
 * The two scenarios of the queue. `queue` is the isolated case of the criteria at 11:05: the eight events of PAC-101 to
 * PAC-104 and the clock at the cut, so PAC-104 has already risen to C3. `saturation` has five C3 waiting at 10:55, the
 * instant the fifth one is triaged, so the first saturation alert is there and the next one is due an hour later. Both
 * open a live run, and their events are synthetic.
 */
@Component
class QueueScenarios(private val processor: EventProcessor) : ScenarioLoader {
    override fun offers(scenario: String): Boolean = scenario in setOf("queue", "saturation")

    override fun load(runId: String, scenario: String) {
        when (scenario) {
            "queue" -> processor.seed(
                runId,
                person(104, "06:55", "07:00", 4) + person(101, "09:55", "10:00", 3) + person(102, "10:00", "10:05", 4) +
                    person(103, "10:15", "10:20", 2),
                wall("11:05"),
            )
            "saturation" -> processor.seed(
                runId,
                listOf(201 to "10:30", 202 to "10:35", 203 to "10:40", 204 to "10:45", 205 to "10:55")
                    .flatMap { (number, triage) -> person(number, wall(triage).minusSeconds(300), wall(triage), 3) },
                wall("10:55"),
            )
            else -> throw IllegalArgumentException("unknown scenario")
        }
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
