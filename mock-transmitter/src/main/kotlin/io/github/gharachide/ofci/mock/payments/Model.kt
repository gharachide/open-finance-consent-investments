package io.github.gharachide.ofci.mock.payments

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

enum class RecurringStatus { AWAITING_AUTHORISATION, AUTHORISED, REJECTED, REVOKED }

enum class PixStatus(
    val final: Boolean = false,
) {
    RCVD,
    PDNG,
    SCHD,
    ACCP,
    ACPD,
    ACSC(true),
    RJCT(true),
    CANC(true),
}

data class Creditor(
    val personType: String,
    val cpfCnpj: String,
    val name: String,
)

data class CreditorAccount(
    val ispb: String,
    val issuer: String,
    val number: String,
    val accountType: String,
)

/** Consentimento recorrente do Pix Automático, como a detentora (banco do pagador) o guarda. */
data class MockRecurringConsent(
    val consentId: String,
    val bankId: String,
    val clientId: String,
    val cpf: String,
    val creditor: Creditor,
    val contractId: String,
    val description: String,
    val interval: String,
    val maximumAmount: BigDecimal,
    val retryAccepted: Boolean,
    val firstPaymentAmount: BigDecimal?,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: RecurringStatus,
    val creationDateTime: Instant,
    val statusUpdateDateTime: Instant,
    val rejectionReason: String? = null,
    val revokedBy: String? = null,
    val revokedFrom: String? = null,
    val revocationReason: String? = null,
)

/** Um pagamento Pix recorrente na detentora. */
data class MockPayment(
    val paymentId: String,
    val consentId: String,
    val bankId: String,
    val clientId: String,
    val endToEndId: String,
    val amount: BigDecimal,
    val date: LocalDate,
    val reference: String,
    val creditorAccount: CreditorAccount,
    val remittanceInformation: String?,
    val originalPaymentId: String?,
    val status: PixStatus,
    val creationDateTime: Instant,
    val statusUpdateDateTime: Instant,
    val rejectionReason: String? = null,
    val cancellationReason: String? = null,
    val cancelledFrom: String? = null,
    /** O pagamento da autorização (matrícula) não conta como cobrança do período. */
    val firstPayment: Boolean = false,
)
