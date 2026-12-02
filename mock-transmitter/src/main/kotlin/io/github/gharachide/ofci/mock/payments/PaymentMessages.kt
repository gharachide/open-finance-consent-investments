package io.github.gharachide.ofci.mock.payments

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import io.github.gharachide.ofci.mock.auth.RegisteredClient
import io.github.gharachide.ofci.mock.auth.SecurityRejections
import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.web.OfbException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Mensagens assinadas da API de pagamentos (`Content-Type: application/jwt`).
 *
 * Requisição: JWS PS256 assinado pela iniciadora, com `aud` = URL chamada, `iss` = client_id,
 * `iat` recente e `jti` único. Resposta: JWS assinado pelo banco, com `aud` = client_id.
 * Um payload alterado no caminho (ou assinado com outra chave) é recusado: o mTLS protege o
 * transporte, a assinatura protege a mensagem e dá não-repúdio.
 */
@Component
class PaymentMessages(
    private val tokens: Tokens,
    private val banks: Banks,
    private val rejections: SecurityRejections,
    private val mapper: ObjectMapper,
) {
    private val usedJtis = ConcurrentHashMap<String, Instant>()

    fun verify(
        bankId: String,
        client: RegisteredClient,
        jws: String,
        expectedAudience: String,
    ): Map<String, Any?> {
        val claims =
            try {
                DefaultJWTProcessor<SecurityContext>()
                    .apply { jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.PS256, client.keys) }
                    .process(jws, null)
            } catch (e: Exception) {
                reject(bankId, "invalid_payload_signature", "Assinatura do payload inválida: ${e.message}")
            }
        if (expectedAudience !in claims.audience) reject(bankId, "invalid_payload_claims", "aud deve ser a URL chamada ($expectedAudience)")
        if (claims.issuer != client.clientId) reject(bankId, "invalid_payload_claims", "iss deve identificar a iniciadora")
        val iat = claims.issueTime?.toInstant() ?: reject(bankId, "invalid_payload_claims", "iat ausente")
        if (Duration.between(iat, Instant.now()).abs() >
            MAX_SKEW
        ) {
            reject(bankId, "invalid_payload_claims", "iat fora da janela de 5 minutos")
        }
        val jti = claims.jwtid ?: reject(bankId, "invalid_payload_claims", "jti ausente")
        if (usedJtis.putIfAbsent("${client.clientId}:$jti", Instant.now()) != null) reject(bankId, "payload_replay", "jti já utilizado")
        usedJtis.entries.removeIf { it.value.isBefore(Instant.now().minus(MAX_SKEW.multipliedBy(2))) }
        @Suppress("UNCHECKED_CAST")
        return claims.getJSONObjectClaim("data") as? Map<String, Any?>
            ?: throw OfbException(HttpStatus.UNPROCESSABLE_ENTITY, "PARAMETRO_NAO_INFORMADO", "data ausente")
    }

    /** Hash estável do conteúdo assinado, para comparar pedidos com a mesma chave de idempotência. */
    fun fingerprint(data: Map<String, Any?>): String =
        Base64.getEncoder().encodeToString(
            MessageDigest
                .getInstance(
                    "SHA-256",
                ).digest(
                    mapper
                        .writer()
                        .with(
                            com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,
                        ).writeValueAsBytes(data),
                ),
        )

    fun signed(
        bankId: String,
        clientId: String,
        status: HttpStatus,
        body: Any,
    ): ResponseEntity<String> {
        @Suppress("UNCHECKED_CAST")
        val map = mapper.convertValue(body, Map::class.java) as Map<String, Any?>
        val claims =
            JWTClaimsSet
                .Builder()
                .audience(clientId)
                .issuer(banks.get(bankId).cnpj)
                .issueTime(Date())
                .jwtID(UUID.randomUUID().toString())
                .apply { map.forEach { (k, v) -> claim(k, v) } }
                .build()
        return ResponseEntity.status(status).contentType(APPLICATION_JWT).body(tokens.signPayload(bankId, claims))
    }

    private fun reject(
        bankId: String,
        reason: String,
        detail: String,
    ): Nothing {
        rejections.record(bankId, reason, detail)
        throw OfbException(HttpStatus.BAD_REQUEST, "BAD_SIGNATURE", detail)
    }

    companion object {
        val APPLICATION_JWT: MediaType = MediaType.parseMediaType("application/jwt")
        val MAX_SKEW: Duration = Duration.ofMinutes(5)
    }
}
