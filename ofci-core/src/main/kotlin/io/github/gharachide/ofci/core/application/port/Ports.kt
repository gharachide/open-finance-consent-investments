package io.github.gharachide.ofci.core.application.port

import io.github.gharachide.ofci.core.domain.auth.AuthorizationPurpose
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.ConsentTransition
import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.finance.Account
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.net.URI
import java.time.Instant

// ---------- Persistência ----------

interface ConsentRepository {
    /** Salva o agregado e as linhas novas do histórico. */
    fun save(consent: Consent): Consent

    fun findById(id: ConsentId): Consent?

    fun findByOwner(owner: Cpf): List<Consent>

    /** Consentimentos que ainda podem mudar sozinhos (aguardando ou autorizados), para os jobs de expiração e sincronização. */
    fun findOpen(limit: Int): List<Consent>
}

interface AuthorizationSessionRepository {
    fun save(session: AuthorizationSession)

    /** Busca e remove a sessão de forma atômica: cada `state` só pode ser usado uma vez. */
    fun consume(state: String): AuthorizationSession?

    /** Só lê, sem consumir. Usado para decidir qual jornada (dados ou pagamento) trata o retorno. */
    fun purposeOf(state: String): AuthorizationPurpose?
}

/** Cofre de tokens. Os tokens ficam cifrados em repouso. */
interface TokenVault {
    fun store(
        consentId: ConsentId,
        tokens: TokenSet,
    )

    fun find(consentId: ConsentId): TokenSet?

    fun delete(consentId: ConsentId)
}

interface InstitutionDirectory {
    fun all(): List<Institution>

    fun find(id: InstitutionId): Institution?
}

// ---------- Transmissora (Open Finance Brasil) ----------

data class ConsentCreation(
    val owner: Cpf,
    val permissions: Set<Permission>,
    val expiresAt: Instant,
)

data class RemoteConsent(
    val externalId: String,
    val status: ConsentStatus,
    val permissions: Set<Permission>,
    val expiresAt: Instant?,
    val rejection: Rejection? = null,
)

/** Dados do usuário presente, exigidos pela especificação para renovar um consentimento. */
data class CustomerContext(
    val ipAddress: String,
    val userAgent: String,
)

/**
 * Fala com a API de Consentimentos e com o servidor de autorização da transmissora no perfil
 * FAPI-BR: mTLS em todo o back-channel, `private_key_jwt`, PAR, PKCE e tokens vinculados ao
 * certificado (RFC 8705).
 */
interface ConsentGateway {
    suspend fun createConsent(
        institution: Institution,
        request: ConsentCreation,
    ): RemoteConsent

    suspend fun fetchConsent(
        institution: Institution,
        externalId: String,
    ): RemoteConsent

    suspend fun revokeConsent(
        institution: Institution,
        externalId: String,
    )

    /** Envia a requisição de autorização via PAR e devolve a URL para redirecionar o usuário. */
    suspend fun authorizationUrl(
        institution: Institution,
        consent: Consent,
        session: AuthorizationSession,
    ): URI

    /** Troca o `code` por tokens e confere que o access token está vinculado ao nosso certificado. */
    suspend fun exchangeCode(
        institution: Institution,
        code: String,
        session: AuthorizationSession,
    ): TokenSet

    /** `POST /consents/{id}/extends`, com o token do próprio consentimento. */
    suspend fun extendConsent(
        institution: Institution,
        consent: Consent,
        newExpiration: Instant,
        customer: CustomerContext,
    ): RemoteConsent
}

/** Accounts API v2, usada como prova de que o consentimento autorizado dá acesso aos dados. */
interface AccountsGateway {
    suspend fun accounts(
        institution: Institution,
        consent: Consent,
    ): List<Account>
}

// ---------- Observabilidade ----------

/**
 * Eventos de negócio. O núcleo não conhece Micrometer: quem implementa decide se cada
 * transição vira métrica, log de auditoria ou mensagem num tópico.
 */
fun interface ConsentEvents {
    fun transitioned(
        consent: Consent,
        transition: ConsentTransition,
    )

    object None : ConsentEvents {
        override fun transitioned(
            consent: Consent,
            transition: ConsentTransition,
        ) = Unit
    }
}

/** Spans de negócio, sem depender de OpenTelemetry. O padrão não faz nada, o que mantém os testes simples. */
interface Telemetry {
    suspend fun <T> span(
        name: String,
        attributes: Map<String, String> = emptyMap(),
        block: suspend () -> T,
    ): T = block()

    object None : Telemetry
}
