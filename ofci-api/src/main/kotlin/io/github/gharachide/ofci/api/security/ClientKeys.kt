package io.github.gharachide.ofci.api.security

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.github.gharachide.ofci.api.config.OfciProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.Date
import java.util.UUID

/**
 * Chave de assinatura do OFCI. A pública é publicada em `/.well-known/jwks.json`, que é o
 * `jwks_uri` registrado no Diretório; as transmissoras validam nossas assinaturas por ela.
 */
@Component
class ClientKeys(
    properties: OfciProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val signingKey: RSAKey =
        properties.security.signingKeyPath
            ?.takeIf { it.isNotBlank() }
            ?.let { path ->
                val jwk = JWK.parseFromPEMEncodedObjects(Files.readString(Path.of(path))).toRSAKey()
                RSAKey
                    .Builder(jwk)
                    .keyUse(KeyUse.SIGNATURE)
                    .keyIDFromThumbprint()
                    .build()
            } ?: RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).keyID("ofci-${UUID.randomUUID()}").generate().also {
            log.warn("Nenhuma chave configurada em ofci.security.signing-key-path: usando chave efêmera (apenas para desenvolvimento)")
        }

    fun publicJwks(): Map<String, Any> = mapOf("keys" to listOf(signingKey.toPublicJWK().toJSONObject()))
}

@RestController
class JwksController(
    private val keys: ClientKeys,
) {
    @GetMapping("/.well-known/jwks.json")
    fun jwks() = keys.publicJwks()
}

/** Monta os JWTs que o FAPI-BR exige do cliente, sempre assinados com PS256. */
@Component
class ClientJwtFactory(
    private val keys: ClientKeys,
    private val properties: OfciProperties,
    private val clock: Clock,
) {
    /** `client_assertion` para autenticação `private_key_jwt` (RFC 7523). */
    fun clientAssertion(audience: String): String =
        sign(
            JWTClaimsSet
                .Builder()
                .issuer(properties.clientId)
                .subject(properties.clientId)
                .audience(audience)
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plus(Duration.ofMinutes(1)))),
        )

    /** Request object enviado no PAR, com os parâmetros da autorização protegidos por assinatura. */
    fun requestObject(
        audience: String,
        claims: Map<String, String>,
    ): String =
        sign(
            JWTClaimsSet
                .Builder()
                .issuer(properties.clientId)
                .audience(audience)
                .jwtID(UUID.randomUUID().toString())
                .notBeforeTime(Date.from(clock.instant()))
                .issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plus(Duration.ofMinutes(5))))
                .claim("client_id", properties.clientId)
                .apply { claims.forEach { (k, v) -> claim(k, v) } },
        )

    /**
     * Mensagem assinada da API de pagamentos: `aud` = URL chamada, `iss` = iniciadora, `iat` e
     * `jti` frescos, e o conteúdo em `data`. A detentora recusa o pagamento se um byte mudar.
     */
    fun signedMessage(
        audience: String,
        data: Map<String, Any?>,
    ): String =
        sign(
            JWTClaimsSet
                .Builder()
                .issuer(properties.clientId)
                .audience(audience)
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(clock.instant()))
                .claim("data", data),
        )

    private fun sign(builder: JWTClaimsSet.Builder): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.PS256)
                .keyID(keys.signingKey.keyID)
                .type(JOSEObjectType.JWT)
                .build()
        return SignedJWT(header, builder.build()).apply { sign(RSASSASigner(keys.signingKey)) }.serialize()
    }
}
