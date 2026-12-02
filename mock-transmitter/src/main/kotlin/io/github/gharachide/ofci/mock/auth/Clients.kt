package io.github.gharachide.ofci.mock.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.web.OfbException
import io.github.gharachide.ofci.pki.CertificateBinding
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.net.URI
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/** Cliente (instituição receptora) registrado no Diretório, com as chaves públicas publicadas em `jwks_uri`. */
data class RegisteredClient(
    val clientId: String,
    val redirectUris: List<String>,
    val keys: JWKSource<SecurityContext>,
    val cnpj: String,
)

fun interface ClientRegistry {
    fun find(clientId: String): RegisteredClient?
}

@Component
class PropertiesClientRegistry(
    properties: MockProperties,
) : ClientRegistry {
    private val clients =
        properties.clients.mapValues { (id, client) ->
            // JWKSourceBuilder faz cache e recarrega quando aparece um `kid` desconhecido (rotação de chaves).
            RegisteredClient(
                id,
                client.redirectUris,
                JWKSourceBuilder.create<SecurityContext>(URI(client.jwksUri).toURL()).build(),
                client.cnpj,
            )
        }

    override fun find(clientId: String) = clients[clientId]
}

/**
 * Autentica o cliente em duas camadas, como no FAPI-BR:
 * 1. certificado mTLS: precisa existir e trazer o CNPJ registrado do cliente (OID 2.16.76.1.3.3);
 * 2. `client_assertion` (private_key_jwt, RFC 7523) assinado com a chave publicada no JWKS do cliente.
 * Também valida o request object enviado no PAR. Algoritmo PS256.
 */
@Component
class ClientJwtVerifier(
    private val registry: ClientRegistry,
    private val rejections: SecurityRejections,
) {
    private val usedJtis = ConcurrentHashMap<String, Instant>()

    fun verifyAssertion(
        assertionType: String?,
        assertion: String?,
        audience: String,
        certificate: X509Certificate?,
        bankId: String,
    ): RegisteredClient =
        try {
            verify(assertionType, assertion, audience, certificate)
        } catch (e: OfbException) {
            rejections.record(bankId, e.code, e.message)
            throw e
        }

    private fun verify(
        assertionType: String?,
        assertion: String?,
        audience: String,
        certificate: X509Certificate?,
    ): RegisteredClient {
        if (certificate == null) throw OfbException(HttpStatus.UNAUTHORIZED, "invalid_client", "Certificado de cliente (mTLS) ausente")
        if (assertionType != "urn:ietf:params:oauth:client-assertion-type:jwt-bearer" || assertion.isNullOrBlank()) {
            throw invalidClient("client_assertion ausente: autenticação deve ser private_key_jwt")
        }
        val unverified =
            runCatching {
                com.nimbusds.jwt.SignedJWT
                    .parse(assertion)
            }.getOrElse { throw invalidClient("JWT malformado") }
        val clientId = unverified.jwtClaimsSet.issuer ?: throw invalidClient("iss ausente")
        val client = registry.find(clientId) ?: throw invalidClient("Cliente $clientId desconhecido")
        val certificateCnpj = CertificateBinding.cnpj(certificate)
        if (certificateCnpj != client.cnpj) {
            throw OfbException(
                HttpStatus.UNAUTHORIZED,
                "invalid_client",
                "Certificado de outro CNPJ ($certificateCnpj) não pode autenticar $clientId",
            )
        }
        val claims = process(client, assertion)
        if (claims.subject != clientId) throw invalidClient("sub deve ser igual ao client_id")
        if (audience !in claims.audience) throw invalidClient("aud inválido")
        val jti = claims.jwtid ?: throw invalidClient("jti ausente")
        if (usedJtis.putIfAbsent(jti, Instant.now()) != null) throw invalidClient("jti reutilizado")
        cleanup()
        return client
    }

    fun verifyRequestObject(
        client: RegisteredClient,
        requestObject: String,
        issuer: String,
    ): JWTClaimsSet {
        val claims = process(client, requestObject)
        if (issuer !in claims.audience) throw invalidRequest("aud do request object deve ser o issuer")
        if (claims.getStringClaim("client_id") != client.clientId) throw invalidRequest("client_id divergente")
        return claims
    }

    private fun process(
        client: RegisteredClient,
        jwt: String,
    ): JWTClaimsSet {
        val processor =
            DefaultJWTProcessor<SecurityContext>().apply {
                jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.PS256, client.keys)
            }
        val claims = runCatching { processor.process(jwt, null) }.getOrElse { throw invalidClient("Assinatura inválida: ${it.message}") }
        val exp = claims.expirationTime ?: throw invalidClient("exp ausente")
        if (exp.before(Date())) throw invalidClient("JWT expirado")
        return claims
    }

    private fun cleanup() {
        val limit = Instant.now().minusSeconds(600)
        usedJtis.entries.removeIf { it.value.isBefore(limit) }
    }
}

fun invalidClient(detail: String) = OfbException(HttpStatus.UNAUTHORIZED, "invalid_client", detail)

fun invalidRequest(detail: String) = OfbException(HttpStatus.BAD_REQUEST, "invalid_request", detail)

fun invalidGrant(detail: String) = OfbException(HttpStatus.BAD_REQUEST, "invalid_grant", detail)

/**
 * Toda requisição recusada por segurança vira métrica (`mock_fapi_rejections_total{bank,reason}`)
 * e log. No Grafana isso aparece como "ataques bloqueados": token roubado, certificado errado, PKCE inválido.
 */
@Component
class SecurityRejections(
    private val registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun record(
        bankId: String,
        reason: String,
        detail: String?,
    ) {
        registry.counter("mock.fapi.rejections", "bank", bankId, "reason", reason).increment()
        log.warn("Requisição recusada por segurança: reason={} detail={}", reason, detail)
    }
}
