package io.github.gharachide.ofci.api.ofb

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import io.github.gharachide.ofci.api.config.OfciProperties
import io.github.gharachide.ofci.core.application.port.TokenVault
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import io.github.gharachide.ofci.pki.CertificateBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.boot.ssl.SslBundles
import org.springframework.stereotype.Component
import java.net.URI
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * Tudo que envolve tokens das transmissoras do lado do OFCI:
 * - valida `id_token` (assinatura, iss, aud, nonce) e access tokens JWT do banco;
 * - confere que o access token está vinculado ao NOSSO certificado (`cnf.x5t#S256`, RFC 8705).
 *   Se o banco emitir um token sem binding, ou para outro certificado, a jornada é abortada;
 * - devolve um token válido para o consentimento, renovando com refresh_token quando expira.
 */
@Component
class CertificateBoundTokens(
    private val client: OfbClient,
    private val vault: TokenVault,
    private val properties: OfciProperties,
    private val clock: Clock,
    sslBundles: SslBundles,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val bankKeys = ConcurrentHashMap<InstitutionId, JWKSource<SecurityContext>>()
    private val refreshLocks = ConcurrentHashMap<ConsentId, Mutex>()

    /** Thumbprint do certificado de cliente do OFCI, lido do mesmo SSL bundle usado no mTLS. */
    val ownThumbprint: String =
        sslBundles.getBundle(OfbClient.CLIENT_BUNDLE).stores.keyStore.let { store ->
            val alias = store.aliases().toList().first { store.isKeyEntry(it) }
            CertificateBinding.thumbprint(store.getCertificate(alias) as X509Certificate)
        }

    suspend fun validateIdToken(
        institution: Institution,
        idToken: String,
        expectedNonce: String,
    ) {
        val discovery = client.discovery(institution)
        process(
            institution,
            idToken,
            DefaultJWTClaimsVerifier(
                properties.clientId,
                JWTClaimsSet
                    .Builder()
                    .issuer(discovery.issuer)
                    .claim("nonce", expectedNonce)
                    .build(),
                setOf("sub", "iat", "exp"),
            ),
        )
    }

    /** RFC 8705 do lado do cliente: o token que recebemos precisa estar preso ao nosso certificado. */
    suspend fun requireBoundToUs(
        institution: Institution,
        accessToken: String,
    ) {
        // Token opaco: só o banco consegue checar o binding (ele faz isso a cada chamada).
        if (accessToken.count { it == '.' } != 2) {
            log.info("Access token opaco de {}: binding conferido apenas pela transmissora", institution.id)
            return
        }
        val discovery = client.discovery(institution)
        val claims =
            process(
                institution,
                accessToken,
                DefaultJWTClaimsVerifier(JWTClaimsSet.Builder().issuer(discovery.issuer).build(), setOf("exp", "cnf")),
            )
        val thumbprint = (claims.getJSONObjectClaim("cnf")?.get("x5t#S256") as? String)
        if (thumbprint != ownThumbprint) {
            throw InvalidAuthorizationException("Access token não está vinculado ao certificado do OFCI (cnf.x5t#S256 = $thumbprint)")
        }
    }

    /**
     * Confere a resposta assinada da API de pagamentos: assinatura com a chave do banco,
     * `aud` = nosso client_id, `iss` = CNPJ da instituição e `iat` recente. Devolve as claims.
     */
    suspend fun verifyMessage(
        institution: Institution,
        jws: String,
    ): JWTClaimsSet {
        val claims =
            process(
                institution,
                jws,
                DefaultJWTClaimsVerifier(properties.clientId, JWTClaimsSet.Builder().issuer(institution.cnpj).build(), setOf("iat", "jti")),
            )
        val age =
            java.time.Duration
                .between(claims.issueTime.toInstant(), clock.instant())
                .abs()
        if (age > java.time.Duration.ofMinutes(5)) throw InvalidAuthorizationException("Resposta assinada com iat fora da janela")
        return claims
    }

    /** Token válido para o consentimento, renovado com refresh_token (com rotação) quando expirado. */
    suspend fun forConsent(
        institution: Institution,
        consent: Consent,
    ): String {
        val current = vault.find(consent.id) ?: throw ConsentNotActiveException("Sem tokens para o consentimento ${consent.id}")
        if (!current.isExpired(clock.instant())) return current.accessToken

        // Várias requisições podem achar o token expirado ao mesmo tempo: só uma renova.
        return refreshLocks.computeIfAbsent(consent.id) { Mutex() }.withLock {
            val latest = vault.find(consent.id) ?: throw ConsentNotActiveException("Sem tokens para o consentimento ${consent.id}")
            if (!latest.isExpired(clock.instant())) return@withLock latest.accessToken
            val refreshToken = latest.refreshToken ?: throw ConsentNotActiveException("Token expirado e sem refresh_token")
            val response = client.requestToken(institution, "refresh_token", mapOf("refresh_token" to refreshToken))
            requireBoundToUs(institution, response.accessToken)
            val renewed =
                TokenSet(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken ?: refreshToken,
                    expiresAt = clock.instant().plusSeconds(response.expiresIn),
                    scope = response.scope ?: latest.scope,
                )
            vault.store(consent.id, renewed)
            log.info("Token do consentimento {} renovado via refresh_token", consent.id)
            renewed.accessToken
        }
    }

    private suspend fun process(
        institution: Institution,
        jwt: String,
        verifier: DefaultJWTClaimsVerifier<SecurityContext>,
    ): JWTClaimsSet {
        val discovery = client.discovery(institution)
        val keys =
            bankKeys.computeIfAbsent(
                institution.id,
            ) { JWKSourceBuilder.create<SecurityContext>(URI(discovery.jwksUri).toURL()).build() }
        val processor =
            DefaultJWTProcessor<SecurityContext>().apply {
                jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.PS256, keys)
                jwtClaimsSetVerifier = verifier
                // Access tokens usam typ "at+jwt" (RFC 9068); id_tokens, "JWT".
                jwsTypeVerifier =
                    com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier(
                        com.nimbusds.jose.JOSEObjectType.JWT,
                        com.nimbusds.jose.JOSEObjectType("at+jwt"),
                        null,
                    )
            }
        // A busca do JWKS é bloqueante (nimbus): sai da thread do event loop.
        return withContext(Dispatchers.IO) {
            runCatching { processor.process(jwt, null) }.getOrElse { throw InvalidAuthorizationException("JWT inválido: ${it.message}") }
        }
    }
}
