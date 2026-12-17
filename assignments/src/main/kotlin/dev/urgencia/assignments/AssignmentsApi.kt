package dev.urgencia.assignments

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController

/** The private routes of the orders. Only Urgencia calls them, with the credential of this service. */
@RestController
class AssignmentsApi(private val services: ObjectProvider<Assignments>) {
    fun request(request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.notFound().build()

    fun state(operationId: String, runId: String?): ResponseEntity<Any> = ResponseEntity.notFound().build()

    fun reconcile(operationId: String, request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.notFound().build()

    fun release(operationId: String, request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.notFound().build()

    fun simulation(request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.notFound().build()

    fun storage(failure: Exception): ResponseEntity<Any> = ResponseEntity.notFound().build()
}
