package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.api.ofb.TransmitterException
import io.github.gharachide.ofci.core.domain.shared.ChargeRejectedException
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.DomainException
import io.github.gharachide.ofci.core.domain.shared.IdempotencyConflictException
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.InvalidRequestException
import io.github.gharachide.ofci.core.domain.shared.NotFoundException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.net.URI

/** Erros no formato RFC 9457 (Problem Details), com um `code` estável para o front-end. */
@RestControllerAdvice
class ApiErrorHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(DomainException::class)
    fun domain(e: DomainException): ProblemDetail {
        val (status, code) =
            when (e) {
                is NotFoundException -> HttpStatus.NOT_FOUND to "NOT_FOUND"
                is InvalidConsentStateException -> HttpStatus.CONFLICT to "INVALID_CONSENT_STATE"
                is ConsentNotActiveException -> HttpStatus.FORBIDDEN to "CONSENT_NOT_ACTIVE"
                is InvalidAuthorizationException -> HttpStatus.BAD_REQUEST to "INVALID_AUTHORIZATION"
                is InvalidRequestException -> HttpStatus.UNPROCESSABLE_ENTITY to "INVALID_REQUEST"
                is IdempotencyConflictException -> HttpStatus.UNPROCESSABLE_ENTITY to "IDEMPOTENCY_CONFLICT"
                is ChargeRejectedException -> HttpStatus.UNPROCESSABLE_ENTITY to "CHARGE_REJECTED"
            }
        return problem(status, code, e.message).apply {
            if (e is ChargeRejectedException) setProperty("violation", e.code)
        }
    }

    @ExceptionHandler(TransmitterException::class)
    fun transmitter(e: TransmitterException): ProblemDetail {
        log.warn("Falha na transmissora {}: {}", e.institutionId, e.message)
        val status = if (e.status == null || e.status >= 500) HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.BAD_GATEWAY
        return problem(status, "TRANSMITTER_ERROR", "A instituição ${e.institutionId} não respondeu como esperado").apply {
            setProperty("institutionId", e.institutionId.value)
            e.errorCode?.let { setProperty("transmitterErrorCode", it) }
        }
    }

    @ExceptionHandler(IllegalArgumentException::class, MissingRequestHeaderException::class)
    fun badRequest(e: Exception) = problem(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.message)

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun validation(e: MethodArgumentNotValidException) =
        problem(
            HttpStatus.BAD_REQUEST,
            "VALIDATION_ERROR",
            e.bindingResult.fieldErrors.joinToString("; ") { "${it.field}: ${it.defaultMessage}" },
        )

    private fun problem(
        status: HttpStatus,
        code: String,
        detail: String?,
    ) = ProblemDetail.forStatusAndDetail(status, detail ?: status.reasonPhrase).apply {
        type = URI("$ERRORS_DOC#${code.lowercase().replace('_', '-')}")
        setProperty("code", code)
    }
}

private const val ERRORS_DOC = "https://github.com/gharachide/open-finance-consent-investments/blob/master/docs/errors.md"
