package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** The orders of the run of the session and the controls of a person. */
@RestController
@RequestMapping("/api/v1")
class OrdersApi(private val service: OrderService, private val scope: RunScope) {
    @PostMapping("/dispatches", "/control", "/simulation")
    fun act(request: HttpServletRequest): ResponseEntity<String> = ResponseEntity.status(501).body("{}")
}

/** The private routes that Asignaciones calls. */
@RestController
@RequestMapping("/internal/v1/operations/{operationId}")
class OperationsApi(private val service: OrderService) {
    @PostMapping("/results")
    fun results(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<String> =
        ResponseEntity.status(501).body("{}")
}
