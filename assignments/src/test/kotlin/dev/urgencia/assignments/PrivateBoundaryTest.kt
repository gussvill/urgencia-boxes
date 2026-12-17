package dev.urgencia.assignments

import jakarta.servlet.RequestDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/** The private boundary of Asignaciones: where the credential filter applies, what it answers, the error document. */
class PrivateBoundaryTest {
    @Test
    fun theCredentialFilterGuardsOnlyThePrivateRoutes() {
        val registration = PrivateRoutes().serviceCredentialFilter("credential")
        assertEquals(listOf("/internal/*"), registration.urlPatterns.toList())
    }

    @Test
    fun aRefusedCallGetsAJsonDocumentAndNeverReachesTheRoute() {
        val request = MockHttpServletRequest("GET", "/internal/unknown").apply { addHeader("X-Service-Token", "other") }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        ServiceCredentialFilter("credential").doFilter(request, response, chain)
        assertEquals(403, response.status)
        assertEquals("application/json", response.contentType)
        assertEquals("""{"code":"forbidden"}""", response.contentAsString)
        assertNull(chain.request)
    }

    @Test
    fun theOwnCredentialPassesThrough() {
        val request = MockHttpServletRequest("GET", "/internal/unknown").apply { addHeader("X-Service-Token", "credential") }
        val chain = MockFilterChain()
        ServiceCredentialFilter("credential").doFilter(request, MockHttpServletResponse(), chain)
        assertNotNull(chain.request)
    }

    @Test
    fun theErrorDocumentCarriesOnlyTheCodeOfTheStatus() {
        fun answer(status: Any?) = ErrorResponses().error(
            MockHttpServletRequest("GET", "/error").apply { status?.let { setAttribute(RequestDispatcher.ERROR_STATUS_CODE, it) } },
        )
        assertEquals(404 to mapOf("code" to "not_found"), answer(null).let { it.statusCode.value() to it.body })
        assertEquals(404 to mapOf("code" to "not_found"), answer("500").let { it.statusCode.value() to it.body })
        assertEquals(405 to mapOf("code" to "method_not_allowed"), answer(405).let { it.statusCode.value() to it.body })
        assertEquals(599 to mapOf("code" to "error"), answer(599).let { it.statusCode.value() to it.body })
        assertEquals("no-store", answer(500).headers.cacheControl)
    }
}
