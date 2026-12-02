package io.github.gharachide.ofci.mock.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

const val FAPI_INTERACTION_ID = "x-fapi-interaction-id"

/**
 * Ecoa o `x-fapi-interaction-id` recebido (ou gera um) e o coloca no MDC, para que os logs
 * das duas pontas possam ser correlacionados pelo mesmo id.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class FapiInteractionIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val id =
            request.getHeader(FAPI_INTERACTION_ID)?.takeIf { runCatching { UUID.fromString(it) }.isSuccess } ?: UUID.randomUUID().toString()
        response.setHeader(FAPI_INTERACTION_ID, id)
        MDC.put("fapiInteractionId", id)
        MDC.put(
            "bank",
            request.requestURI
                .split('/')
                .getOrNull(1)
                .orEmpty(),
        )
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove("fapiInteractionId")
            MDC.remove("bank")
        }
    }
}
