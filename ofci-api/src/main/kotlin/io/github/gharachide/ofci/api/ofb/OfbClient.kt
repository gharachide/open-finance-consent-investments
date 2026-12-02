package io.github.gharachide.ofci.api.ofb

import com.fasterxml.jackson.annotation.JsonProperty
import io.github.gharachide.ofci.api.config.OfciProperties
import io.github.gharachide.ofci.api.observability.observeSuspending
import io.github.gharachide.ofci.api.security.ClientJwtFactory
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.micrometer.observation.ObservationRegistry
import io.netty.channel.ChannelOption
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientSsl
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.awaitBody
import reactor.netty.http.client.HttpClient
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Falha ao falar com uma transmissora. */
class TransmitterException(
    val institutionId: InstitutionId,
    val status: Int?,
    val errorCode: String?,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class OidcDiscovery(
    val issuer: String,
    @JsonProperty("authorization_endpoint") val authorizationEndpoint: String,
    @JsonProperty("pushed_authorization_request_endpoint") val parEndpoint: String,
    @JsonProperty("token_endpoint") val tokenEndpoint: String,
    @JsonProperty("jwks_uri") val jwksUri: String,
    @JsonProperty("mtls_endpoint_aliases") val mtlsAliases: Map<String, String> = emptyMap(),
    @JsonProperty("tls_client_certificate_bound_access_tokens") val certificateBoundTokens: Boolean = false,
) {
    /** RFC 8705: quando há alias mTLS, ele tem precedência para o cliente que usa certificado. */
    val mtlsTokenEndpoint: String get() = mtlsAliases["token_endpoint"] ?: tokenEndpoint
    val mtlsParEndpoint: String get() = mtlsAliases["pushed_authorization_request_endpoint"] ?: parEndpoint
}

data class TokenResponse(
    @JsonProperty("access_token") val accessToken: String,
    @JsonProperty("token_type") val tokenType: String,
    @JsonProperty("expires_in") val expiresIn: Long,
    val scope: String? = null,
    @JsonProperty("refresh_token") val refreshToken: String? = null,
    @JsonProperty("id_token") val idToken: String? = null,
)

/**
 * Cliente HTTP das transmissoras. Duas instâncias de WebClient:
 * - `mtls`: back-channel com o certificado de cliente do OFCI (SSL bundle `ofci-client`),
 *   para PAR, token e APIs. Sem certificado, a transmissora nem completa o handshake;
 * - `public`: descoberta OIDC e JWKS, que são públicos.
 *
 * Toda chamada gera uma Observation (métrica `ofci.transmitter.calls` + span) e leva o header
 * `x-fapi-interaction-id`, conferido na resposta.
 */
@Component
class OfbClient(
    webClientBuilder: WebClient.Builder,
    ssl: WebClientSsl,
    private val properties: OfciProperties,
    private val jwtFactory: ClientJwtFactory,
    private val observations: ObservationRegistry,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun connector() =
        ReactorClientHttpConnector(
            HttpClient
                .create()
                .option(
                    ChannelOption.CONNECT_TIMEOUT_MILLIS,
                    properties.transmitter.connectTimeout
                        .toMillis()
                        .toInt(),
                ).responseTimeout(properties.transmitter.readTimeout),
        )

    val mtls: WebClient =
        webClientBuilder
            .clone()
            .clientConnector(connector())
            .apply(ssl.fromBundle(CLIENT_BUNDLE))
            .build()

    private val public: WebClient = webClientBuilder.clone().clientConnector(connector()).build()

    private val discoveries = ConcurrentHashMap<InstitutionId, OidcDiscovery>()
    private val clientTokens = ConcurrentHashMap<Pair<InstitutionId, String>, Pair<String, Instant>>()
    private val clientTokenLocks = ConcurrentHashMap<Pair<InstitutionId, String>, Mutex>()

    suspend fun <T> call(
        institution: Institution,
        api: String,
        block: suspend () -> T,
    ): T =
        observations.observeSuspending(
            name = "ofci.transmitter.calls",
            contextualName = "ofb $api",
            lowCardinality = mapOf("institution" to institution.id.value, "api" to api),
            outcome = ::outcomeOf,
        ) {
            try {
                block()
            } catch (e: WebClientResponseException) {
                val code = errorCode(e.responseBodyAsString)
                throw TransmitterException(
                    institution.id,
                    e.statusCode.value(),
                    code,
                    "HTTP ${e.statusCode.value()} em $api: ${e.responseBodyAsString.take(300)}",
                    e,
                )
            } catch (e: WebClientRequestException) {
                throw TransmitterException(institution.id, null, "network_error", "Falha de rede/TLS em $api: ${e.message}", e)
            }
        }

    suspend fun discovery(institution: Institution): OidcDiscovery =
        discoveries[institution.id] ?: call(institution, "discovery") {
            public
                .get()
                .uri("${institution.issuer}/.well-known/openid-configuration")
                .retrieve()
                .awaitBody<OidcDiscovery>()
        }.also { discoveries[institution.id] = it }

    /** Token de client_credentials por escopo (`consents`, `recurring-payments`), reaproveitado até perto de expirar. */
    suspend fun clientCredentialsToken(
        institution: Institution,
        scope: String = "consents",
    ): String {
        val key = institution.id to scope
        val lock = clientTokenLocks.computeIfAbsent(key) { Mutex() }
        return lock.withLock {
            clientTokens[key]?.takeIf { it.second.isAfter(clock.instant().plusSeconds(30)) }?.first
                ?: requestToken(institution, "client_credentials", mapOf("scope" to scope))
                    .also { clientTokens[key] = it.accessToken to clock.instant().plusSeconds(it.expiresIn) }
                    .accessToken
        }
    }

    /**
     * Executa [block] com o token de aplicação. Se a transmissora não reconhece mais o token (401: ela
     * reiniciou, revogou ou expirou antes do previsto), descarta o do cache, pede outro e tenta uma única vez.
     */
    suspend fun <T> withClientToken(
        institution: Institution,
        scope: String = "consents",
        block: suspend (String) -> T,
    ): T {
        val token = clientCredentialsToken(institution, scope)
        return try {
            block(token)
        } catch (e: TransmitterException) {
            if (e.status != 401) throw e
            log.info("Token de aplicação recusado por {} ({}); pedindo outro", institution.id.value, scope)
            clientTokens.computeIfPresent(institution.id to scope) { _, cached -> cached.takeIf { it.first != token } }
            block(clientCredentialsToken(institution, scope))
        }
    }

    /**
     * Chamada da API de pagamentos: corpo e resposta são JWS (`application/jwt`). Devolve o JWS
     * da resposta, ainda não verificado; quem chama confere a assinatura do banco.
     */
    suspend fun exchangeSigned(
        institution: Institution,
        api: String,
        method: org.springframework.http.HttpMethod,
        url: String,
        accessToken: String,
        signedBody: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String =
        call(institution, api) {
            val interactionId = UUID.randomUUID().toString()
            val spec =
                mtls
                    .method(method)
                    .uri(url)
                    .headers {
                        it.setBearerAuth(accessToken)
                        it.set(FAPI_INTERACTION_ID, interactionId)
                        extraHeaders.forEach { (k, v) -> it.set(k, v) }
                    }.accept(APPLICATION_JWT)
            val request = if (signedBody != null) spec.contentType(APPLICATION_JWT).bodyValue(signedBody) else spec
            val entity = request.retrieve().toEntity(String::class.java).awaitSingle()
            checkInteractionId(institution, interactionId, entity.headers.getFirst(FAPI_INTERACTION_ID))
            entity.body ?: ""
        }

    /** Token endpoint via mTLS + `private_key_jwt`. */
    suspend fun requestToken(
        institution: Institution,
        grantType: String,
        params: Map<String, String>,
    ): TokenResponse {
        val discovery = discovery(institution)
        val form =
            LinkedMultiValueMap<String, String>().apply {
                add("grant_type", grantType)
                params.forEach { (k, v) -> add(k, v) }
                add("client_id", properties.clientId)
                add("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                add("client_assertion", jwtFactory.clientAssertion(discovery.issuer))
            }
        return call(institution, "token:$grantType") {
            mtls
                .post()
                .uri(discovery.mtlsTokenEndpoint)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .awaitBody<TokenResponse>()
        }
    }

    /** Requisição autenticada a uma API do Open Finance (mTLS + token vinculado + headers FAPI). */
    final suspend inline fun <reified T : Any> exchange(
        institution: Institution,
        api: String,
        method: org.springframework.http.HttpMethod,
        url: String,
        accessToken: String,
        body: Any? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): T? =
        call(institution, api) {
            val interactionId = UUID.randomUUID().toString()
            val spec =
                mtls
                    .method(method)
                    .uri(url)
                    .headers {
                        it.setBearerAuth(accessToken)
                        it.set(FAPI_INTERACTION_ID, interactionId)
                        extraHeaders.forEach { (k, v) -> it.set(k, v) }
                    }.accept(MediaType.APPLICATION_JSON)
            val request = if (body != null) spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body) else spec
            val entity = request.retrieve().toEntity(object : ParameterizedTypeReference<T>() {}).awaitSingle()
            checkInteractionId(institution, interactionId, entity.headers.getFirst(FAPI_INTERACTION_ID))
            entity.body
        }

    fun checkInteractionId(
        institution: Institution,
        sent: String,
        received: String?,
    ) {
        // O FAPI-BR exige que a transmissora devolva o mesmo x-fapi-interaction-id enviado.
        if (received !=
            sent
        ) {
            log.warn("Transmissora {} devolveu x-fapi-interaction-id divergente ({} != {})", institution.id, received, sent)
        }
    }

    suspend fun postForm(
        institution: Institution,
        api: String,
        url: String,
        form: LinkedMultiValueMap<String, String>,
    ): Map<String, Any> =
        call(institution, api) {
            mtls
                .post()
                .uri(url)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .awaitBody<Map<String, Any>>()
        }

    /** Código de erro do corpo, em JSON (OAuth ou envelope OFB) ou em JWS (API de pagamentos). */
    private fun errorCode(raw: String): String? {
        val json =
            if (raw.trimStart().startsWith("{")) {
                raw
            } else {
                raw.split(".").getOrNull(1)?.let {
                    runCatching {
                        String(
                            java.util.Base64
                                .getUrlDecoder()
                                .decode(it),
                        )
                    }.getOrNull()
                }
            } ?: return null
        val body = runCatching { mapper.readValue(json, Map::class.java) }.getOrNull() ?: return null
        return (body["error"] as? String) ?: ((body["errors"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("code") as? String
    }

    private val mapper =
        com.fasterxml.jackson.databind
            .ObjectMapper()

    private fun outcomeOf(result: Result<*>): String {
        val error = result.exceptionOrNull() ?: return "success"
        val status = (error as? TransmitterException)?.status
        return when {
            status == null -> "network_error"
            status >= 500 -> "server_error"
            else -> "client_error"
        }
    }

    companion object {
        const val FAPI_INTERACTION_ID = "x-fapi-interaction-id"
        const val CLIENT_BUNDLE = "ofci-client"
        val APPLICATION_JWT: MediaType = MediaType.parseMediaType("application/jwt")
    }
}
