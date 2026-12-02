package io.github.gharachide.ofci.core.domain.auth

import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * Par PKCE (RFC 7636). O FAPI-BR exige `code_challenge_method=S256`:
 * o verifier fica guardado no OFCI e só o hash vai na requisição de autorização.
 */
data class Pkce(
    val codeVerifier: String,
) {
    init {
        require(codeVerifier.length in 43..128) { "code_verifier deve ter entre 43 e 128 caracteres" }
    }

    val codeChallenge: String
        get() = base64Url(MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII)))

    val method: String get() = "S256"

    companion object {
        fun generate(): Pkce = Pkce(randomToken(64))
    }
}

/** O que está sendo autorizado: compartilhamento de dados ou uma recorrência de pagamento. */
enum class AuthorizationPurpose { DATA_SHARING, RECURRING_PAYMENT }

/**
 * Estado de uma jornada de autorização em andamento: liga o `state` que volta no redirect
 * ao consentimento e guarda os segredos (verifier e nonce) que nunca saem do OFCI.
 * As duas jornadas usam o mesmo `redirect_uri`; [purpose] diz para onde o retorno vai.
 */
data class AuthorizationSession(
    val state: String,
    val nonce: String,
    val pkce: Pkce,
    /** Id interno do consentimento (de dados ou recorrente, conforme [purpose]). */
    val consentId: ConsentId,
    val institutionId: InstitutionId,
    val createdAt: Instant,
    val purpose: AuthorizationPurpose = AuthorizationPurpose.DATA_SHARING,
) {
    val expiresAt: Instant get() = createdAt.plus(TTL)

    fun isExpired(now: Instant): Boolean = now.isAfter(expiresAt)

    companion object {
        val TTL: Duration = Duration.ofMinutes(10)

        fun start(
            consentId: ConsentId,
            institutionId: InstitutionId,
            now: Instant,
            purpose: AuthorizationPurpose = AuthorizationPurpose.DATA_SHARING,
        ) = AuthorizationSession(
            state = randomToken(32),
            nonce = randomToken(32),
            pkce = Pkce.generate(),
            consentId = consentId,
            institutionId = institutionId,
            createdAt = now,
            purpose = purpose,
        )
    }
}

/** Tokens emitidos pela transmissora para um consentimento. */
data class TokenSet(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAt: Instant,
    val scope: String,
) {
    fun isExpired(
        now: Instant,
        skew: Duration = Duration.ofSeconds(30),
    ): Boolean = !now.plus(skew).isBefore(expiresAt)

    override fun toString(): String = "TokenSet(accessToken=***, refreshToken=***, expiresAt=$expiresAt, scope=$scope)"
}

private val secureRandom = SecureRandom()

internal fun randomToken(bytes: Int): String = ByteArray(bytes).also(secureRandom::nextBytes).let(::base64Url).take(bytes)

private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
