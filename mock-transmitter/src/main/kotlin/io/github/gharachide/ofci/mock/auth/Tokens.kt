package io.github.gharachide.ofci.mock.auth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.consent.ConsentStore
import io.github.gharachide.ofci.mock.consent.MockConsent
import io.github.gharachide.ofci.mock.consent.Status
import io.github.gharachide.ofci.mock.web.OfbException
import io.github.gharachide.ofci.pki.CertificateBinding
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Estado de um access token emitido. O token em si é um JWT; este registro permite revogá-lo. */
data class IssuedToken(
    val clientId: String,
    val bankId: String,
    val scope: String,
    val expiresAt: Instant,
    /** `cnf.x5t#S256`: thumbprint do certificado ao qual o token está vinculado (RFC 8705). */
    val certificateThumbprint: String,
    val consentId: String? = null,
)

data class IssuedTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresIn: Long,
    val scope: String,
    val idToken: String?,
)

/**
 * Emite e valida tokens. Todo access token é um JWT assinado pelo banco com a claim
 * `cnf: {"x5t#S256": ...}`: ele só vale quando apresentado pela mesma conexão mTLS
 * (mesmo certificado) que o obteve. Um token vazado não serve para quem não tem a chave privada.
 */
@Component
class Tokens(
    banks: Banks,
    private val consents: ConsentStore,
    private val rejections: SecurityRejections,
) {
    private val random = SecureRandom()
    private val accessTokens = ConcurrentHashMap<String, IssuedToken>()
    private val refreshTokens = ConcurrentHashMap<String, IssuedToken>()

    /** Cada banco tem o próprio par de chaves, publicado em `/{bank}/auth/jwks`. */
    private val signingKeys: Map<String, RSAKey> =
        banks.all().associate { bank ->
            bank.id to RSAKeyGenerator(2048).keyID("${bank.id}-${UUID.randomUUID()}").keyUse(KeyUse.SIGNATURE).generate()
        }

    fun jwks(bankId: String): JWKSet = JWKSet(signingKeys.getValue(bankId).toPublicJWK())

    fun issueClientToken(
        clientId: String,
        bankId: String,
        scope: String,
        issuer: String,
        certificate: X509Certificate,
    ): IssuedTokens {
        val token = IssuedToken(clientId, bankId, scope, Instant.now().plus(TOKEN_TTL), CertificateBinding.thumbprint(certificate))
        return IssuedTokens(accessToken(token, issuer), null, TOKEN_TTL.seconds, scope, null)
    }

    fun issueConsentTokens(
        clientId: String,
        bankId: String,
        consent: MockConsent,
        scope: String,
        issuer: String,
        nonce: String?,
        certificate: X509Certificate,
    ): IssuedTokens = issueConsentTokens(clientId, bankId, consent.consentId, consent.cpf, scope, issuer, nonce, certificate)

    /** Tokens de uma autorização: vale para consentimentos de dados e recorrentes (Pix Automático). */
    fun issueConsentTokens(
        clientId: String,
        bankId: String,
        consentId: String,
        cpf: String,
        scope: String,
        issuer: String,
        nonce: String?,
        certificate: X509Certificate,
    ): IssuedTokens {
        val token =
            IssuedToken(
                clientId,
                bankId,
                scope,
                Instant.now().plus(TOKEN_TTL),
                CertificateBinding.thumbprint(certificate),
                consentId,
            )
        val refresh = randomToken()
        refreshTokens[refresh] = token
        return IssuedTokens(
            accessToken(token, issuer),
            refresh,
            TOKEN_TTL.seconds,
            scope,
            idToken(bankId, issuer, clientId, cpf, nonce),
        )
    }

    /** Refresh com rotação; o novo token continua vinculado ao certificado de quem pediu. */
    fun refresh(
        clientId: String,
        bankId: String,
        refreshToken: String,
        issuer: String,
        certificate: X509Certificate,
    ): IssuedTokens {
        val previous =
            refreshTokens.remove(refreshToken)?.takeIf { it.clientId == clientId && it.bankId == bankId }
                ?: throw invalidGrant("refresh_token inválido")
        if (previous.certificateThumbprint != CertificateBinding.thumbprint(certificate)) {
            rejections.record(bankId, "refresh_token_cnf_mismatch", "refresh_token apresentado com outro certificado")
            throw invalidGrant("refresh_token vinculado a outro certificado")
        }
        val consent = consents.find(previous.consentId!!) ?: throw invalidGrant("Refresh só é suportado para consentimentos de dados")
        if (consent.status != Status.AUTHORISED) throw invalidGrant("Consentimento não está autorizado")
        return issueConsentTokens(clientId, bankId, consent, previous.scope, issuer, null, certificate)
    }

    /** Valida token de client_credentials com o escopo exigido. */
    fun requireClientToken(
        bankId: String,
        authorization: String,
        scope: String,
        certificate: X509Certificate?,
    ): IssuedToken {
        val token = requireBound(bankId, authorization, certificate)
        if (scope !in token.scope.split(" ")) throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Escopo $scope ausente")
        return token
    }

    /** Valida o token de um consentimento, o certificado e, se informada, a permissão exigida. */
    fun requireConsent(
        bankId: String,
        authorization: String,
        certificate: X509Certificate?,
        permission: String? = null,
        scope: String? = null,
    ): MockConsent {
        val token = requireBound(bankId, authorization, certificate)
        if (scope != null && scope !in token.scope.split(" ")) {
            throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "O token não tem o escopo $scope")
        }
        val consentId = token.consentId ?: throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Token sem consentimento associado")
        val consent = consents.get(bankId, token.clientId, consentId)
        when (consent.status) {
            Status.AUTHORISED -> Unit
            Status.REJECTED -> throw OfbException(HttpStatus.UNAUTHORIZED, "CONSENTIMENTO_EM_STATUS_REJEITADO", "Consentimento rejeitado")
            Status.AWAITING_AUTHORISATION ->
                throw OfbException(HttpStatus.UNAUTHORIZED, "CONSENTIMENTO_PENDENTE_AUTORIZACAO", "Consentimento pendente")
        }
        if (permission != null && permission !in consent.permissions) {
            throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "O consentimento não possui a permissão $permission")
        }
        return consent
    }

    /** Valida qualquer token do banco (client_credentials ou de consentimento) e o vínculo com o certificado. */
    fun requireToken(
        bankId: String,
        authorization: String,
        certificate: X509Certificate?,
    ): IssuedToken = requireBound(bankId, authorization, certificate)

    /** Esquece os access tokens de aplicação (sem consentimento) do banco, como num restart. Devolve quantos. */
    fun forgetApplicationTokens(bankId: String): Int {
        val forgotten = accessTokens.filterValues { it.bankId == bankId && it.consentId == null }.keys
        forgotten.forEach(accessTokens::remove)
        return forgotten.size
    }

    /** client_id dono de um token, sem validar o certificado (usado só para endereçar respostas de erro). */
    fun peekClientId(
        bankId: String,
        authorization: String,
    ): String? = accessTokens[authorization.removePrefix("Bearer ").trim()]?.takeIf { it.bankId == bankId }?.clientId

    /** Assina um payload (JWS PS256) com a chave do banco: usado nas mensagens da API de pagamentos. */
    fun signPayload(
        bankId: String,
        claims: JWTClaimsSet,
    ): String = sign(bankId, claims, JOSEObjectType.JWT)

    fun revokeForConsent(consentId: String) {
        accessTokens.values.removeIf { it.consentId == consentId }
        refreshTokens.values.removeIf { it.consentId == consentId }
    }

    /** O coração do RFC 8705: o thumbprint do certificado da conexão precisa bater com o `cnf` do token. */
    private fun requireBound(
        bankId: String,
        authorization: String,
        certificate: X509Certificate?,
    ): IssuedToken {
        val raw = authorization.removePrefix("Bearer ").trim()
        val token =
            accessTokens[raw]?.takeIf { it.bankId == bankId && it.expiresAt.isAfter(Instant.now()) }
                ?: throw OfbException(HttpStatus.UNAUTHORIZED, "UNAUTHORISED", "Token inválido ou expirado")
        if (certificate == null) {
            rejections.record(bankId, "missing_client_certificate", "Token apresentado sem certificado de cliente")
            throw OfbException(HttpStatus.UNAUTHORIZED, "UNAUTHORISED", "Certificado de cliente ausente")
        }
        if (CertificateBinding.thumbprint(certificate) != token.certificateThumbprint) {
            rejections.record(bankId, "token_cnf_mismatch", "Token vinculado a outro certificado (possível token roubado)")
            throw OfbException(HttpStatus.UNAUTHORIZED, "UNAUTHORISED", "Token vinculado a outro certificado (RFC 8705)")
        }
        return token
    }

    private fun accessToken(
        token: IssuedToken,
        issuer: String,
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject(token.consentId ?: token.clientId)
                .claim("client_id", token.clientId)
                .claim("scope", token.scope)
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date())
                .expirationTime(Date.from(token.expiresAt))
                .claim("cnf", mapOf("x5t#S256" to token.certificateThumbprint))
                .apply { token.consentId?.let { claim("consent_id", it) } }
                .build()
        return sign(token.bankId, claims, JOSEObjectType("at+jwt")).also { accessTokens[it] = token }
    }

    private fun idToken(
        bankId: String,
        issuer: String,
        clientId: String,
        cpf: String,
        nonce: String?,
    ): String {
        val now = Instant.now()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject(UUID.nameUUIDFromBytes("$bankId:$cpf".toByteArray()).toString())
                .audience(clientId)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(TOKEN_TTL)))
                .apply { nonce?.let { claim("nonce", it) } }
                .build()
        return sign(bankId, claims, JOSEObjectType.JWT)
    }

    private fun sign(
        bankId: String,
        claims: JWTClaimsSet,
        type: JOSEObjectType,
    ): String {
        val key = signingKeys.getValue(bankId)
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.PS256)
                .keyID(key.keyID)
                .type(type)
                .build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
    }

    private fun randomToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    companion object {
        val TOKEN_TTL: Duration = Duration.ofMinutes(15)
    }
}
