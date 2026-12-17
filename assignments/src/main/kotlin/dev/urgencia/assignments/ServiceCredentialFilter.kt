package dev.urgencia.assignments

import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.security.MessageDigest
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Closes the private routes before routing: the caller must present the one credential issued for this service. */
class ServiceCredentialFilter(private val credential: String) : Filter {
    override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
        val supplied = (request as HttpServletRequest).getHeaders("X-Service-Token").toList().singleOrNull().orEmpty()
        if (credential.isNotBlank() && MessageDigest.isEqual(credential.toByteArray(), supplied.toByteArray())) {
            chain.doFilter(request, response)
            return
        }
        (response as HttpServletResponse).status = HttpServletResponse.SC_FORBIDDEN
        response.contentType = "application/json"
        response.writer.write("""{"code":"forbidden"}""")
    }
}

@Configuration(proxyBeanMethods = false)
class PrivateRoutes {
    @Bean
    fun serviceCredentialFilter(
        @Value("\${service.assignments-token:}") credential: String,
    ): FilterRegistrationBean<ServiceCredentialFilter> =
        FilterRegistrationBean(ServiceCredentialFilter(credential)).apply { addUrlPatterns("/internal/*") }
}
