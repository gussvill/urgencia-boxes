package dev.urgencia.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/** The private boundary of Urgencia: where the credential filter applies and what it answers, and storage failures. */
class PrivateRoutesTest {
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
    fun aStorageFailureIsLoggedForTheOperatorAndAnsweredWithoutDetails() {
        val logger = LoggerFactory.getLogger(ApiErrors::class.java) as Logger
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(captured)
        try {
            val answer = ApiErrors().storage(DataAccessResourceFailureException("connection refused"))
            assertEquals(503, answer.statusCode.value())
            assertEquals(mapOf("code" to "storage_unavailable"), answer.body)
        } finally {
            logger.detachAppender(captured)
        }
        val event = captured.list.single()
        assertEquals(Level.ERROR, event.level)
        assertEquals("Session storage failed", event.formattedMessage)
        assertNotNull(event.throwableProxy)
    }
}
