package io.github.gharachide.ofci.mock.web

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
class ErrorHandler(
    private val messages: org.springframework.beans.factory.ObjectProvider<io.github.gharachide.ofci.mock.payments.PaymentMessages>,
    private val tokens: io.github.gharachide.ofci.mock.auth.Tokens,
    private val mapper: com.fasterxml.jackson.databind.ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(OfbException::class)
    fun ofb(
        e: OfbException,
        request: jakarta.servlet.http.HttpServletRequest,
        response: jakarta.servlet.http.HttpServletResponse,
    ): ResponseEntity<*>? {
        log.info("Requisição recusada: {} {}", e.code, e.message)
        // Na API de pagamentos, os erros também saem assinados pelo banco (application/jwt).
        PAYMENTS_PATH.find(request.requestURI)?.let { match ->
            val clientId = request.getHeader("Authorization")?.let { clientOf(match.groupValues[1], it) }
            if (clientId != null) {
                val envelope =
                    ErrorEnvelope(
                        listOf(OfbError(e.code, e.status.reasonPhrase, e.message ?: e.code)),
                        Meta(totalRecords = 1, totalPages = 1),
                    )
                return messages.getObject().signed(match.groupValues[1], clientId, e.status, envelope)
            }
            // Token desconhecido: não há para quem assinar. Responde em JSON, mesmo que o cliente
            // só aceite application/jwt, escrevendo direto na resposta (sem negociação de conteúdo).
            response.status = e.status.value()
            response.contentType = "application/json"
            mapper.writeValue(
                response.outputStream,
                ErrorEnvelope(listOf(OfbError(e.code, e.status.reasonPhrase, e.message ?: e.code)), Meta(totalRecords = 1, totalPages = 1)),
            )
            return null
        }
        // Endpoints OAuth respondem no formato da RFC 6749; as APIs de negócio, no envelope do OFB.
        if (e.code.matches(OAUTH_ERROR)) {
            return ResponseEntity.status(e.status).body(mapOf("error" to e.code, "error_description" to e.message))
        }
        return error(e.status, e.code, e.message ?: e.code)
    }

    @ExceptionHandler(MissingServletRequestParameterException::class, MissingRequestHeaderException::class, IllegalArgumentException::class)
    fun badRequest(e: Exception) = error(HttpStatus.BAD_REQUEST, "PARAMETRO_INVALIDO", e.message ?: "Requisição inválida")

    private fun error(
        status: HttpStatus,
        code: String,
        detail: String,
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(status)
            .body(ErrorEnvelope(listOf(OfbError(code, status.reasonPhrase, detail)), Meta(totalRecords = 1, totalPages = 1)))

    private fun clientOf(
        bankId: String,
        authorization: String,
    ): String? = runCatching { tokens.peekClientId(bankId, authorization) }.getOrNull()

    private companion object {
        val OAUTH_ERROR = Regex("^[a-z_]+$")
        val PAYMENTS_PATH = Regex("^/([^/]+)/open-banking/automatic-payments/")
    }
}
