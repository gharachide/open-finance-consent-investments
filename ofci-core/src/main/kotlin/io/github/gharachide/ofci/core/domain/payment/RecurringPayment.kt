package io.github.gharachide.ofci.core.domain.payment

import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import java.time.Instant
import java.time.LocalDate

/**
 * Status do pagamento Pix na especificação (ISO 20022):
 * RCVD recebido · PDNG pendente · SCHD agendado · ACCP aceito · ACPD aceito e em processamento ·
 * ACSC liquidado · RJCT rejeitado · CANC cancelado.
 */
enum class PaymentStatus(
    /** Ordem de progresso. Um status só pode ser substituído por outro de ordem maior. */
    val rank: Int,
    val final: Boolean = false,
) {
    RCVD(1),
    PDNG(2),
    SCHD(2),
    ACCP(3),
    ACPD(4),
    ACSC(5, final = true),
    RJCT(5, final = true),
    CANC(5, final = true),
}

enum class PaymentKind {
    /** Primeiro pagamento, na hora da autorização (a matrícula). */
    FIRST_PAYMENT,

    /** Cobrança periódica agendada (a mensalidade). */
    SCHEDULED,

    /** Nova tentativa de uma cobrança rejeitada por falta de saldo. */
    RETRY,
}

data class PaymentTransition(
    val sequence: Int,
    val from: PaymentStatus?,
    val to: PaymentStatus,
    val at: Instant,
    val reason: String? = null,
)

/**
 * Uma cobrança do Pix Automático, do ponto de vista da iniciadora.
 *
 * ```
 *   (criada) ──▶ RCVD ──▶ ACCP ──▶ ACPD ──▶ ACSC (liquidado)
 *                  │  ╲                        ▲
 *                  │   ▶ SCHD ─── na data ─────┘
 *                  │       │
 *                  ▼       ▼
 *                RJCT    CANC (revogação ou cancelamento)
 * ```
 *
 * O OFCI nem sempre vê todos os passos (o webhook pode chegar fora de ordem, e o polling
 * pode pular estados). Por isso [observe] só aceita avanços: um status "anterior" que chegue
 * atrasado é ignorado, e um status final nunca muda.
 */
data class RecurringPayment(
    val id: PaymentId,
    val consentId: RecurringConsentId,
    val kind: PaymentKind,
    val amount: Money,
    val date: LocalDate,
    /** Período cobrado (`M3-2027`). As retentativas herdam o período da cobrança original. */
    val reference: String,
    val endToEndId: String,
    /** Chave de idempotência enviada à detentora. A mesma em todas as tentativas de envio desta cobrança. */
    val idempotencyKey: String,
    val createdAt: Instant,
    val externalId: String? = null,
    val status: PaymentStatus? = null,
    val rejectionReason: String? = null,
    val originalPaymentId: PaymentId? = null,
    val attempt: Int = 1,
    val history: List<PaymentTransition> = emptyList(),
) {
    init {
        require(EndToEndId.PATTERN.matches(endToEndId)) { "endToEndId fora do padrão" }
        require((kind == PaymentKind.RETRY) == (originalPaymentId != null)) { "Só retentativas apontam para a cobrança original" }
    }

    /** Ainda não confirmada pela detentora (envio pendente ou resposta perdida). */
    val isSubmitted: Boolean get() = externalId != null

    val isFinal: Boolean get() = status?.final == true

    /** A detentora aceitou o envio. */
    fun submitted(
        externalId: String,
        status: PaymentStatus,
        rejectionReason: String?,
        now: Instant,
    ): RecurringPayment = copy(externalId = externalId).observe(status, rejectionReason, now)

    /**
     * A detentora recusou criar o pagamento. Ele nunca existiu do lado de lá, então termina em `RJCT`
     * sem `externalId`, com o código de erro do banco como motivo, e não ocupa o período.
     */
    fun refusedAtSubmission(
        code: String,
        now: Instant,
    ): RecurringPayment = observe(PaymentStatus.RJCT, code, now)

    val wasRefusedAtSubmission: Boolean get() = status == PaymentStatus.RJCT && externalId == null

    /** Aplica um status visto na detentora, ignorando regressões (webhooks atrasados ou fora de ordem). */
    fun observe(
        remote: PaymentStatus,
        rejectionReason: String?,
        now: Instant,
    ): RecurringPayment {
        val current = status
        if (current != null && (current.final || remote.rank <= current.rank)) return this
        return copy(
            status = remote,
            rejectionReason = if (remote == PaymentStatus.RJCT || remote == PaymentStatus.CANC) rejectionReason else null,
            history = history + PaymentTransition(history.size + 1, current, remote, now, rejectionReason),
        )
    }

    /** Uma retentativa só faz sentido para falta de saldo, e nunca depois de cancelada ou liquidada. */
    fun ensureRetryable(
        consent: RecurringConsent,
        retryDate: LocalDate,
        attemptsSoFar: Int,
    ) {
        fun deny(msg: String): Nothing = throw ChargeRejectedException(ChargeViolation.RETRY_NOT_ALLOWED, msg)
        if (!consent.terms.retryAccepted) deny("O pagador não aceitou retentativas neste consentimento")
        if (consent.status != RecurringConsentStatus.AUTHORISED) {
            throw InvalidConsentStateException("Consentimento recorrente ${consent.id} não está autorizado (${consent.status})")
        }
        if (status != PaymentStatus.RJCT ||
            rejectionReason !in RETRYABLE_REASONS
        ) {
            deny("Só cobranças rejeitadas por saldo insuficiente podem ser retentadas")
        }
        if (attemptsSoFar >= MAX_ATTEMPTS) deny("Limite de $MAX_ATTEMPTS tentativas atingido")
        if (retryDate.isBefore(date) || retryDate.isAfter(date.plusDays(RETRY_WINDOW_DAYS))) {
            deny("A retentativa deve acontecer até $RETRY_WINDOW_DAYS dias após a data original ($date)")
        }
    }

    companion object {
        val RETRYABLE_REASONS = setOf("SALDO_INSUFICIENTE")
        const val MAX_ATTEMPTS = 3
        const val RETRY_WINDOW_DAYS = 7L
    }
}
