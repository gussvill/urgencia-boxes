package dev.urgencia.app

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize

/** Proposed limits. Their values are in application.properties and any deployment can replace them. */
@ConfigurationProperties("urgency.limits")
class SessionLimits(
    val openingsPerMinute: Int,
    val writesPerMinute: Int,
    val runsPerSession: Int,
    val body: DataSize,
) {
    init {
        val counts = listOf(openingsPerMinute, writesPerMinute, runsPerSession)
        require(counts.all { it > 0 } && body.toBytes() > 0) { "Every session limit must be positive" }
    }
}
