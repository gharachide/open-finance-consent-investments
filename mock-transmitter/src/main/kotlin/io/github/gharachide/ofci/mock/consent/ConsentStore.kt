package io.github.gharachide.ofci.mock.consent

import io.github.gharachide.ofci.mock.config.Bank
import io.github.gharachide.ofci.mock.web.OfbException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class Status { AWAITING_AUTHORISATION, AUTHORISED, REJECTED }

data class Rejection(
    val rejectedBy: String,
    val reason: String,
)

data class Extension(
    val expirationDateTime: Instant,
    val previousExpirationDateTime: Instant?,
    val requestDateTime: Instant,
    val customerIpAddress: String,
    val customerUserAgent: String,
)

data class MockConsent(
    val consentId: String,
    val bankId: String,
    val clientId: String,
    val cpf: String,
    val permissions: List<String>,
    val status: Status,
    val creationDateTime: Instant,
    val statusUpdateDateTime: Instant,
    val expirationDateTime: Instant?,
    val rejection: Rejection? = null,
    val extensions: List<Extension> = emptyList(),
) {
    fun reject(
        by: String,
        reason: String,
    ) = copy(status = Status.REJECTED, statusUpdateDateTime = now(), rejection = Rejection(by, reason))

    /** Regras de expiração da especificação, aplicadas na leitura. */
    fun refreshed(): MockConsent =
        when {
            status == Status.AWAITING_AUTHORISATION && now().isAfter(creationDateTime.plus(Duration.ofMinutes(60))) ->
                reject("ASPSP", "CONSENT_EXPIRED")
            status == Status.AUTHORISED && expirationDateTime != null && !now().isBefore(expirationDateTime) ->
                reject("ASPSP", "CONSENT_MAX_DATE_REACHED")
            else -> this
        }
}

private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

@Component
class ConsentStore {
    private val consents = ConcurrentHashMap<String, MockConsent>()

    fun create(
        bank: Bank,
        clientId: String,
        cpf: String,
        permissions: List<String>,
        expiration: Instant?,
    ): MockConsent {
        val consent =
            MockConsent(
                consentId = "${bank.urnPrefix}:${UUID.randomUUID()}",
                bankId = bank.id,
                clientId = clientId,
                cpf = cpf,
                permissions = permissions.distinct(),
                status = Status.AWAITING_AUTHORISATION,
                creationDateTime = now(),
                statusUpdateDateTime = now(),
                expirationDateTime = expiration,
            )
        consents[consent.consentId] = consent
        return consent
    }

    fun find(consentId: String): MockConsent? = consents[consentId]?.refreshed()?.also { consents[consentId] = it }

    /** Busca um consentimento garantindo que ele pertence ao banco e ao cliente que pede. */
    fun get(
        bankId: String,
        clientId: String,
        consentId: String,
    ): MockConsent {
        val consent =
            consents[consentId]?.takeIf { it.bankId == bankId && it.clientId == clientId }
                ?: throw OfbException(HttpStatus.NOT_FOUND, "NAO_ENCONTRADO", "Consentimento não encontrado")
        return consent.refreshed().also { consents[consentId] = it }
    }

    fun update(
        consentId: String,
        change: (MockConsent) -> MockConsent,
    ): MockConsent = consents.computeIfPresent(consentId) { _, c -> change(c.refreshed()) } ?: error("consentimento sumiu")
}
