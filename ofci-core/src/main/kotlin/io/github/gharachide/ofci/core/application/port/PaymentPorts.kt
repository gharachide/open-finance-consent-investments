package io.github.gharachide.ofci.core.application.port

import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.payment.Creditor
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.PaymentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentId
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentRejectionReason
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.github.gharachide.ofci.core.domain.payment.RecurringTerms
import io.github.gharachide.ofci.core.domain.payment.Revocation
import io.github.gharachide.ofci.core.domain.shared.Cpf
import java.net.URI
import java.time.LocalDate

// ---------- Persistência ----------

interface RecurringConsentRepository {
    fun save(consent: RecurringConsent): RecurringConsent

    fun findById(id: RecurringConsentId): RecurringConsent?

    fun findByExternalId(externalId: String): RecurringConsent?

    fun findByPayer(payer: Cpf): List<RecurringConsent>

    /** Consentimentos que ainda podem mudar sozinhos (aguardando ou autorizados). */
    fun findOpen(limit: Int): List<RecurringConsent>
}

interface RecurringPaymentRepository {
    /** Grava a cobrança. A combinação (consentimento, chave de idempotência) é única. */
    fun save(payment: RecurringPayment): RecurringPayment

    fun findById(id: PaymentId): RecurringPayment?

    fun findByExternalId(externalId: String): RecurringPayment?

    fun findByIdempotencyKey(
        consentId: RecurringConsentId,
        idempotencyKey: String,
    ): RecurringPayment?

    fun findByConsent(consentId: RecurringConsentId): List<RecurringPayment>

    /** Cobranças que ainda podem mudar: não enviadas, ou enviadas e não finais. */
    fun findOpen(limit: Int): List<RecurringPayment>
}

// ---------- Detentora (API de Pagamentos Automáticos) ----------

data class RecurringConsentCreation(
    val payer: Cpf,
    val creditor: Creditor,
    val terms: RecurringTerms,
)

data class RemoteRecurringConsent(
    val externalId: String,
    val status: RecurringConsentStatus,
    val rejectionReason: RecurringConsentRejectionReason? = null,
    val revocation: Revocation? = null,
)

/** O que a iniciadora manda para a detentora em `POST /pix/recurring-payments`. */
data class PaymentInstruction(
    val consentExternalId: String,
    val endToEndId: String,
    val amount: Money,
    val date: LocalDate,
    val reference: String,
    val creditor: Creditor,
    val remittanceInformation: String,
    /** `originalRecurringPaymentId` quando é uma retentativa. */
    val originalExternalId: String? = null,
)

data class RemotePayment(
    val externalId: String,
    val status: PaymentStatus,
    val rejectionReason: String? = null,
)

/**
 * Pagamentos Automáticos (Pix Automático) na detentora do pagador. Além de mTLS e token
 * vinculado ao certificado, as mensagens de pagamento são JWS assinados nos dois sentidos.
 */
interface AutomaticPaymentsGateway {
    suspend fun createRecurringConsent(
        institution: Institution,
        request: RecurringConsentCreation,
    ): RemoteRecurringConsent

    suspend fun fetchRecurringConsent(
        institution: Institution,
        externalId: String,
    ): RemoteRecurringConsent

    suspend fun revokeRecurringConsent(
        institution: Institution,
        consent: RecurringConsent,
    ): RemoteRecurringConsent

    suspend fun authorizationUrl(
        institution: Institution,
        consent: RecurringConsent,
        session: AuthorizationSession,
    ): URI

    suspend fun exchangeCode(
        institution: Institution,
        code: String,
        session: AuthorizationSession,
    ): TokenSet

    /**
     * Envia a cobrança. A [idempotencyKey] é sempre a mesma para a mesma cobrança: se a resposta
     * se perder no caminho, reenviar devolve o pagamento já criado em vez de cobrar duas vezes.
     * [userToken] é o token da autorização (primeiro pagamento, com o pagador presente); sem ele,
     * usa o token de client_credentials da iniciadora.
     */
    suspend fun createPayment(
        institution: Institution,
        instruction: PaymentInstruction,
        idempotencyKey: String,
        userToken: String? = null,
    ): RemotePayment

    suspend fun fetchPayment(
        institution: Institution,
        externalId: String,
    ): RemotePayment

    suspend fun cancelPayment(
        institution: Institution,
        externalId: String,
    ): RemotePayment
}

/**
 * A detentora recusou criar o pagamento (HTTP 422, por exemplo `PAGAMENTO_DIVERGENTE_CONSENTIMENTO`).
 * Diferente de [TransientGatewayException], reenviar não adianta: a cobrança termina rejeitada.
 */
class PaymentRefusedByTransmitterException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Falha que pode ser repetida com segurança usando a mesma chave de idempotência (rede, timeout, 5xx). */
class TransientGatewayException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

// ---------- Eventos ----------

interface PaymentEvents {
    fun consentTransitioned(
        consent: RecurringConsent,
        transition: RecurringConsentTransition,
    ) = Unit

    fun paymentTransitioned(
        payment: RecurringPayment,
        consent: RecurringConsent,
        transition: PaymentTransition,
    ) = Unit

    /** Uma cobrança foi barrada pelas regras do consentimento antes de sair. */
    fun chargeBlocked(
        consent: RecurringConsent,
        violation: String,
    ) = Unit

    /** Um envio foi repetido com a mesma chave de idempotência. */
    fun submissionRetried(
        payment: RecurringPayment,
        attempt: Int,
    ) = Unit

    object None : PaymentEvents
}
