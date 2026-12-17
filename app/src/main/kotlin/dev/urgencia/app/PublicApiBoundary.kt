package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

const val SESSION_COOKIE = "URGENCY_SESSION"
const val SESSION_ATTRIBUTE = "dev.urgencia.app.session"

/** A repeated header is ambiguous, so it counts as missing. */
fun HttpServletRequest.single(header: String): String? = getHeaders(header).toList().singleOrNull()

fun HttpServletRequest.sessionCookie(): String? =
    cookies.orEmpty().filter { it.name == SESSION_COOKIE }.singleOrNull()?.value

private fun HttpServletRequest.writes(): Boolean = method !in setOf("GET", "HEAD")

/** Only the published origins can write, with small bodies. No response of the API may be stored. */
class RequestGuard(private val origins: Set<String>, private val maxBodyBytes: Long) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        response.setHeader("Cache-Control", "no-store")
        if (!request.writes()) return true
        if (request.single("Origin").orEmpty() !in origins) throw ApiFailure(403, "origin_rejected")
        // A chunked body does not declare its size.
        if (request.getHeader("Transfer-Encoding") != null || request.contentLengthLong > maxBodyBytes) {
            throw ApiFailure(413, "payload_too_large")
        }
        return true
    }
}

/** Identity comes from the session cookie only. Internal identity headers are never read here. */
class SessionGuard(private val sessions: Sessions) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val session = sessions.authenticate(request.sessionCookie(), request.single("X-CSRF-Token"), request.writes())
        request.setAttribute(SESSION_ATTRIBUTE, session)
        return true
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SessionLimits::class)
class PublicApiBoundary(
    private val sessions: Sessions,
    private val limits: SessionLimits,
    @Value("\${urgency.allowed-origins}") private val origins: Set<String>,
) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        // Each route has one body limit. A new route gets the small one unless it is listed here.
        registry.addInterceptor(RequestGuard(origins, limits.importBody.toBytes())).addPathPatterns(IMPORTS)
        registry.addInterceptor(RequestGuard(origins, limits.body.toBytes())).addPathPatterns("/api/v1/**")
            .excludePathPatterns(IMPORTS)
        // New routes need a session unless they are listed here.
        registry.addInterceptor(SessionGuard(sessions)).addPathPatterns("/api/v1/**")
            .excludePathPatterns("/api/v1/health", "/api/v1/bootstrap", "/api/v1/sessions")
    }

    private companion object {
        const val IMPORTS = "/api/v1/imports"
    }
}
