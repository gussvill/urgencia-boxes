package dev.urgencia.beds

import javax.sql.DataSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wires the simulator from the environment: `beds.seed`, `beds.fast-mode` (every wait divided by ten) and
 * `beds.capacity`. The isolated profile starts in its `beds.scenario`; a shared turn starts in the package
 * behaviour (`normal`) until a private control changes it.
 */
@Configuration(proxyBeanMethods = false)
class BedsSimulatorConfiguration {
    @Bean
    fun bedSimulator(
        dataSource: ObjectProvider<DataSource>,
        pause: ObjectProvider<Pause>,
        @Value("\${beds.scope:}") scope: String,
        @Value("\${beds.store:}") store: String,
        @Value("\${beds.scenario:}") scenario: String,
        @Value("\${beds.seed:${BedSimulator.DEFAULT_SEED}}") seed: Long,
        @Value("\${beds.fast-mode:false}") fast: Boolean,
        @Value("\${beds.capacity:10}") capacity: Int,
    ): BedSimulator {
        val initial = if (scope == "isolated") SimulationMode.parse(scenario) else null
        return BedSimulator(
            selectRunStore(store, dataSource.ifAvailable),
            pause.getIfAvailable { Pause.SYSTEM },
            seed,
            fast,
            capacity,
            initial ?: SimulationMode.NORMAL,
        )
    }
}
