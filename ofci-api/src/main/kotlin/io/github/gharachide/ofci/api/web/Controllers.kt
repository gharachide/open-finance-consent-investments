package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.api.observability.withRequestContext
import io.github.gharachide.ofci.core.application.port.CustomerContext
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.usecase.CompleteAuthorization
import io.github.gharachide.ofci.core.application.usecase.ExtendConsent
import io.github.gharachide.ofci.core.application.usecase.GetConsent
import io.github.gharachide.ofci.core.application.usecase.ListConsents
import io.github.gharachide.ofci.core.application.usecase.ReadAccounts
import io.github.gharachide.ofci.core.application.usecase.RequestConsent
import io.github.gharachide.ofci.core.application.usecase.RevokeConsent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.micrometer.observation.ObservationRegistry
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.time.Clock
import java.time.Duration

/**
 * Identificação do usuário final. Para manter o projeto focado em Open Finance, o CPF chega
 * no header `X-User-Cpf`; em produção ele viria do token OIDC da sessão do app.
 */
const val USER_HEADER = "X-User-Cpf"

private fun user(raw: String) = Cpf.of(raw)

@RestController
@RequestMapping("/api/v1/institutions")
@Tag(name = "Instituições", description = "Transmissoras descobertas no Diretório")
class InstitutionsController(
    private val directory: InstitutionDirectory,
) {
    @GetMapping
    @Operation(summary = "Lista as instituições disponíveis para conectar")
    fun list() = directory.all().map { InstitutionResponse(it.id.value, it.name, it.cnpj) }
}

@RestController
@RequestMapping("/api/v1/consents")
@Tag(name = "Consentimentos", description = "Ciclo de vida do consentimento (Consents API v3, FAPI-BR)")
class ConsentsController(
    private val requestConsent: RequestConsent,
    private val completeAuthorization: CompleteAuthorization,
    private val revokeConsent: RevokeConsent,
    private val extendConsent: ExtendConsent,
    private val listConsents: ListConsents,
    private val getConsent: GetConsent,
    private val readAccounts: ReadAccounts,
    private val observations: ObservationRegistry,
    private val clock: Clock,
    private val sessions: io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository,
    private val completeRecurring: io.github.gharachide.ofci.core.application.usecase.CompleteRecurringAuthorization,
) {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Inicia o consentimento",
        description = "Cria o consentimento na transmissora (mTLS) e envia a autorização via PAR com PKCE. Devolve a URL da tela do banco.",
    )
    suspend fun create(
        @Parameter(example = "52998224725") @RequestHeader(USER_HEADER) userCpf: String,
        @Valid @RequestBody body: CreateConsentRequest,
    ): ConsentCreatedResponse =
        observations.withRequestContext {
            val expiresAt = body.expirationDateTime ?: clock.instant().plus(Duration.ofDays(90))
            val result =
                requestConsent(RequestConsent.Command(user(userCpf), InstitutionId(body.institutionId), body.dataGroups, expiresAt))
            ConsentCreatedResponse(ConsentResponse.of(result.consent), result.authorizationUrl.toString())
        }

    @GetMapping
    @Operation(summary = "Lista os consentimentos do usuário")
    fun list(
        @RequestHeader(USER_HEADER) userCpf: String,
    ) = listConsents(user(userCpf)).map(ConsentResponse::of)

    @GetMapping("/{id}")
    @Operation(summary = "Detalha um consentimento")
    fun get(
        @RequestHeader(USER_HEADER) userCpf: String,
        @PathVariable id: String,
    ) = ConsentResponse.of(getConsent(user(userCpf), ConsentId.parse(id)))

    @GetMapping("/{id}/history")
    @Operation(
        summary = "Histórico de transições",
        description = "Trilha de auditoria: cada mudança de estado, com evento, motivo e quem rejeitou.",
    )
    fun history(
        @RequestHeader(USER_HEADER) userCpf: String,
        @PathVariable id: String,
    ) = getConsent(user(userCpf), ConsentId.parse(id)).history.map(TransitionResponse::of)

    @PostMapping("/{id}/extends")
    @Operation(
        summary = "Renova o consentimento",
        description = "POST /consents/{id}/extends na transmissora, com o token do consentimento e os headers do usuário presente.",
    )
    suspend fun extend(
        @RequestHeader(USER_HEADER) userCpf: String,
        @RequestHeader("User-Agent", required = false) userAgent: String?,
        @PathVariable id: String,
        @RequestBody body: ExtendConsentRequest,
        request: HttpServletRequest,
    ): ConsentResponse =
        observations.withRequestContext {
            val customer = CustomerContext(request.remoteAddr, userAgent ?: "desconhecido")
            ConsentResponse.of(extendConsent(user(userCpf), ConsentId.parse(id), body.expirationDateTime, customer))
        }

    @DeleteMapping("/{id}")
    @Operation(summary = "Revoga o consentimento", description = "DELETE /consents/{id} na transmissora e apaga os tokens.")
    suspend fun revoke(
        @RequestHeader(USER_HEADER) userCpf: String,
        @PathVariable id: String,
    ): ConsentResponse = observations.withRequestContext { ConsentResponse.of(revokeConsent(user(userCpf), ConsentId.parse(id))) }

    @GetMapping("/{id}/accounts")
    @Operation(
        summary = "Prova de uso: lista as contas",
        description = "Chama a Accounts API v2 com o token vinculado ao certificado. Se o banco recusar, sincroniza e responde 403.",
    )
    suspend fun accounts(
        @RequestHeader(USER_HEADER) userCpf: String,
        @PathVariable id: String,
    ): List<AccountResponse> = observations.withRequestContext { readAccounts(user(userCpf), ConsentId.parse(id)).map(AccountResponse::of) }

    /** Redirect de volta da transmissora. É acessado pelo navegador do usuário, por isso responde HTML. */
    @GetMapping("/callback", produces = [MediaType.TEXT_HTML_VALUE])
    @Operation(summary = "Retorno da autorização (redirect_uri)")
    suspend fun callback(
        @RequestParam state: String,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) error: String?,
        @RequestParam(required = false) iss: String?,
    ): String =
        observations.withRequestContext {
            // Dados e Pix Automático usam o mesmo redirect_uri; a sessão diz qual jornada continua.
            if (sessions.purposeOf(state) == io.github.gharachide.ofci.core.domain.auth.AuthorizationPurpose.RECURRING_PAYMENT) {
                val result = completeRecurring(CompleteAuthorization.Command(state, code, error, iss))
                val consent = result.consent
                return@withRequestContext if (consent.status.name == "AUTHORISED") {
                    val first =
                        result.firstPayment?.let { " Primeiro pagamento de R$ ${it.amount} enviado (${it.status ?: "aguardando envio"})." }
                            ?: ""
                    resultPage(
                        "Pix Automático autorizado",
                        "${consent.creditor.name} poderá cobrar até R$ ${consent.terms.maximumAmount} por período.$first",
                        consent.id.toString(),
                    )
                } else {
                    resultPage(
                        "Pix Automático não autorizado",
                        "Nenhuma cobrança será feita (${consent.rejectionReason}).",
                        consent.id.toString(),
                    )
                }
            }
            val consent = completeAuthorization(CompleteAuthorization.Command(state, code, error, iss))
            val (title, text) =
                if (consent.status == ConsentStatus.AUTHORISED) {
                    "Consentimento autorizado" to
                        "O OFCI já pode acessar os dados de ${consent.institutionId} até ${consent.expiresAt.toString().take(10)}."
                } else {
                    "Consentimento não autorizado" to
                        "Nenhum dado de ${consent.institutionId} será compartilhado (${consent.rejection?.reason})."
                }
            resultPage(title, text, consent.id.toString())
        }

    private fun resultPage(
        title: String,
        text: String,
        consentId: String,
    ): String {
        fun e(s: String) = HtmlUtils.htmlEscape(s, "UTF-8")
        return """
            <!DOCTYPE html><html lang="pt-BR"><head><meta charset="utf-8"><title>OFCI · ${e(title)}</title>
            <style>body{font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:100vh;margin:0;background:#0f1a17;color:#e8f2ee}
            main{max-width:440px;padding:32px;border-radius:16px;background:#16241f}code{color:#7ee2b8}</style></head>
            <body><main><h1>${e(title)}</h1><p>${e(text)}</p>
            <p>Consentimento <code>${e(consentId)}</code></p></main></body></html>
            """.trimIndent()
    }
}
