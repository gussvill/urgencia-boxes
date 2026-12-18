package dev.urgencia.app

import org.springframework.stereotype.Component

/**
 * The two scenarios of the orders, `retry` and `outage`. Both open a live run with the visit of CA5 and CA6, PAC-103
 * triaged in C2 at 01:00, and the clock at that instant. Once the run is open, the simulator of Camas is set for that run
 * only, as the cases set it: `retry` fails twice and then reserves, and `outage` takes Camas down as the action `outage`
 * does, so `restore` brings back the mode the run had and a probe can read Camas again. Asignaciones is asked outside
 * the transaction that opened the run: until it answers, the request is refused, and the same request under the same key
 * goes on from the run it opened.
 */
@Component
class OrderScenarios(private val processor: EventProcessor, private val orders: OrderService) : ScenarioLoader {
    override fun offers(scenario: String): Boolean = scenario in SCENARIOS

    override fun load(runId: String, scenario: String) {
        require(offers(scenario)) { "unknown scenario" }
        val script = CaseScripts.order()
        processor.seed(runId, script.events, script.until, script.allowed)
    }

    /**
     * Sets the simulator of [runId], the run that [scenario] opened for [session]. Returns whether it is set; a scenario
     * of another loader has nothing to set. Both steps carry keys of the run, so repeating them repeats nothing.
     */
    fun prepare(session: String, runId: String, scenario: String): Boolean {
        val reply = when (scenario) {
            RETRY -> orders.simulate(session, "$runId-mode", requireNotNull(CaseScripts.simulation(CaseId.CA5)), null, runId)
            OUTAGE -> orders.outageOf(session, "$runId-outage", runId)
            else -> return true
        }
        return reply.status == 200
    }

    private companion object {
        const val RETRY = "retry"
        const val OUTAGE = "outage"
        val SCENARIOS = setOf(RETRY, OUTAGE)
    }
}
