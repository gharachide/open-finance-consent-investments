package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentTransition
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.finance.Account
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotEmpty
import java.time.Instant

data class InstitutionResponse(
    val id: String,
    val name: String,
    val cnpj: String,
)

data class CreateConsentRequest(
    @field:Schema(example = "banco-a") val institutionId: String,
    @field:NotEmpty
    @field:Schema(example = "[\"CONTAS\"]")
    val dataGroups: Set<DataGroup>,
    @field:Schema(description = "Data de expiração (ISO-8601, no máximo 12 meses). Padrão: 90 dias.", example = "2027-03-01T00:00:00Z")
    val expirationDateTime: Instant? = null,
)

data class ExtendConsentRequest(
    @field:Schema(description = "Nova data de expiração, posterior à atual", example = "2027-06-01T00:00:00Z")
    val expirationDateTime: Instant,
)

data class RejectionResponse(
    val reason: String,
    val rejectedBy: String,
)

data class ConsentResponse(
    val id: String,
    val institutionId: String,
    @field:Schema(description = "consentId na transmissora (urn:...)")
    val transmitterConsentId: String,
    val status: String,
    @field:Schema(description = "Último evento da máquina de estados (ex.: REVOKED_AT_TRANSMITTER)")
    val lastEvent: String?,
    val permissions: List<String>,
    val createdAt: Instant,
    val statusUpdatedAt: Instant,
    val expiresAt: Instant,
    val extensions: Int,
    val rejection: RejectionResponse?,
) {
    companion object {
        fun of(c: Consent) =
            ConsentResponse(
                id = c.id.toString(),
                institutionId = c.institutionId.value,
                transmitterConsentId = c.externalId,
                status = c.status.name,
                lastEvent = c.lastTransition?.event?.name,
                permissions = c.permissions.map { it.name }.sorted(),
                createdAt = c.createdAt,
                statusUpdatedAt = c.statusUpdatedAt,
                expiresAt = c.expiresAt,
                extensions = c.extensions,
                rejection = c.rejection?.let { RejectionResponse(it.reason.name, it.rejectedBy.name) },
            )
    }
}

data class TransitionResponse(
    val sequence: Int,
    val event: String,
    val description: String,
    val from: String?,
    val to: String,
    val at: Instant,
    val rejection: RejectionResponse?,
    val expiresAt: Instant?,
) {
    companion object {
        fun of(t: ConsentTransition) =
            TransitionResponse(
                t.sequence,
                t.event.name,
                t.event.description,
                t.from?.name,
                t.to.name,
                t.at,
                t.rejection?.let { RejectionResponse(it.reason.name, it.rejectedBy.name) },
                t.expiresAt,
            )
    }
}

data class ConsentCreatedResponse(
    val consent: ConsentResponse,
    @field:Schema(description = "Abra esta URL no navegador para autorizar o compartilhamento na instituição")
    val authorizationUrl: String,
)

data class AccountResponse(
    val accountId: String,
    val brandName: String,
    val type: String,
    val compeCode: String,
    val maskedNumber: String,
) {
    companion object {
        fun of(a: Account) = AccountResponse(a.accountId, a.brandName, a.type, a.compeCode, a.maskedNumber)
    }
}
