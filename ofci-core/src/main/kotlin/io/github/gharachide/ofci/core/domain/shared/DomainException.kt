package io.github.gharachide.ofci.core.domain.shared

/** Erros de negócio. Cada subtipo vira um código HTTP e um `code` no envelope de erro da API. */
sealed class DomainException(
    message: String,
) : RuntimeException(message)

class NotFoundException(
    message: String,
) : DomainException(message)

class InvalidConsentStateException(
    message: String,
) : DomainException(message)

class ConsentNotActiveException(
    message: String,
) : DomainException(message)

class InvalidAuthorizationException(
    message: String,
) : DomainException(message)

class InvalidRequestException(
    message: String,
) : DomainException(message)

/** Cobrança barrada pelas regras do consentimento recorrente, antes de chegar à detentora. `code` vem de `ChargeViolation`. */
class ChargeRejectedException(
    val code: String,
    message: String,
) : DomainException(message)

/** A mesma chave de idempotência foi reutilizada com um pedido diferente. */
class IdempotencyConflictException(
    message: String,
) : DomainException(message)
