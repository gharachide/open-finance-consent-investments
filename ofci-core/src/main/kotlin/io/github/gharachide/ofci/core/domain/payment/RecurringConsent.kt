package io.github.gharachide.ofci.core.domain.payment

import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.InvalidRequestException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Estados do consentimento recorrente (Pagamentos Automáticos). Diferente da Consents API de
 * dados, aqui existe REVOKED: a revogação é um fim distinto de uma recusa.
 */
enum class RecurringConsentStatus { AWAITING_AUTHORISATION, AUTHORISED, REJECTED, REVOKED }

/** Quem revogou e por onde. O responsável pode revogar pelo app do banco (DETENTORA) ou pela iniciadora. */
enum class RevokedBy { USUARIO, INICIADORA, DETENTORA }

enum class RevokedFrom { INICIADORA, DETENTORA }

data class Revocation(
    val revokedBy: RevokedBy,
    val revokedFrom: RevokedFrom,
    val reason: String,
)

/** `rejection.reason.code` do consentimento recorrente (subconjunto usado aqui). */
enum class RecurringConsentRejectionReason { REJEITADO_USUARIO, TEMPO_EXPIRADO_AUTORIZACAO, NAO_INFORMADO, FALHA_INFRAESTRUTURA }

enum class RecurringConsentEvent(
    val description: String,
) {
    REQUESTED("Consentimento recorrente criado na detentora, aguardando o pagador"),
    AUTHORISED("Pagador autorizou a recorrência na detentora"),
    REJECTED_BY_USER("Pagador recusou na tela da detentora"),
    AUTHORISATION_EXPIRED("Pagador não autorizou dentro do prazo"),
    REVOKED_AT_INITIATOR("Revogado pela iniciadora, a pedido do pagador"),
    REVOKED_AT_TRANSMITTER("Revogação detectada na detentora (ex.: pelo app do banco)"),
    REJECTED_BY_TRANSMITTER("Detentora rejeitou o consentimento"),
}

data class RecurringConsentTransition(
    val sequence: Int,
    val event: RecurringConsentEvent,
    val from: RecurringConsentStatus?,
    val to: RecurringConsentStatus,
    val at: Instant,
    val detail: String? = null,
)

/**
 * Regras da recorrência: tudo que a detentora validaria, o OFCI valida **antes** de enviar.
 * Assim uma cobrança indevida nunca sai da iniciadora.
 */
data class RecurringTerms(
    val contractId: String,
    val description: String,
    val interval: Interval,
    /** Teto por cobrança (`maximumVariableAmount`): a mensalidade pode variar, mas nunca passar disso. */
    val maximumAmount: Money,
    val startDate: LocalDate,
    val endDate: LocalDate,
    /** Se o pagador aceitou retentativas quando falta saldo (`isRetryAccepted`). */
    val retryAccepted: Boolean,
    /** Primeiro pagamento, cobrado na hora em que o pagador autoriza (ex.: a matrícula). */
    val firstPayment: Money? = null,
) {
    init {
        require(contractId.isNotBlank()) { "contractId é obrigatório" }
        require(!endDate.isBefore(startDate)) { "A data final deve ser posterior à inicial" }
        firstPayment?.let { require(it <= maximumAmount) { "O primeiro pagamento não pode passar do teto" } }
    }
}

/**
 * Consentimento de Pix Automático: o pagador autoriza **uma vez** uma série de cobranças de
 * um recebedor, com teto, periodicidade e validade.
 *
 * ```
 *                          authorise()
 *  AWAITING_AUTHORISATION ────────────▶ AUTHORISED ──────────▶ REVOKED
 *          │                                          revoke() · revogado no app do banco
 *          │ recusou · prazo expirou
 *          ▼
 *       REJECTED
 * ```
 */
data class RecurringConsent(
    val id: RecurringConsentId,
    val payer: Cpf,
    val institutionId: InstitutionId,
    val externalId: String,
    val creditor: Creditor,
    val terms: RecurringTerms,
    val status: RecurringConsentStatus,
    val createdAt: Instant,
    val statusUpdatedAt: Instant,
    val rejectionReason: RecurringConsentRejectionReason? = null,
    val revocation: Revocation? = null,
    val history: List<RecurringConsentTransition> = emptyList(),
) {
    init {
        require((status == RecurringConsentStatus.REJECTED) == (rejectionReason != null)) { "Só REJECTED tem motivo de rejeição" }
        require((status == RecurringConsentStatus.REVOKED) == (revocation != null)) { "Só REVOKED tem dados de revogação" }
        require(history.map { it.sequence } == (1..history.size).toList()) { "Histórico fora de ordem" }
    }

    val isFinal: Boolean get() = status == RecurringConsentStatus.REJECTED || status == RecurringConsentStatus.REVOKED

    fun authorise(now: Instant): RecurringConsent {
        requireNotExpired(now)
        requireStatus(RecurringConsentStatus.AWAITING_AUTHORISATION, "autorizar")
        return transition(RecurringConsentEvent.AUTHORISED, RecurringConsentStatus.AUTHORISED, now)
    }

    fun rejectByUser(now: Instant): RecurringConsent {
        requireStatus(RecurringConsentStatus.AWAITING_AUTHORISATION, "recusar")
        return reject(RecurringConsentEvent.REJECTED_BY_USER, RecurringConsentRejectionReason.REJEITADO_USUARIO, now)
    }

    fun rejectByTransmitter(
        reason: RecurringConsentRejectionReason,
        now: Instant,
    ): RecurringConsent = if (isFinal) this else reject(RecurringConsentEvent.REJECTED_BY_TRANSMITTER, reason, now)

    /** O pagador pede ao OFCI para encerrar a recorrência (`PATCH status=REVOKED` na detentora). */
    fun revoke(now: Instant): RecurringConsent {
        requireStatus(RecurringConsentStatus.AUTHORISED, "revogar")
        return transition(
            RecurringConsentEvent.REVOKED_AT_INITIATOR,
            RecurringConsentStatus.REVOKED,
            now,
            revocation = Revocation(RevokedBy.USUARIO, RevokedFrom.INICIADORA, "REVOGADO_USUARIO"),
        )
    }

    /** Aplica o que a detentora diz (webhook ou polling). Estados finais nunca regridem. */
    fun syncWithTransmitter(
        remoteStatus: RecurringConsentStatus,
        remoteRevocation: Revocation?,
        remoteRejection: RecurringConsentRejectionReason?,
        now: Instant,
    ): RecurringConsent {
        val current = expireIfNeeded(now)
        if (current.isFinal || remoteStatus == current.status) return current
        return when (remoteStatus) {
            RecurringConsentStatus.REVOKED ->
                current.transition(
                    RecurringConsentEvent.REVOKED_AT_TRANSMITTER,
                    RecurringConsentStatus.REVOKED,
                    now,
                    revocation = remoteRevocation ?: Revocation(RevokedBy.DETENTORA, RevokedFrom.DETENTORA, "NAO_INFORMADO"),
                )
            RecurringConsentStatus.REJECTED ->
                current.rejectByTransmitter(remoteRejection ?: RecurringConsentRejectionReason.NAO_INFORMADO, now)
            RecurringConsentStatus.AUTHORISED ->
                if (current.status == RecurringConsentStatus.AWAITING_AUTHORISATION) current.authorise(now) else current
            RecurringConsentStatus.AWAITING_AUTHORISATION -> current
        }
    }

    fun expireIfNeeded(now: Instant): RecurringConsent =
        if (status == RecurringConsentStatus.AWAITING_AUTHORISATION && now.isAfter(createdAt.plus(AUTHORISATION_WINDOW))) {
            reject(RecurringConsentEvent.AUTHORISATION_EXPIRED, RecurringConsentRejectionReason.TEMPO_EXPIRADO_AUTORIZACAO, now)
        } else {
            this
        }

    /**
     * Valida uma cobrança contra os termos autorizados. É a defesa do pagador: valor acima do
     * teto, fora da vigência ou uma segunda cobrança no mesmo período nunca chegam à detentora.
     */
    fun ensureCanCharge(
        amount: Money,
        date: LocalDate,
        alreadyChargedReferences: Set<String>,
        now: Instant,
    ) {
        if (status != RecurringConsentStatus.AUTHORISED) {
            throw InvalidConsentStateException("Consentimento recorrente $id não está autorizado ($status)")
        }
        if (amount > terms.maximumAmount) {
            throw ChargeRejectedException(
                ChargeViolation.ABOVE_MAXIMUM_AMOUNT,
                "Valor $amount acima do teto autorizado (${terms.maximumAmount})",
            )
        }
        if (date.isBefore(terms.startDate) || date.isAfter(terms.endDate)) {
            throw ChargeRejectedException(
                ChargeViolation.OUTSIDE_VALIDITY,
                "Data $date fora da vigência (${terms.startDate} a ${terms.endDate})",
            )
        }
        val today = now.atOffset(ZoneOffset.UTC).toLocalDate()
        if (date.isBefore(today.plusDays(MIN_SCHEDULE_DAYS)) || date.isAfter(today.plusDays(MAX_SCHEDULE_DAYS))) {
            throw ChargeRejectedException(
                ChargeViolation.SCHEDULE_WINDOW,
                "Cobranças devem ser agendadas de D+$MIN_SCHEDULE_DAYS a D+$MAX_SCHEDULE_DAYS (pedido: $date)",
            )
        }
        val reference = terms.interval.reference(date)
        if (reference in alreadyChargedReferences) {
            throw ChargeRejectedException(ChargeViolation.PERIOD_ALREADY_CHARGED, "Já existe cobrança para o período $reference")
        }
    }

    private fun requireStatus(
        expected: RecurringConsentStatus,
        action: String,
    ) {
        if (status !=
            expected
        ) {
            throw InvalidConsentStateException("Não é possível $action o consentimento recorrente $id no status $status")
        }
    }

    private fun requireNotExpired(now: Instant) {
        if (expireIfNeeded(now) !== this) throw InvalidConsentStateException("Consentimento recorrente $id expirou sem autorização")
    }

    private fun reject(
        event: RecurringConsentEvent,
        reason: RecurringConsentRejectionReason,
        now: Instant,
    ) = transition(event, RecurringConsentStatus.REJECTED, now, rejection = reason)

    /** Muda status, motivo e histórico numa única cópia, para o `init` nunca ver um estado intermediário. */
    private fun transition(
        event: RecurringConsentEvent,
        to: RecurringConsentStatus,
        now: Instant,
        rejection: RecurringConsentRejectionReason? = null,
        revocation: Revocation? = null,
    ): RecurringConsent =
        copy(
            status = to,
            statusUpdatedAt = now,
            rejectionReason = rejection ?: rejectionReason,
            revocation = revocation ?: this.revocation,
            history =
                history +
                    RecurringConsentTransition(
                        history.size + 1,
                        event,
                        status,
                        to,
                        now,
                        rejection?.name ?: revocation?.let { "${it.reason} via ${it.revokedFrom}" },
                    ),
        )

    companion object {
        val AUTHORISATION_WINDOW: Duration = Duration.ofMinutes(60)

        /** Janela de agendamento das cobranças recorrentes: de D+2 a D+10. */
        const val MIN_SCHEDULE_DAYS = 2L
        const val MAX_SCHEDULE_DAYS = 10L

        fun requested(
            payer: Cpf,
            institutionId: InstitutionId,
            externalId: String,
            creditor: Creditor,
            terms: RecurringTerms,
            now: Instant,
            id: RecurringConsentId = RecurringConsentId.new(),
        ): RecurringConsent {
            if (terms.endDate.isBefore(now.atOffset(ZoneOffset.UTC).toLocalDate())) throw InvalidRequestException("A vigência já terminou")
            return RecurringConsent(
                id = id,
                payer = payer,
                institutionId = institutionId,
                externalId = externalId,
                creditor = creditor,
                terms = terms,
                status = RecurringConsentStatus.AWAITING_AUTHORISATION,
                createdAt = now,
                statusUpdatedAt = now,
                history =
                    listOf(
                        RecurringConsentTransition(
                            1,
                            RecurringConsentEvent.REQUESTED,
                            null,
                            RecurringConsentStatus.AWAITING_AUTHORISATION,
                            now,
                        ),
                    ),
            )
        }
    }
}

enum class ChargeViolation { ABOVE_MAXIMUM_AMOUNT, OUTSIDE_VALIDITY, SCHEDULE_WINDOW, PERIOD_ALREADY_CHARGED, RETRY_NOT_ALLOWED }

@Suppress("FunctionName")
internal fun ChargeRejectedException(
    violation: ChargeViolation,
    message: String,
) = io.github.gharachide.ofci.core.domain.shared
    .ChargeRejectedException(violation.name, message)
