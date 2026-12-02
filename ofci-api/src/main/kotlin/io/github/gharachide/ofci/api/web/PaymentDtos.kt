package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.core.domain.payment.Interval
import io.github.gharachide.ofci.core.domain.payment.PaymentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

data class CreditorAccountRequest(
    @field:Schema(example = "99999004") val ispb: String,
    @field:Schema(example = "0001") val issuer: String,
    @field:Schema(example = "123456") val number: String,
    @field:Schema(example = "CACC") val accountType: String = "CACC",
)

data class CreditorRequest(
    @field:Schema(example = "Escola Exemplo") val name: String,
    @field:Schema(example = "33444555000166") val cnpj: String,
    val account: CreditorAccountRequest,
)

data class CreateRecurringConsentRequest(
    @field:Schema(example = "banco-a") val institutionId: String,
    val creditor: CreditorRequest,
    @field:Schema(example = "MATRICULA-2027-ANA") val contractId: String,
    @field:Schema(example = "Mensalidade Ana · 2027") val description: String,
    @field:Schema(example = "MENSAL") val interval: Interval = Interval.MENSAL,
    @field:Schema(description = "Teto por cobrança", example = "2000.00") val maximumAmount: BigDecimal,
    @field:Schema(description = "Padrão: hoje") val startDate: LocalDate? = null,
    @field:Schema(example = "2027-12-31") val endDate: LocalDate,
    val retryAccepted: Boolean = true,
    @field:Schema(description = "Primeiro pagamento, cobrado na autorização (ex.: matrícula)", example = "800.00")
    val firstPayment: BigDecimal? = null,
)

data class ScheduleChargeRequest(
    @field:Schema(example = "1450.00") val amount: BigDecimal,
    @field:Schema(description = "Data da cobrança, de D+2 a D+10") val date: LocalDate,
)

data class RetryChargeRequest(
    @field:Schema(description = "Data da nova tentativa, até 7 dias após a original") val date: LocalDate,
)

data class RevocationResponse(
    val revokedBy: String,
    val revokedFrom: String,
    val reason: String,
)

data class RecurringConsentResponse(
    val id: String,
    val institutionId: String,
    val transmitterConsentId: String,
    val status: String,
    val lastEvent: String?,
    val creditor: String,
    val creditorCnpj: String,
    val contractId: String,
    val description: String,
    val interval: String,
    val maximumAmount: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val retryAccepted: Boolean,
    val firstPayment: String?,
    val rejectionReason: String?,
    val revocation: RevocationResponse?,
    val createdAt: Instant,
) {
    companion object {
        fun of(c: RecurringConsent) =
            RecurringConsentResponse(
                id = c.id.toString(),
                institutionId = c.institutionId.value,
                transmitterConsentId = c.externalId,
                status = c.status.name,
                lastEvent =
                    c.history
                        .lastOrNull()
                        ?.event
                        ?.name,
                creditor = c.creditor.name,
                creditorCnpj = c.creditor.cnpj,
                contractId = c.terms.contractId,
                description = c.terms.description,
                interval = c.terms.interval.name,
                maximumAmount = c.terms.maximumAmount.toString(),
                startDate = c.terms.startDate,
                endDate = c.terms.endDate,
                retryAccepted = c.terms.retryAccepted,
                firstPayment = c.terms.firstPayment?.toString(),
                rejectionReason = c.rejectionReason?.name,
                revocation = c.revocation?.let { RevocationResponse(it.revokedBy.name, it.revokedFrom.name, it.reason) },
                createdAt = c.createdAt,
            )
    }
}

data class RecurringConsentCreatedResponse(
    val consent: RecurringConsentResponse,
    @field:Schema(description = "Abra no navegador para o pagador autorizar no banco dele") val authorizationUrl: String,
)

data class RecurringConsentTransitionResponse(
    val sequence: Int,
    val event: String,
    val description: String,
    val from: String?,
    val to: String,
    val at: Instant,
    val detail: String?,
) {
    companion object {
        fun of(t: RecurringConsentTransition) =
            RecurringConsentTransitionResponse(t.sequence, t.event.name, t.event.description, t.from?.name, t.to.name, t.at, t.detail)
    }
}

data class PaymentTransitionResponse(
    val sequence: Int,
    val from: String?,
    val to: String,
    val at: Instant,
    val reason: String?,
) {
    companion object {
        fun of(t: PaymentTransition) = PaymentTransitionResponse(t.sequence, t.from?.name, t.to.name, t.at, t.reason)
    }
}

data class PaymentResponse(
    val id: String,
    val recurringConsentId: String,
    val kind: String,
    val amount: String,
    val date: LocalDate,
    val reference: String,
    val endToEndId: String,
    @field:Schema(description = "Status ISO 20022 na detentora, ou PENDING_SUBMISSION se o envio ainda não foi confirmado")
    val status: String,
    val rejectionReason: String?,
    val attempt: Int,
    val originalPaymentId: String?,
    val transmitterPaymentId: String?,
    val history: List<PaymentTransitionResponse>,
) {
    companion object {
        fun of(p: RecurringPayment) =
            PaymentResponse(
                id = p.id.toString(),
                recurringConsentId = p.consentId.toString(),
                kind = p.kind.name,
                amount = p.amount.toString(),
                date = p.date,
                reference = p.reference,
                endToEndId = p.endToEndId,
                status = p.status?.name ?: "PENDING_SUBMISSION",
                rejectionReason = p.rejectionReason,
                attempt = p.attempt,
                originalPaymentId = p.originalPaymentId?.toString(),
                transmitterPaymentId = p.externalId,
                history = p.history.map(PaymentTransitionResponse::of),
            )
    }
}

data class RecurringConsentDetailResponse(
    val consent: RecurringConsentResponse,
    val history: List<RecurringConsentTransitionResponse>,
    val payments: List<PaymentResponse>,
)
