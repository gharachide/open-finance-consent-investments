package io.github.gharachide.ofci.mock

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.github.gharachide.ofci.mock.auth.ClientRegistry
import io.github.gharachide.ofci.mock.auth.RegisteredClient
import io.github.gharachide.ofci.pki.CertificateBinding
import io.github.gharachide.ofci.pki.DevPki
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.web.util.UriComponentsBuilder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID

/**
 * Fluxo FAPI-BR completo contra a transmissora simulada. O MockMvc não faz handshake TLS, então
 * o certificado de cliente é injetado no atributo padrão do Servlet, exatamente onde o Tomcat
 * o coloca após um handshake mTLS de verdade (o teste ponta a ponta da API cobre o TLS real).
 */
@SpringBootTest(properties = ["spring.config.name=mock-transmitter", "server.ssl.enabled=false", "mock.front-channel-port=0"])
@AutoConfigureMockMvc
class AuthorizationFlowTest {
    @TestConfiguration
    class Keys {
        @Bean
        @Primary
        fun testClients() =
            ClientRegistry { id ->
                if (id ==
                    CLIENT
                ) {
                    RegisteredClient(CLIENT, listOf(REDIRECT), ImmutableJWKSet(JWKSet(KEY.toPublicJWK())), DevPki.OFCI_CNPJ)
                } else {
                    null
                }
            }
    }

    @Autowired lateinit var mvc: MockMvc

    @Autowired lateinit var mapper: ObjectMapper

    @Autowired lateinit var meters: MeterRegistry

    private val issuer = "http://localhost:8081/$BANK"
    private val cpf = "52998224725"

    @Test
    fun `jornada completa com mTLS - token vinculado ao certificado abre os dados`() {
        val journey = authorise(listOf("ACCOUNTS_READ", "RESOURCES_READ"))

        // O access token é um JWT com cnf.x5t#S256 = thumbprint do certificado do OFCI (RFC 8705)
        val cnf = SignedJWT.parse(journey.accessToken).jwtClaimsSet.getJSONObjectClaim("cnf")
        cnf["x5t#S256"] shouldBe CertificateBinding.thumbprint(OFCI_CERT)

        val accounts = json(mvc.get("/$BANK/open-banking/accounts/v2/accounts") { bearer(journey.accessToken) })
        accounts["data"][0]["compeCode"].asText() shouldBe "901"
    }

    @Test
    fun `token roubado nao funciona com outro certificado nem sem certificado`() {
        val journey = authorise(listOf("ACCOUNTS_READ", "RESOURCES_READ"))
        val before = rejections("token_cnf_mismatch")

        mvc
            .get("/$BANK/open-banking/accounts/v2/accounts") { bearer(journey.accessToken, INTRUDER_CERT) }
            .andExpect { status { isUnauthorized() } }
            .andReturn()
            .response.contentAsString shouldContain "RFC 8705"
        mvc
            .get("/$BANK/open-banking/accounts/v2/accounts") { bearer(journey.accessToken, certificate = null) }
            .andExpect { status { isUnauthorized() } }

        rejections("token_cnf_mismatch") shouldBe before + 1
    }

    @Test
    fun `certificado de outro CNPJ nao autentica o cliente, mesmo com client_assertion valido`() {
        mvc
            .post("/$BANK/auth/token") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                form(mapOf("grant_type" to "client_credentials", "scope" to "consents"), INTRUDER_CERT)
            }.andExpect {
                status { isUnauthorized() }
                jsonPath("$.error") { value("invalid_client") }
            }
    }

    @Test
    fun `sem certificado nao ha token`() {
        mvc
            .post("/$BANK/auth/token") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                form(mapOf("grant_type" to "client_credentials", "scope" to "consents"), certificate = null)
            }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `recusa client_assertion assinado por outra chave`() {
        val intruderKey = RSAKeyGenerator(2048).keyID("intruder").generate()
        mvc
            .post("/$BANK/auth/token") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                with { it.apply { setAttribute(CERT_ATTRIBUTE, arrayOf(OFCI_CERT)) } }
                param("grant_type", "client_credentials")
                param("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                param("client_assertion", assertion(intruderKey))
            }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `recusa code_verifier que nao confere com o code_challenge (PKCE)`() {
        val consentId = createConsent(clientCredentials(), listOf("ACCOUNTS_READ", "RESOURCES_READ"))["consentId"].asText()
        val code = approve(par(consentId, "a".repeat(50), "st", "n"))
        mvc
            .post("/$BANK/auth/token") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                form(
                    mapOf(
                        "grant_type" to "authorization_code",
                        "code" to code,
                        "redirect_uri" to REDIRECT,
                        "code_verifier" to "b".repeat(50),
                    ),
                )
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.error") { value("invalid_grant") }
            }
    }

    @Test
    fun `usuario recusando gera REJECTED com CUSTOMER_MANUALLY_REJECTED`() {
        val clientToken = clientCredentials()
        val consentId = createConsent(clientToken, listOf("ACCOUNTS_READ", "RESOURCES_READ"))["consentId"].asText()
        val location = decide(par(consentId, "c".repeat(50), "st", "n"), "reject")
        location shouldContain "error=access_denied"

        val consent = json(mvc.get("/$BANK/open-banking/consents/v3/consents/$consentId") { bearer(clientToken) })
        consent["data"]["status"].asText() shouldBe "REJECTED"
        consent["data"]["rejection"]["reason"]["code"].asText() shouldBe "CUSTOMER_MANUALLY_REJECTED"
    }

    @Test
    fun `renovacao exige headers do usuario presente e registra a extensao`() {
        val journey = authorise(listOf("ACCOUNTS_READ", "RESOURCES_READ"))
        val newDate = Instant.now().plusSeconds(200 * 86_400).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val body = """{"data":{"expirationDateTime":"$newDate","loggedUser":{"document":{"identification":"$cpf","rel":"CPF"}}}}"""

        mvc
            .post("/$BANK/open-banking/consents/v3/consents/${journey.consentId}/extends") {
                bearer(journey.accessToken)
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andExpect { status { isBadRequest() } }

        val extended =
            json(
                mvc.post("/$BANK/open-banking/consents/v3/consents/${journey.consentId}/extends") {
                    bearer(journey.accessToken)
                    header("x-fapi-customer-ip-address", "203.0.113.10")
                    header("x-customer-user-agent", "OfciApp/1.0")
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                },
            )
        extended["data"]["expirationDateTime"].asText() shouldBe newDate.toString()

        val extensions =
            json(mvc.get("/$BANK/open-banking/consents/v3/consents/${journey.consentId}/extensions") { bearer(clientCredentials()) })
        extensions["data"][0]["xFapiCustomerIpAddress"].asText() shouldBe "203.0.113.10"
    }

    @Test
    fun `revogacao no app do banco encerra o consentimento e derruba o token`() {
        val journey = authorise(listOf("ACCOUNTS_READ", "RESOURCES_READ"))
        mvc.post("/admin/$BANK/consents/revoke") { param("consentId", journey.consentId) }.andExpect { status { isOk() } }

        val consent = json(mvc.get("/$BANK/open-banking/consents/v3/consents/${journey.consentId}") { bearer(clientCredentials()) })
        consent["data"]["rejection"]["reason"]["code"].asText() shouldBe "CUSTOMER_MANUALLY_REVOKED"
        mvc.get("/$BANK/open-banking/accounts/v2/accounts") { bearer(journey.accessToken) }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `revogacao pelo cliente via DELETE`() {
        val journey = authorise(listOf("ACCOUNTS_READ", "RESOURCES_READ"))
        val clientToken = clientCredentials()
        mvc
            .delete(
                "/$BANK/open-banking/consents/v3/consents/${journey.consentId}",
            ) { bearer(clientToken) }
            .andExpect { status { isNoContent() } }
        mvc
            .delete("/$BANK/open-banking/consents/v3/consents/${journey.consentId}") {
                bearer(clientToken)
            }.andExpect { status { isUnprocessableEntity() } }
    }

    // ---------- helpers ----------

    data class Journey(
        val consentId: String,
        val accessToken: String,
    )

    private fun authorise(permissions: List<String>): Journey {
        val consent = createConsent(clientCredentials(), permissions)
        consent["status"].asText() shouldBe "AWAITING_AUTHORISATION"
        val consentId = consent["consentId"].asText()
        val verifier = "v".repeat(20) + UUID.randomUUID().toString().replace("-", "")
        val requestUri = par(consentId, verifier, "st-1", "n-1")

        mvc
            .get("/$BANK/auth/authorize") {
                param("client_id", CLIENT)
                param("request_uri", requestUri)
            }.andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString shouldContain "Autorizar"

        val code = approve(requestUri)
        val tokens =
            token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to REDIRECT,
                    "code_verifier" to verifier,
                ),
            )
        SignedJWT.parse(tokens["id_token"].asText()).jwtClaimsSet.getStringClaim("nonce") shouldBe "n-1"
        return Journey(consentId, tokens["access_token"].asText())
    }

    private fun approve(requestUri: String): String {
        val location = decide(requestUri, "approve")
        location shouldStartWith REDIRECT
        return UriComponentsBuilder
            .fromUriString(location)
            .build()
            .queryParams
            .getFirst("code")!!
    }

    private fun decide(
        requestUri: String,
        decision: String,
    ): String =
        mvc
            .post("/$BANK/auth/authorize/decision") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                param("client_id", CLIENT)
                param("request_uri", requestUri)
                param("decision", decision)
            }.andExpect { status { isFound() } }
            .andReturn()
            .response
            .getHeader("Location")!!

    private fun clientCredentials(): String =
        token(mapOf("grant_type" to "client_credentials", "scope" to "consents"))["access_token"].asText()

    private fun createConsent(
        token: String,
        permissions: List<String>,
    ): JsonNode {
        val body =
            mapOf(
                "data" to
                    mapOf(
                        "loggedUser" to mapOf("document" to mapOf("identification" to cpf, "rel" to "CPF")),
                        "permissions" to permissions,
                        "expirationDateTime" to Instant.now().plusSeconds(86_400).toString(),
                    ),
            )
        return json(
            mvc.post("/$BANK/open-banking/consents/v3/consents") {
                bearer(token)
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(body)
            },
        )["data"]
    }

    private fun par(
        consentId: String,
        verifier: String,
        state: String,
        nonce: String,
    ): String {
        val challenge =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            )
        val request =
            sign(
                KEY,
                JWTClaimsSet
                    .Builder()
                    .issuer(CLIENT)
                    .audience(issuer)
                    .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                    .claim("client_id", CLIENT)
                    .claim("response_type", "code")
                    .claim("redirect_uri", REDIRECT)
                    .claim("scope", "openid consent:$consentId")
                    .claim("state", state)
                    .claim("nonce", nonce)
                    .claim("code_challenge", challenge)
                    .claim("code_challenge_method", "S256")
                    .build(),
            )
        return json(
            mvc.post("/$BANK/auth/par") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                form(mapOf("request" to request))
            },
        )["request_uri"].asText()
    }

    private fun token(params: Map<String, String>): JsonNode =
        json(
            mvc.post("/$BANK/auth/token") {
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                form(params)
            },
        )

    private fun MockHttpServletRequestDsl.form(
        params: Map<String, String>,
        certificate: X509Certificate? = OFCI_CERT,
    ) {
        certificate?.let { cert -> with { it.apply { setAttribute(CERT_ATTRIBUTE, arrayOf(cert)) } } }
        params.forEach { (k, v) -> param(k, v) }
        param("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
        param("client_assertion", assertion(KEY))
    }

    private fun MockHttpServletRequestDsl.bearer(
        token: String,
        certificate: X509Certificate? = OFCI_CERT,
    ) {
        header("Authorization", "Bearer $token")
        certificate?.let { cert -> with { it.apply { setAttribute(CERT_ATTRIBUTE, arrayOf(cert)) } } }
    }

    private fun assertion(key: RSAKey): String =
        sign(
            key,
            JWTClaimsSet
                .Builder()
                .issuer(CLIENT)
                .subject(CLIENT)
                .audience(issuer)
                .jwtID(UUID.randomUUID().toString())
                .expirationTime(Date.from(Instant.now().plusSeconds(60)))
                .build(),
        )

    private fun sign(
        key: RSAKey,
        claims: JWTClaimsSet,
    ) = SignedJWT(JWSHeader.Builder(JWSAlgorithm.PS256).keyID(key.keyID).build(), claims).apply { sign(RSASSASigner(key)) }.serialize()

    private fun json(result: ResultActionsDsl): JsonNode {
        val response = result.andReturn().response
        check(response.status in 200..299) { "HTTP ${response.status}: ${response.contentAsString}" }
        return mapper.readTree(response.contentAsString)
    }

    private fun rejections(reason: String) =
        meters
            .find("mock.fapi.rejections")
            .tag("reason", reason)
            .counter()
            ?.count()
            ?.toInt() ?: 0

    companion object {
        const val BANK = "banco-a"
        const val CLIENT = "ofci"
        const val REDIRECT = "http://localhost:8080/api/v1/consents/callback"
        const val CERT_ATTRIBUTE = "jakarta.servlet.request.X509Certificate"
        val KEY: RSAKey = RSAKeyGenerator(2048).keyID("ofci-test").generate()

        private val pki = DevPki.generate(Files.createTempDirectory("ofci-pki"))

        private fun load(path: java.nio.file.Path) =
            Files.newInputStream(path).use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }

        val OFCI_CERT: X509Certificate = load(pki.clientCert)
        val INTRUDER_CERT: X509Certificate = load(pki.intruderCert)

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("PKI_DIR") { pki.dir.toString() }
        }
    }
}
