package io.github.gharachide.ofci.core.domain.consent

import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.InvalidRequestException
import java.time.Duration
import java.time.Instant

/** Estados da Consents API v3. Não existe REVOKED nem EXPIRED: tudo que encerra vira REJECTED com um motivo. */
enum class ConsentStatus { AWAITING_AUTHORISATION, AUTHORISED, REJECTED }

/** `rejection.reason.code` da especificação. */
enum class RejectionReason {
    CONSENT_EXPIRED,
    CUSTOMER_MANUALLY_REJECTED,
    CUSTOMER_MANUALLY_REVOKED,
    CONSENT_MAX_DATE_REACHED,
    CONSENT_TECHNICAL_ISSUE,
    INTERNAL_SECURITY_ISSUE,
}

/** `rejection.rejectedBy`: quem encerrou o consentimento. */
enum class RejectedBy { USER, ASPSP, TPP }

data class Rejection(
    val reason: RejectionReason,
    val rejectedBy: RejectedBy,
)

/**
 * O que causou cada transição. O status da especificação é pobre de propósito (três valores);
 * o evento é o que o produto e o suporte precisam saber: o usuário recusou na tela do banco?
 * revogou pelo OFCI? pelo app do banco? o prazo acabou?
 */
enum class ConsentEvent(
    val description: String,
) {
    REQUESTED("Consentimento criado na transmissora, aguardando o usuário"),
    AUTHORISED("Usuário autorizou na transmissora"),
    REJECTED_BY_USER("Usuário recusou na tela da transmissora"),
    AUTHORISATION_EXPIRED("Usuário não autorizou dentro de 60 minutos"),
    REVOKED_BY_USER("Usuário revogou pelo OFCI"),
    REVOKED_AT_TRANSMITTER("Revogação detectada na transmissora (ex.: pelo app do banco)"),
    EXPIRED("Data máxima do consentimento atingida"),
    EXTENDED("Consentimento renovado (nova data de expiração)"),
    REJECTED_BY_TRANSMITTER("Transmissora rejeitou o consentimento"),
}

/** Uma linha do histórico. `sequence` é contínua por consentimento e garante a ordem. */
data class ConsentTransition(
    val sequence: Int,
    val event: ConsentEvent,
    val from: ConsentStatus?,
    val to: ConsentStatus,
    val at: Instant,
    val rejection: Rejection? = null,
    val expiresAt: Instant? = null,
)

/**
 * Agregado do consentimento, do ponto de vista da instituição receptora (o OFCI).
 *
 * ```
 *                        authorise()                    extend()
 *  AWAITING_AUTHORISATION ──────────▶ AUTHORISED ◀───────────────┐
 *         │                               │ │                    │
 *         │ rejectByUser()                │ └────────────────────┘
 *         │ expira em 60 min              │ revoke() · revokedAtTransmitter()
 *         ▼                               ▼ expira na data máxima
 *      REJECTED ◀─────────────────────────┘
 *  (CUSTOMER_MANUALLY_REJECTED,      (CUSTOMER_MANUALLY_REVOKED,
 *   CONSENT_EXPIRED)                  CONSENT_MAX_DATE_REACHED)
 * ```
 *
 * Imutável: cada transição devolve uma nova instância com uma linha a mais em [history].
 * REJECTED é terminal; nenhuma transição sai dele.
 */
data class Consent(
    val id: ConsentId,
    val owner: Cpf,
    val institutionId: InstitutionId,
    val externalId: String,
    val permissions: Set<Permission>,
    val status: ConsentStatus,
    val createdAt: Instant,
    val statusUpdatedAt: Instant,
    val expiresAt: Instant,
    val rejection: Rejection? = null,
    val history: List<ConsentTransition> = emptyList(),
) {
    init {
        require(Permission.RESOURCES_READ in permissions) { "RESOURCES_READ é obrigatória" }
        require((status == ConsentStatus.REJECTED) == (rejection != null)) { "Somente consentimentos REJECTED possuem motivo de rejeição" }
        require(history.map { it.sequence } == (1..history.size).toList()) { "Histórico fora de ordem" }
    }

    val extensions: Int get() = history.count { it.event == ConsentEvent.EXTENDED }

    val lastTransition: ConsentTransition? get() = history.lastOrNull()

    fun authorise(now: Instant): Consent {
        requireNotExpired(now)
        requireStatus(ConsentStatus.AWAITING_AUTHORISATION, "autorizar")
        return transition(ConsentEvent.AUTHORISED, ConsentStatus.AUTHORISED, now)
    }

    fun rejectByUser(now: Instant): Consent {
        requireStatus(ConsentStatus.AWAITING_AUTHORISATION, "recusar")
        return reject(ConsentEvent.REJECTED_BY_USER, Rejection(RejectionReason.CUSTOMER_MANUALLY_REJECTED, RejectedBy.USER), now)
    }

    /** A transmissora devolveu outro status após a autorização (falha técnica ou de segurança). */
    fun rejectByTransmitter(
        reason: RejectionReason,
        now: Instant,
    ): Consent {
        if (status == ConsentStatus.REJECTED) return this
        return reject(ConsentEvent.REJECTED_BY_TRANSMITTER, Rejection(reason, RejectedBy.ASPSP), now)
    }

    /** Revogação feita pelo usuário no OFCI (DELETE /consents/{id} na transmissora). */
    fun revoke(now: Instant): Consent {
        requireNotExpired(now)
        return when (status) {
            ConsentStatus.AUTHORISED ->
                reject(ConsentEvent.REVOKED_BY_USER, Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER), now)
            ConsentStatus.AWAITING_AUTHORISATION ->
                reject(ConsentEvent.REJECTED_BY_USER, Rejection(RejectionReason.CUSTOMER_MANUALLY_REJECTED, RejectedBy.USER), now)
            ConsentStatus.REJECTED -> throw InvalidConsentStateException("Consentimento $id já está encerrado")
        }
    }

    /**
     * Sincroniza com o status lido na transmissora (GET /consents/{id}). É assim que o OFCI
     * descobre uma revogação feita fora dele, por exemplo no app do banco.
     */
    fun syncWithTransmitter(
        remoteStatus: ConsentStatus,
        remoteRejection: Rejection?,
        now: Instant,
    ): Consent {
        val current = expireIfNeeded(now)
        if (current.status == ConsentStatus.REJECTED || remoteStatus != ConsentStatus.REJECTED) return current
        val rejection = remoteRejection ?: Rejection(RejectionReason.CONSENT_TECHNICAL_ISSUE, RejectedBy.ASPSP)
        val event =
            when (rejection.reason) {
                RejectionReason.CUSTOMER_MANUALLY_REVOKED -> ConsentEvent.REVOKED_AT_TRANSMITTER
                RejectionReason.CONSENT_MAX_DATE_REACHED -> ConsentEvent.EXPIRED
                RejectionReason.CONSENT_EXPIRED -> ConsentEvent.AUTHORISATION_EXPIRED
                RejectionReason.CUSTOMER_MANUALLY_REJECTED -> ConsentEvent.REJECTED_BY_USER
                else -> ConsentEvent.REJECTED_BY_TRANSMITTER
            }
        return current.reject(event, rejection, now)
    }

    /** Renovação (Consents API v3, `POST /consents/{id}/extends`). Só para consentimentos autorizados e vigentes. */
    fun extend(
        newExpiration: Instant,
        now: Instant,
    ): Consent {
        requireNotExpired(now)
        requireStatus(ConsentStatus.AUTHORISED, "renovar")
        if (!newExpiration.isAfter(
                expiresAt,
            )
        ) {
            throw InvalidRequestException("A nova data deve ser posterior à expiração atual ($expiresAt)")
        }
        validateExpiration(newExpiration, now)
        return transition(ConsentEvent.EXTENDED, ConsentStatus.AUTHORISED, now, expiresAt = newExpiration)
    }

    /**
     * Regras de expiração: aguardando autorização expira em 60 minutos (CONSENT_EXPIRED) e
     * autorizado expira na data máxima (CONSENT_MAX_DATE_REACHED). Em ambos, quem rejeita é a
     * transmissora (ASPSP).
     */
    fun expireIfNeeded(now: Instant): Consent =
        when {
            status == ConsentStatus.AWAITING_AUTHORISATION && now.isAfter(createdAt.plus(AUTHORISATION_WINDOW)) ->
                reject(ConsentEvent.AUTHORISATION_EXPIRED, Rejection(RejectionReason.CONSENT_EXPIRED, RejectedBy.ASPSP), now)
            status == ConsentStatus.AUTHORISED && !now.isBefore(expiresAt) ->
                reject(ConsentEvent.EXPIRED, Rejection(RejectionReason.CONSENT_MAX_DATE_REACHED, RejectedBy.ASPSP), now)
            else -> this
        }

    fun isActive(now: Instant): Boolean = expireIfNeeded(now).status == ConsentStatus.AUTHORISED

    fun hasPermission(permission: Permission): Boolean = permission in permissions

    fun ensureCanRead(
        permission: Permission,
        now: Instant,
    ) {
        if (!isActive(now)) throw ConsentNotActiveException("Consentimento $id não está ativo")
        if (!hasPermission(permission)) throw ConsentNotActiveException("Consentimento $id não concede $permission")
    }

    /** Tempo que o usuário levou para autorizar, quando autorizou. */
    fun timeToAuthorise(): Duration? =
        history.firstOrNull { it.event == ConsentEvent.AUTHORISED }?.let { Duration.between(createdAt, it.at) }

    private fun requireStatus(
        expected: ConsentStatus,
        action: String,
    ) {
        if (status != expected) throw InvalidConsentStateException("Não é possível $action o consentimento $id no status $status")
    }

    private fun requireNotExpired(now: Instant) {
        val current = expireIfNeeded(now)
        if (current !== this) throw InvalidConsentStateException("Consentimento $id expirou (${current.rejection?.reason})")
    }

    private fun reject(
        event: ConsentEvent,
        rejection: Rejection,
        now: Instant,
    ) = transition(event, ConsentStatus.REJECTED, now, rejection)

    private fun transition(
        event: ConsentEvent,
        to: ConsentStatus,
        now: Instant,
        rejection: Rejection? = null,
        expiresAt: Instant? = null,
    ): Consent =
        copy(
            status = to,
            statusUpdatedAt = if (to != status) now else statusUpdatedAt,
            rejection = rejection ?: this.rejection,
            expiresAt = expiresAt ?: this.expiresAt,
            history = history + ConsentTransition(history.size + 1, event, status, to, now, rejection, expiresAt),
        )

    companion object {
        /** Tempo que o usuário tem para autorizar o consentimento na transmissora. */
        val AUTHORISATION_WINDOW: Duration = Duration.ofMinutes(60)

        /** Política do OFCI: consentimentos de até 12 meses a partir de agora. */
        val MAX_VALIDITY: Duration = Duration.ofDays(365)

        fun requested(
            owner: Cpf,
            institutionId: InstitutionId,
            externalId: String,
            permissions: Set<Permission>,
            expiresAt: Instant,
            now: Instant,
            id: ConsentId = ConsentId.new(),
        ): Consent {
            validateExpiration(expiresAt, now)
            return Consent(
                id = id,
                owner = owner,
                institutionId = institutionId,
                externalId = externalId,
                permissions = permissions,
                status = ConsentStatus.AWAITING_AUTHORISATION,
                createdAt = now,
                statusUpdatedAt = now,
                expiresAt = expiresAt,
                history =
                    listOf(
                        ConsentTransition(
                            1,
                            ConsentEvent.REQUESTED,
                            null,
                            ConsentStatus.AWAITING_AUTHORISATION,
                            now,
                            expiresAt = expiresAt,
                        ),
                    ),
            )
        }

        fun validateExpiration(
            expiresAt: Instant,
            now: Instant,
        ) {
            if (!expiresAt.isAfter(now)) throw InvalidRequestException("A data de expiração deve estar no futuro")
            if (expiresAt.isAfter(now.plus(MAX_VALIDITY))) throw InvalidRequestException("O consentimento pode valer no máximo 12 meses")
        }
    }
}
