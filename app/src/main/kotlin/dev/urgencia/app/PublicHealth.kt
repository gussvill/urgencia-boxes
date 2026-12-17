package dev.urgencia.app

import org.springframework.boot.health.actuate.endpoint.HealthEndpoint
import org.springframework.boot.health.contributor.Status
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class PublicHealth(private val health: HealthEndpoint) {
    // Only the app's readiness group, never remote services or infrastructure details.
    @GetMapping("/api/v1/health")
    fun publicHealth(): ResponseEntity<Map<String, String>> =
        if (health.healthForPath("readiness")?.status == Status.UP) {
            ResponseEntity.ok(mapOf("status" to "ok"))
        } else {
            ResponseEntity.status(503).build()
        }
}
