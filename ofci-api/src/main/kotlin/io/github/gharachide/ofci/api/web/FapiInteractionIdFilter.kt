package io.github.gharachide.ofci.api.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

/** Aceita (ou gera) um `x-fapi-interaction-id`, devolve na resposta e coloca no MDC para os logs. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class FapiInteractionIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val id =
            request
                .getHeader(HEADER)
                ?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
                ?: UUID.randomUUID().toString()
        response.setHeader(HEADER, id)
        MDC.put(MDC_KEY, id)
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove(MDC_KEY)
        }
    }

    override fun shouldNotFilterAsyncDispatch() = false

    companion object {
        const val HEADER = "x-fapi-interaction-id"
        const val MDC_KEY = "fapiInteractionId"
    }
}
