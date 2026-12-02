package io.github.gharachide.ofci.mock.consent

import com.fasterxml.jackson.annotation.JsonProperty
import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.config.clientCertificate
import io.github.gharachide.ofci.mock.web.Envelope
import io.github.gharachide.ofci.mock.web.OfbException
import io.github.gharachide.ofci.mock.web.paged
import io.github.gharachide.ofci.mock.web.single
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class LoggedUser(
    val document: Document,
) {
    data class Document(
        val identification: String,
        val rel: String,
    )
}

data class CreateConsentRequest(
    val data: Data,
) {
    data class Data(
        val loggedUser: LoggedUser,
        val permissions: List<String>,
        val expirationDateTime: Instant? = null,
    )
}

data class ExtendConsentRequest(
    val data: Data,
) {
    data class Data(
        val expirationDateTime: Instant,
        val loggedUser: LoggedUser,
    )
}

data class ConsentData(
    val consentId: String,
    val creationDateTime: String,
    val status: Status,
    val statusUpdateDateTime: String,
    val permissions: List<String>,
    val expirationDateTime: String?,
    val rejection: RejectionData?,
) {
    data class RejectionData(
        val rejectedBy: String,
        val reason: Reason,
    )

    data class Reason(
        val code: String,
        val additionalInformation: String? = null,
    )

    companion object {
        fun of(c: MockConsent) =
            ConsentData(
                c.consentId,
                c.creationDateTime.toString(),
                c.status,
                c.statusUpdateDateTime.toString(),
                c.permissions,
                c.expirationDateTime?.toString(),
                c.rejection?.let { RejectionData(it.rejectedBy, Reason(it.reason)) },
            )
    }
}

data class ExtensionData(
    val expirationDateTime: String,
    val previousExpirationDateTime: String?,
    val requestDateTime: String,
    @get:JsonProperty("xFapiCustomerIpAddress") val xFapiCustomerIpAddress: String,
    @get:JsonProperty("xCustomerUserAgent") val xCustomerUserAgent: String,
)

/**
 * API de Consentimentos v3. Toda chamada exige mTLS e um token vinculado ao certificado:
 * client_credentials (escopo `consents`) para criar, consultar e revogar, e o token do próprio
 * consentimento (authorization_code) para renovar.
 */
@RestController
@RequestMapping("/{bankId}/open-banking/consents/v3/consents")
class ConsentsController(
    private val banks: Banks,
    private val store: ConsentStore,
    private val tokens: Tokens,
    private val properties: MockProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping
    fun create(
        @PathVariable bankId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestBody body: CreateConsentRequest,
        request: HttpServletRequest,
    ): ResponseEntity<Envelope<ConsentData>> {
        val bank = banks.get(bankId)
        val client = tokens.requireClientToken(bankId, authorization, "consents", request.clientCertificate())
        val data = body.data
        if (data.loggedUser.document.rel != "CPF") throw unprocessable("PARAMETRO_INVALIDO", "Apenas CPF é suportado")
        if ("RESOURCES_READ" !in data.permissions) throw unprocessable("PERMISSOES_PJ_INCORRETAS", "RESOURCES_READ é obrigatória")
        val unknown = data.permissions - SUPPORTED_PERMISSIONS
        if (unknown.isNotEmpty()) throw unprocessable("PERMISSAO_INVALIDA", "Permissões não suportadas: $unknown")
        data.expirationDateTime?.let {
            if (!it.isAfter(Instant.now())) throw unprocessable("DATA_EXPIRACAO_INVALIDA", "expirationDateTime deve estar no futuro")
        }

        val consent =
            store.create(
                bank,
                client.clientId,
                data.loggedUser.document.identification,
                data.permissions,
                data.expirationDateTime,
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(single(ConsentData.of(consent), self(bankId, consent.consentId)))
    }

    @GetMapping("/{consentId}")
    fun get(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): Envelope<ConsentData> {
        val client = tokens.requireClientToken(bankId, authorization, "consents", request.clientCertificate())
        return single(ConsentData.of(store.get(bankId, client.clientId, consentId)), self(bankId, consentId))
    }

    @DeleteMapping("/{consentId}")
    fun revoke(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): ResponseEntity<Unit> {
        val client = tokens.requireClientToken(bankId, authorization, "consents", request.clientCertificate())
        val consent = store.get(bankId, client.clientId, consentId)
        if (consent.status == Status.REJECTED) {
            throw unprocessable("CONSENTIMENTO_EM_STATUS_REJEITADO", "Consentimento já está rejeitado")
        }
        val reason = if (consent.status == Status.AUTHORISED) "CUSTOMER_MANUALLY_REVOKED" else "CUSTOMER_MANUALLY_REJECTED"
        store.update(consentId) { it.reject("USER", reason) }
        tokens.revokeForConsent(consentId)
        return ResponseEntity.noContent().build()
    }

    /** Renovação (v3). A especificação exige os headers do usuário presente. */
    @PostMapping("/{consentId}/extends")
    fun extend(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestHeader("x-fapi-customer-ip-address", required = false) customerIp: String?,
        @RequestHeader("x-customer-user-agent", required = false) customerUserAgent: String?,
        @RequestBody body: ExtendConsentRequest,
        request: HttpServletRequest,
    ): ResponseEntity<Envelope<ConsentData>> {
        val consent = tokens.requireConsent(bankId, authorization, request.clientCertificate())
        if (consent.consentId != consentId) throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Token de outro consentimento")
        if (customerIp.isNullOrBlank() || customerUserAgent.isNullOrBlank()) {
            throw OfbException(
                HttpStatus.BAD_REQUEST,
                "PARAMETRO_NAO_INFORMADO",
                "x-fapi-customer-ip-address e x-customer-user-agent são obrigatórios",
            )
        }
        if (body.data.loggedUser.document.identification != consent.cpf) {
            throw unprocessable("DEPENDE_MULTIPLA_ALCADA", "O usuário logado não é o titular do consentimento")
        }
        val newExpiration = body.data.expirationDateTime
        val current = consent.expirationDateTime
        if (current != null && !newExpiration.isAfter(current)) {
            throw unprocessable("DATA_EXPIRACAO_INVALIDA", "A nova data deve ser posterior à atual")
        }
        val updated =
            store.update(consentId) {
                it.copy(
                    expirationDateTime = newExpiration,
                    extensions = it.extensions + Extension(newExpiration, current, Instant.now(), customerIp, customerUserAgent),
                )
            }
        log.info("Consentimento {} renovado até {}", consentId, newExpiration)
        return ResponseEntity.status(HttpStatus.CREATED).body(single(ConsentData.of(updated), "${self(bankId, consentId)}/extends"))
    }

    @GetMapping("/{consentId}/extensions")
    fun extensions(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam("page-size", defaultValue = "25") pageSize: Int,
        request: HttpServletRequest,
    ): Envelope<List<ExtensionData>> {
        val client = tokens.requireClientToken(bankId, authorization, "consents", request.clientCertificate())
        val consent = store.get(bankId, client.clientId, consentId)
        val data =
            consent.extensions.reversed().map {
                ExtensionData(
                    it.expirationDateTime.toString(),
                    it.previousExpirationDateTime?.toString(),
                    it.requestDateTime.toString(),
                    it.customerIpAddress,
                    it.customerUserAgent,
                )
            }
        return paged(data, "${self(bankId, consentId)}/extensions", page, pageSize)
    }

    private fun self(
        bankId: String,
        consentId: String,
    ) = "${properties.mtlsBaseUrl}/$bankId/open-banking/consents/v3/consents/$consentId"

    private fun unprocessable(
        code: String,
        detail: String,
    ) = OfbException(HttpStatus.UNPROCESSABLE_ENTITY, code, detail)

    companion object {
        val SUPPORTED_PERMISSIONS =
            setOf(
                "ACCOUNTS_READ",
                "ACCOUNTS_BALANCES_READ",
                "ACCOUNTS_TRANSACTIONS_READ",
                "ACCOUNTS_OVERDRAFT_LIMITS_READ",
                "CREDIT_CARDS_ACCOUNTS_READ",
                "CREDIT_CARDS_ACCOUNTS_LIMITS_READ",
                "CREDIT_CARDS_ACCOUNTS_TRANSACTIONS_READ",
                "CREDIT_CARDS_ACCOUNTS_BILLS_READ",
                "CREDIT_CARDS_ACCOUNTS_BILLS_TRANSACTIONS_READ",
                "CUSTOMERS_PERSONAL_IDENTIFICATIONS_READ",
                "BANK_FIXED_INCOMES_READ",
                "CREDIT_FIXED_INCOMES_READ",
                "FUNDS_READ",
                "VARIABLE_INCOMES_READ",
                "TREASURE_TITLES_READ",
                "RESOURCES_READ",
            )
    }
}
