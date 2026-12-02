package io.github.gharachide.ofci.mock.auth

import io.github.gharachide.ofci.mock.config.Bank
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.config.clientCertificate
import io.github.gharachide.ofci.mock.consent.ConsentStore
import io.github.gharachide.ofci.mock.consent.Status
import io.github.gharachide.ofci.mock.web.OfbException
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import org.springframework.web.util.UriComponentsBuilder
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Requisição de autorização recebida via PAR (RFC 9126), já validada. */
data class PushedRequest(
    val bankId: String,
    val clientId: String,
    val redirectUri: String,
    val state: String,
    val nonce: String,
    val codeChallenge: String,
    val consentId: String,
    val scope: String,
    val expiresAt: Instant,
)

data class AuthorizationCode(
    val request: PushedRequest,
    val expiresAt: Instant,
)

@Component
class AuthorizationStore {
    val pushed = ConcurrentHashMap<String, PushedRequest>()
    val codes = ConcurrentHashMap<String, AuthorizationCode>()
}

/**
 * Servidor de autorização de cada banco, no perfil de segurança FAPI-BR:
 * PAR obrigatório, request object assinado (PS256), PKCE S256 e autenticação private_key_jwt.
 */
@RestController
@RequestMapping("/{bankId}")
class AuthorizationServer(
    private val banks: Banks,
    private val properties: MockProperties,
    private val verifier: ClientJwtVerifier,
    private val registry: ClientRegistry,
    private val consents: ConsentStore,
    private val tokens: Tokens,
    private val store: AuthorizationStore,
    private val rejections: SecurityRejections,
    private val payments: io.github.gharachide.ofci.mock.payments.PaymentEngine,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun issuer(bankId: String) = "${properties.publicBaseUrl}/$bankId"

    private fun mtls(bankId: String) = "${properties.mtlsBaseUrl}/$bankId"

    /** Endpoint acessado pelo navegador do usuário; pode ter host diferente do back-channel. */
    private fun frontChannel(bankId: String) = "${properties.frontChannelBaseUrl ?: properties.publicBaseUrl}/$bankId"

    @GetMapping("/.well-known/openid-configuration")
    fun discovery(
        @PathVariable bankId: String,
    ): Map<String, Any> {
        banks.get(bankId)
        val issuer = issuer(bankId)
        return mapOf(
            "issuer" to issuer,
            "authorization_endpoint" to "${frontChannel(bankId)}/auth/authorize",
            "pushed_authorization_request_endpoint" to "${mtls(bankId)}/auth/par",
            "token_endpoint" to "${mtls(bankId)}/auth/token",
            "jwks_uri" to "$issuer/auth/jwks",
            // RFC 8705: endpoints que exigem mTLS e tokens vinculados ao certificado
            "mtls_endpoint_aliases" to
                mapOf(
                    "token_endpoint" to "${mtls(bankId)}/auth/token",
                    "pushed_authorization_request_endpoint" to "${mtls(bankId)}/auth/par",
                ),
            "tls_client_certificate_bound_access_tokens" to true,
            "require_pushed_authorization_requests" to true,
            "token_endpoint_auth_methods_supported" to listOf("private_key_jwt"),
            "token_endpoint_auth_signing_alg_values_supported" to listOf("PS256"),
            "request_object_signing_alg_values_supported" to listOf("PS256"),
            "id_token_signing_alg_values_supported" to listOf("PS256"),
            "code_challenge_methods_supported" to listOf("S256"),
            "grant_types_supported" to listOf("authorization_code", "client_credentials", "refresh_token"),
            "response_types_supported" to listOf("code"),
            "scopes_supported" to
                listOf(
                    "openid",
                    "consents",
                    "accounts",
                    "resources",
                    "recurring-payments",
                    "bank-fixed-incomes",
                    "credit-fixed-incomes",
                    "funds",
                    "variable-incomes",
                    "treasure-titles",
                ),
        )
    }

    @GetMapping("/auth/jwks")
    fun jwks(
        @PathVariable bankId: String,
    ): Map<String, Any> = tokens.jwks(bankId).toJSONObject()

    @PostMapping("/auth/par", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun pushedAuthorizationRequest(
        @PathVariable bankId: String,
        @RequestParam params: Map<String, String>,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any>> {
        banks.get(bankId)
        val issuer = issuer(bankId)
        val client =
            verifier.verifyAssertion(
                params["client_assertion_type"],
                params["client_assertion"],
                issuer,
                request.clientCertificate(),
                bankId,
            )
        val requestObject = params["request"] ?: throw invalidRequest("PAR exige request object assinado")
        val claims = verifier.verifyRequestObject(client, requestObject, issuer)

        val redirectUri = claims.getStringClaim("redirect_uri")
        if (redirectUri !in client.redirectUris) throw invalidRequest("redirect_uri não registrado")
        if (claims.getStringClaim("response_type") != "code") throw invalidRequest("response_type deve ser code")
        if (claims.getStringClaim("code_challenge_method") != "S256") throw invalidRequest("PKCE S256 é obrigatório")
        val scope = claims.getStringClaim("scope") ?: throw invalidRequest("scope ausente")
        val consentId =
            scope.split(" ").firstOrNull { it.startsWith("consent:") }?.removePrefix("consent:")
                ?: throw invalidRequest("scope deve conter consent:{consentId}")
        if ("openid" !in scope.split(" ")) throw invalidRequest("scope deve conter openid")
        val awaiting =
            payments.consent(consentId)?.takeIf { it.bankId == bankId && it.clientId == client.clientId }?.let {
                it.status == io.github.gharachide.ofci.mock.payments.RecurringStatus.AWAITING_AUTHORISATION
            } ?: (consents.get(bankId, client.clientId, consentId).status == Status.AWAITING_AUTHORISATION)
        if (!awaiting) throw invalidRequest("Consentimento não está aguardando autorização")

        val requestUri = "urn:ietf:params:oauth:request_uri:${UUID.randomUUID()}"
        store.pushed[requestUri] =
            PushedRequest(
                bankId = bankId,
                clientId = client.clientId,
                redirectUri = redirectUri,
                state = claims.getStringClaim("state") ?: throw invalidRequest("state ausente"),
                nonce = claims.getStringClaim("nonce") ?: throw invalidRequest("nonce ausente"),
                codeChallenge = claims.getStringClaim("code_challenge") ?: throw invalidRequest("code_challenge ausente"),
                consentId = consentId,
                scope = scope,
                expiresAt = Instant.now().plus(PAR_TTL),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(mapOf("request_uri" to requestUri, "expires_in" to PAR_TTL.seconds))
    }

    /** Tela em que o "cliente do banco" revisa e autoriza o compartilhamento. */
    @GetMapping("/auth/authorize", produces = [MediaType.TEXT_HTML_VALUE])
    fun authorize(
        @PathVariable bankId: String,
        @RequestParam("client_id") clientId: String,
        @RequestParam("request_uri") requestUri: String,
    ): String {
        val bank = banks.get(bankId)
        val request = pushedRequest(bankId, clientId, requestUri)
        payments.consent(request.consentId)?.let { rc ->
            val items =
                buildList {
                    add("Recebedor: ${rc.creditor.name} (CNPJ ${rc.creditor.cpfCnpj})")
                    add("Contrato: ${rc.description}")
                    add("Cobrança ${rc.interval.lowercase()} de até R$ ${rc.maximumAmount.toPlainString().replace('.', ',')}")
                    rc.firstPaymentAmount?.let { add("Primeiro pagamento agora: R$ ${it.toPlainString().replace('.', ',')}") }
                    add(if (rc.retryAccepted) "Aceita nova tentativa se faltar saldo" else "Sem novas tentativas se faltar saldo")
                }
            return consentPage(
                bank,
                requestUri,
                clientId,
                rc.cpf,
                "quer cobrar via Pix Automático",
                items,
                "de ${rc.startDate} a ${rc.endDate}",
            )
        }
        val consent = consents.get(bankId, clientId, request.consentId)
        val items = consent.permissions.filter { it != "RESOURCES_READ" }.map { PERMISSION_LABELS[it] ?: it }
        val validity = "válido até ${consent.expirationDateTime?.toString()?.substring(0, 10) ?: "prazo indeterminado"}"
        return consentPage(bank, requestUri, clientId, consent.cpf, "quer acessar seus dados", items, validity)
    }

    @PostMapping("/auth/authorize/decision", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun decide(
        @PathVariable bankId: String,
        @RequestParam("client_id") clientId: String,
        @RequestParam("request_uri") requestUri: String,
        @RequestParam decision: String,
    ): ResponseEntity<Unit> {
        val request = pushedRequest(bankId, clientId, requestUri)
        store.pushed.remove(requestUri)
        val redirect = UriComponentsBuilder.fromUriString(request.redirectUri)
        val recurring = payments.consent(request.consentId)
        if (recurring != null) {
            if (decision == "approve") {
                payments.updateConsent(request.consentId) {
                    if (it.status != io.github.gharachide.ofci.mock.payments.RecurringStatus.AWAITING_AUTHORISATION) {
                        throw invalidRequest("Consentimento não está aguardando autorização")
                    }
                    it.copy(
                        status = io.github.gharachide.ofci.mock.payments.RecurringStatus.AUTHORISED,
                        statusUpdateDateTime = payments.now(),
                    )
                }
                val code = UUID.randomUUID().toString()
                store.codes[code] = AuthorizationCode(request, Instant.now().plus(CODE_TTL))
                redirect.queryParam("code", code)
                log.info("Consentimento recorrente {} autorizado pelo pagador", request.consentId)
            } else {
                payments.updateConsent(request.consentId) {
                    it.copy(
                        status = io.github.gharachide.ofci.mock.payments.RecurringStatus.REJECTED,
                        rejectionReason = "REJEITADO_USUARIO",
                        statusUpdateDateTime = payments.now(),
                    )
                }
                redirect.queryParam("error", "access_denied").queryParam("error_description", "Pagador recusou a recorrência")
            }
        } else if (decision == "approve") {
            consents.update(request.consentId) {
                if (it.status != Status.AWAITING_AUTHORISATION) throw invalidRequest("Consentimento não está aguardando autorização")
                it.copy(status = Status.AUTHORISED, statusUpdateDateTime = Instant.now())
            }
            val code = UUID.randomUUID().toString()
            store.codes[code] = AuthorizationCode(request, Instant.now().plus(CODE_TTL))
            redirect.queryParam("code", code)
            log.info("Consentimento {} autorizado pelo usuário", request.consentId)
        } else {
            consents.update(request.consentId) { it.reject("USER", "CUSTOMER_MANUALLY_REJECTED") }
            redirect.queryParam("error", "access_denied").queryParam("error_description", "Usuário recusou o compartilhamento")
            log.info("Consentimento {} recusado pelo usuário", request.consentId)
        }
        val location =
            redirect
                .queryParam("state", request.state)
                .queryParam("iss", issuer(bankId))
                .encode()
                .build()
                .toUri()
        return ResponseEntity.status(HttpStatus.FOUND).location(location).build()
    }

    @PostMapping("/auth/token", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun token(
        @PathVariable bankId: String,
        @RequestParam params: Map<String, String>,
        request: HttpServletRequest,
    ): Map<String, Any> {
        banks.get(bankId)
        val issuer = issuer(bankId)
        val certificate = request.clientCertificate()
        val client = verifier.verifyAssertion(params["client_assertion_type"], params["client_assertion"], issuer, certificate, bankId)
        val cert = checkNotNull(certificate) // verifyAssertion garante que existe
        val issued =
            when (params["grant_type"]) {
                "client_credentials" -> {
                    val scope = params["scope"] ?: "consents"
                    if (scope
                            .split(
                                " ",
                            ).any { it !in setOf("consents", "resources", "recurring-payments") }
                    ) {
                        throw invalidRequest("Escopo não permitido")
                    }
                    tokens.issueClientToken(client.clientId, bankId, scope, issuer, cert)
                }
                "authorization_code" -> exchangeCode(bankId, client.clientId, params, issuer, cert)
                "refresh_token" ->
                    tokens.refresh(
                        client.clientId,
                        bankId,
                        params["refresh_token"] ?: throw invalidRequest("refresh_token ausente"),
                        issuer,
                        cert,
                    )
                else -> throw OfbException(HttpStatus.BAD_REQUEST, "unsupported_grant_type", "grant_type não suportado")
            }
        return buildMap {
            put("access_token", issued.accessToken)
            put("token_type", "Bearer")
            put("expires_in", issued.expiresIn)
            put("scope", issued.scope)
            issued.refreshToken?.let { put("refresh_token", it) }
            issued.idToken?.let { put("id_token", it) }
        }
    }

    private fun exchangeCode(
        bankId: String,
        clientId: String,
        params: Map<String, String>,
        issuer: String,
        certificate: java.security.cert.X509Certificate,
    ): IssuedTokens {
        val code = store.codes.remove(params["code"].orEmpty()) ?: throw invalidGrant("code inválido ou já utilizado")
        val request = code.request
        if (code.expiresAt.isBefore(Instant.now())) throw invalidGrant("code expirado")
        if (request.clientId != clientId || request.bankId != bankId) throw invalidGrant("code emitido para outro cliente")
        if (params["redirect_uri"] != request.redirectUri) throw invalidGrant("redirect_uri divergente")
        val verifier = params["code_verifier"] ?: throw invalidGrant("code_verifier ausente")
        if (s256(verifier) != request.codeChallenge) {
            rejections.record(bankId, "pkce_mismatch", "code_verifier não confere com o code_challenge")
            throw invalidGrant("PKCE: code_verifier não confere")
        }
        payments.consent(request.consentId)?.let { rc ->
            return tokens.issueConsentTokens(clientId, bankId, rc.consentId, rc.cpf, request.scope, issuer, request.nonce, certificate)
        }
        val consent = consents.get(bankId, clientId, request.consentId)
        return tokens.issueConsentTokens(clientId, bankId, consent, request.scope, issuer, request.nonce, certificate)
    }

    private fun pushedRequest(
        bankId: String,
        clientId: String,
        requestUri: String,
    ): PushedRequest {
        registry.find(clientId) ?: throw invalidClient("Cliente desconhecido")
        val request = store.pushed[requestUri] ?: throw invalidRequest("request_uri inválido ou expirado")
        if (request.bankId != bankId || request.clientId != clientId || request.expiresAt.isBefore(Instant.now())) {
            throw invalidRequest("request_uri inválido ou expirado")
        }
        return request
    }

    private fun s256(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    private fun consentPage(
        bank: Bank,
        requestUri: String,
        clientId: String,
        cpf: String,
        headline: String,
        lines: List<String>,
        validity: String,
    ): String {
        fun e(s: String) = HtmlUtils.htmlEscape(s, "UTF-8")
        val maskedCpf = "***.${cpf.substring(3, 6)}.${cpf.substring(6, 9)}-**"
        val items = lines.joinToString("") { "<li>${e(it)}</li>" }
        return """
            <!DOCTYPE html>
            <html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>${e(bank.name)} · Autorizar compartilhamento</title>
            <style>
              body{font-family:system-ui,sans-serif;background:#f4f5f7;margin:0;display:grid;place-items:center;min-height:100vh;color:#1d2433}
              main{background:#fff;max-width:440px;width:100%;padding:32px;border-radius:16px;box-shadow:0 8px 32px rgba(0,0,0,.08)}
              h1{font-size:20px;margin:0 0 4px} .muted{color:#5b6478;font-size:14px} ul{padding-left:20px;line-height:1.7}
              .actions{display:flex;gap:12px;margin-top:24px} button{flex:1;padding:12px;border-radius:10px;font-size:15px;cursor:pointer;border:0}
              .ok{background:#1b6b4a;color:#fff} .no{background:#e9ebf0;color:#1d2433}
            </style></head>
            <body><main>
              <p class="muted">${e(bank.name)} · Open Finance Brasil</p>
              <h1><strong>${e(clientId)}</strong> ${e(headline)}</h1>
              <p class="muted">CPF $maskedCpf · ${e(validity)}</p>
              <ul>$items</ul>
              <form method="post" action="${e(frontChannel(bank.id))}/auth/authorize/decision">
                <input type="hidden" name="client_id" value="${e(clientId)}">
                <input type="hidden" name="request_uri" value="${e(requestUri)}">
                <div class="actions">
                  <button class="no" name="decision" value="reject">Recusar</button>
                  <button class="ok" name="decision" value="approve">Autorizar</button>
                </div>
              </form>
            </main></body></html>
            """.trimIndent()
    }

    private companion object {
        val PAR_TTL: Duration = Duration.ofMinutes(5)
        val CODE_TTL: Duration = Duration.ofSeconds(60)
        val PERMISSION_LABELS =
            mapOf(
                "ACCOUNTS_READ" to "Dados das contas",
                "ACCOUNTS_BALANCES_READ" to "Saldos",
                "ACCOUNTS_TRANSACTIONS_READ" to "Extrato de transações",
                "ACCOUNTS_OVERDRAFT_LIMITS_READ" to "Limites de cheque especial",
                "CUSTOMERS_PERSONAL_IDENTIFICATIONS_READ" to "Dados cadastrais",
                "BANK_FIXED_INCOMES_READ" to "Renda fixa bancária (CDB, LCI, LCA)",
                "CREDIT_FIXED_INCOMES_READ" to "Renda fixa de crédito (debêntures, CRI, CRA)",
                "TREASURE_TITLES_READ" to "Títulos do Tesouro Direto",
                "FUNDS_READ" to "Fundos de investimento",
                "VARIABLE_INCOMES_READ" to "Renda variável (ações)",
            )
    }
}
