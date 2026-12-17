package dev.urgencia.assignments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class ServiceCredentialFilterTest {
    @Test
    fun aServiceWithoutItsOwnCredentialAcceptsNobody() {
        for (configured in listOf("", "  ")) {
            for (supplied in listOf(null, configured)) {
                val request = MockHttpServletRequest("GET", "/internal/unknown")
                supplied?.let { request.addHeader("X-Service-Token", it) }
                val response = MockHttpServletResponse()
                val chain = MockFilterChain()
                ServiceCredentialFilter(configured).doFilter(request, response, chain)
                assertEquals(403, response.status)
                assertNull(chain.request)
            }
        }
    }
}
