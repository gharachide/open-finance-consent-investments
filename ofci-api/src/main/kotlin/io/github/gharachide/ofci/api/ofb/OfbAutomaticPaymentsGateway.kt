package io.github.gharachide.ofci.api.ofb

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.github.gharachide.ofci.api.config.OfciProperties
import io.github.gharachide.ofci.api.security.ClientJwtFactory
import io.github.gharachide.ofci.core.application.port.AutomaticPaymentsGateway
import io.github.gharachide.ofci.core.application.port.PaymentInstruction
import io.github.gharachide.ofci.core.application.port.PaymentRefusedByTransmitterException
import io.github.gharachide.ofci.core.application.port.RecurringConsentCreation
import io.github.gharachide.ofci.core.application.port.RemotePayment
import io.github.gharachide.ofci.core.application.port.RemoteRecurringConsent
import io.github.gharachide.ofci.core.application.port.TransientGatewayException
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentRejectionReason
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.Revocation
import io.github.gharachide.ofci.core.domain.payment.RevokedBy
import io.github.gharachide.ofci.core.domain.payment.RevokedFrom
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import java.net.URI
import java.time.ZoneOffset

/**
 * Pix Automático na detentora do pagador. Cada mensagem passa por quatro camadas:
 * 1. mTLS com o certificado do OFCI;
 * 2. token vinculado a esse certificado (RFC 8705);
 * 3. corpo assinado (JWS PS256) pelo OFCI, e resposta assinada pelo banco, conferida aqui;
 * 4. `x-idempotency-key` estável por cobrança, para reenvios seguros.
 */
@Component
class OfbAutomaticPaymentsGateway(
    private val client: OfbClient,
    private val consents: OfbConsentGateway,
    private val tokens: CertificateBoundTokens,
    private val jwtFactory: ClientJwtFactory,
    private val properties: OfciProperties,
) : AutomaticPaymentsGateway {
    private val mapper: ObjectMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun base(institution: Institution) = "${institution.apiBaseUrl}/automatic-payments/v2"

    override suspend fun createRecurringConsent(
        institution: Institution,
        request: RecurringConsentCreation,
    ): RemoteRecurringConsent {
        val terms = request.terms
        val creditor = request.creditor
        val data =
            mapOf(
                "loggedUser" to mapOf("document" to mapOf("identification" to request.payer.value, "rel" to "CPF")),
                "creditors" to listOf(mapOf("personType" to "PESSOA_JURIDICA", "cpfCnpj" to creditor.cnpj, "name" to creditor.name)),
                "startDateTime" to
                    terms.startDate
                        .atStartOfDay()
                        .toInstant(ZoneOffset.UTC)
                        .toString(),
                "expirationDateTime" to
                    terms.endDate
                        .atStartOfDay()
                        .toInstant(ZoneOffset.UTC)
                        .toString(),
                "additionalInformation" to terms.description,
                "recurringConfiguration" to
                    mapOf(
                        "automatic" to
                            buildMap {
                                put("contractId", terms.contractId)
                                put("interval", terms.interval.name)
                                put("maximumVariableAmount", terms.maximumAmount.toString())
                                put("isRetryAccepted", terms.retryAccepted)
                                put("referenceStartDate", terms.startDate.toString())
                                terms.firstPayment?.let {
                                    put(
                                        "firstPayment",
                                        mapOf(
                                            "type" to "PIX",
                                            "date" to terms.startDate.toString(),
                                            "currency" to "BRL",
                                            "amount" to it.toString(),
                                            "creditorAccount" to account(creditor.account),
                                        ),
                                    )
                                }
                            },
                    ),
            )
        val url = "${base(institution)}/recurring-consents"
        val response =
            signedCall(institution, "recurring-consents:create", HttpMethod.POST, url, null, data, idempotencyKey(data))
        return toConsent(response)
    }

    override suspend fun fetchRecurringConsent(
        institution: Institution,
        externalId: String,
    ): RemoteRecurringConsent =
        toConsent(
            signedCall(
                institution,
                "recurring-consents:get",
                HttpMethod.GET,
                "${base(institution)}/recurring-consents/$externalId",
                null,
            ),
        )

    override suspend fun revokeRecurringConsent(
        institution: Institution,
        consent: RecurringConsent,
    ): RemoteRecurringConsent {
        val data =
            mapOf(
                "status" to "REVOKED",
                "revocation" to
                    mapOf("revokedBy" to "USUARIO", "revokedFrom" to "INICIADORA", "reason" to mapOf("code" to "REVOGADO_USUARIO")),
            )
        val url = "${base(institution)}/recurring-consents/${consent.externalId}"
        return toConsent(signedCall(institution, "recurring-consents:revoke", HttpMethod.PATCH, url, null, data))
    }

    override suspend fun authorizationUrl(
        institution: Institution,
        consent: RecurringConsent,
        session: AuthorizationSession,
    ): URI = consents.pushAuthorization(institution, "openid recurring-payments consent:${consent.externalId}", session)

    override suspend fun exchangeCode(
        institution: Institution,
        code: String,
        session: AuthorizationSession,
    ): TokenSet = consents.exchangeCode(institution, code, session)

    override suspend fun createPayment(
        institution: Institution,
        instruction: PaymentInstruction,
        idempotencyKey: String,
        userToken: String?,
    ): RemotePayment {
        val data =
            buildMap<String, Any?> {
                put("endToEndId", instruction.endToEndId)
                put("date", instruction.date.toString())
                put("payment", mapOf("amount" to instruction.amount.toString(), "currency" to "BRL"))
                put("creditorAccount", account(instruction.creditor.account))
                put("remittanceInformation", instruction.remittanceInformation)
                put("cnpjInitiator", properties.initiator.cnpj)
                put("localInstrument", "MANU")
                put("recurringConsentId", instruction.consentExternalId)
                put("document", mapOf("identification" to instruction.creditor.cnpj, "rel" to "CNPJ"))
                put("paymentReference", instruction.reference)
                instruction.originalExternalId?.let { put("originalRecurringPaymentId", it) }
            }
        val url = "${base(institution)}/pix/recurring-payments"
        return try {
            toPayment(signedCall(institution, "pix-payments:create", HttpMethod.POST, url, userToken, data, idempotencyKey))
        } catch (e: TransmitterException) {
            if (e.status != 422) throw e
            throw PaymentRefusedByTransmitterException(e.errorCode ?: "NAO_INFORMADO", e.message ?: "Pagamento recusado", e)
        }
    }

    override suspend fun fetchPayment(
        institution: Institution,
        externalId: String,
    ): RemotePayment =
        toPayment(
            signedCall(
                institution,
                "pix-payments:get",
                HttpMethod.GET,
                "${base(institution)}/pix/recurring-payments/$externalId",
                null,
            ),
        )

    override suspend fun cancelPayment(
        institution: Institution,
        externalId: String,
    ): RemotePayment {
        val data =
            mapOf(
                "status" to "CANC",
                "cancellation" to
                    mapOf("cancelledBy" to mapOf("document" to mapOf("identification" to properties.initiator.cnpj, "rel" to "CNPJ"))),
            )
        val url = "${base(institution)}/pix/recurring-payments/$externalId"
        return toPayment(signedCall(institution, "pix-payments:cancel", HttpMethod.PATCH, url, null, data))
    }

    /**
     * Assina o corpo, chama via mTLS e confere a assinatura da resposta. Falhas de rede e 5xx
     * viram [TransientGatewayException]: o caso de uso pode reenviar com a mesma chave.
     */
    private suspend fun signedCall(
        institution: Institution,
        api: String,
        method: HttpMethod,
        url: String,
        userToken: String?,
        data: Map<String, Any?>? = null,
        idempotencyKey: String? = null,
    ): Map<String, Any?> {
        val headers = idempotencyKey?.let { mapOf("x-idempotency-key" to it) } ?: emptyMap()
        // Cada tentativa assina de novo: o jti da mensagem não pode se repetir.
        val send: suspend (String) -> String = { token ->
            client.exchangeSigned(institution, api, method, url, token, data?.let { jwtFactory.signedMessage(url, it) }, headers)
        }
        val response =
            try {
                if (userToken != null) send(userToken) else client.withClientToken(institution, SCOPE, send)
            } catch (e: TransmitterException) {
                if (e.status == null || e.status >= 500) throw TransientGatewayException(e.message ?: "falha transitória", e)
                throw e
            }
        @Suppress("UNCHECKED_CAST")
        return tokens.verifyMessage(institution, response).getJSONObjectClaim("data") as Map<String, Any?>
    }

    @Suppress("UNUSED_PARAMETER")
    private fun idempotencyKey(data: Map<String, Any?>) = "rc-${java.util.UUID.randomUUID()}"

    private fun account(a: io.github.gharachide.ofci.core.domain.payment.CreditorAccount) =
        mapOf("ispb" to a.ispb, "issuer" to a.issuer, "number" to a.number, "accountType" to a.accountType)

    private fun toConsent(data: Map<String, Any?>): RemoteRecurringConsent {
        val dto = mapper.convertValue(data, RecurringConsentDto::class.java)
        return RemoteRecurringConsent(
            externalId = dto.recurringConsentId,
            status = RecurringConsentStatus.valueOf(dto.status),
            rejectionReason =
                dto.rejection?.reason?.code?.let { code ->
                    RecurringConsentRejectionReason.entries.firstOrNull { it.name == code } ?: RecurringConsentRejectionReason.NAO_INFORMADO
                },
            revocation =
                dto.revocation?.let {
                    Revocation(
                        RevokedBy.entries.firstOrNull { b -> b.name == it.revokedBy } ?: RevokedBy.DETENTORA,
                        RevokedFrom.entries.firstOrNull { f -> f.name == it.revokedFrom } ?: RevokedFrom.DETENTORA,
                        it.reason.code,
                    )
                },
        )
    }

    private fun toPayment(data: Map<String, Any?>): RemotePayment {
        val dto = mapper.convertValue(data, RecurringPaymentDto::class.java)
        return RemotePayment(
            dto.recurringPaymentId,
            PaymentStatus.valueOf(dto.status),
            dto.rejectionReason?.code ?: dto.cancellation?.reason,
        )
    }

    companion object {
        const val SCOPE = "recurring-payments"
    }
}

data class ReasonDto(
    val code: String,
)

data class RecurringConsentDto(
    val recurringConsentId: String,
    val status: String,
    val rejection: RejectionDto? = null,
    val revocation: RevocationDto? = null,
) {
    data class RejectionDto(
        val reason: ReasonDto? = null,
    )

    data class RevocationDto(
        val revokedBy: String,
        val revokedFrom: String,
        val reason: ReasonDto,
    )
}

data class RecurringPaymentDto(
    val recurringPaymentId: String,
    val status: String,
    val rejectionReason: ReasonDto? = null,
    val cancellation: CancellationDto? = null,
) {
    data class CancellationDto(
        val reason: String? = null,
    )
}
