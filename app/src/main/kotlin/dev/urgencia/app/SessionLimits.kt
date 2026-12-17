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
    val importBody: DataSize,
) {
    init {
        val counts = listOf(openingsPerMinute, writesPerMinute, runsPerSession)
        val sizes = listOf(body, importBody)
        require(counts.all { it > 0 } && sizes.all { it.toBytes() > 0 }) { "Every session limit must be positive" }
    }
}
