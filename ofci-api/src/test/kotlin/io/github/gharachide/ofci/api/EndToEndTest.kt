package io.github.gharachide.ofci.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.gharachide.ofci.api.web.USER_HEADER
import io.github.gharachide.ofci.core.application.port.TokenVault
import io.github.gharachide.ofci.core.application.usecase.SyncConsents
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Teste ponta a ponta com mTLS de verdade: OFCI + transmissora simulada (HTTPS com certificado
 * de cliente obrigatório) + PostgreSQL real (embedded-postgres), no mesmo processo e sem Docker.
 *
 * Cada teste prova uma transição da máquina de estados do consentimento, ou um ataque que o
 * vínculo token ↔ certificado (RFC 8705) bloqueia.
 */
class EndToEndTest : EndToEndBase() {
    @Autowired lateinit var syncConsents: SyncConsents

    @Autowired lateinit var vault: TokenVault

    @Autowired lateinit var jdbc: JdbcClient

    private val mapper = ObjectMapper().findAndRegisterModules()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val api = API

    @Test
    fun `descobre as instituicoes no Diretorio`() {
        getJson("$api/api/v1/institutions").map { it["id"].asText() } shouldContainExactlyInAnyOrder listOf("banco-a", "banco-b")
    }

    @Test
    fun `autoriza - AWAITING_AUTHORISATION para AUTHORISED com token vinculado ao certificado do OFCI`() {
        val user = newUser()
        val consentId = connect("banco-a", "approve", user) { it shouldContain "Consentimento autorizado" }

        val consent = getJson("$api/api/v1/consents/$consentId", user)
        consent["status"].asText() shouldBe "AUTHORISED"
        consent["lastEvent"].asText() shouldBe "AUTHORISED"
        events(consentId, user) shouldContainExactly listOf("REQUESTED", "AUTHORISED")

        // O access token é um JWT com cnf.x5t#S256 = thumbprint do certificado de cliente do OFCI
        val token = vault.find(ConsentId.parse(consentId))!!.accessToken
        val cnf =
            mapper
                .readTree(
                    java.util.Base64
                        .getUrlDecoder()
                        .decode(token.split(".")[1]),
                )["cnf"]["x5t#S256"]
                .asText()
        cnf shouldBe
            io.github.gharachide.ofci.pki.CertificateBinding
                .thumbprint(pem(pki.clientCert))

        // Prova de uso: lê as contas pela Accounts API, via mTLS
        val accounts = getJson("$api/api/v1/consents/$consentId/accounts", user)
        accounts.size() shouldBeGreaterThanOrEqual 1
        accounts[0]["brandName"].asText() shouldBe "Banco A"
    }

    @Test
    fun `usuario recusa na tela do banco - REJECTED por CUSTOMER_MANUALLY_REJECTED`() {
        val user = newUser()
        val consentId = connect("banco-b", "reject", user) { it shouldContain "não autorizado" }

        val consent = getJson("$api/api/v1/consents/$consentId", user)
        consent["status"].asText() shouldBe "REJECTED"
        consent["rejection"]["reason"].asText() shouldBe "CUSTOMER_MANUALLY_REJECTED"
        consent["rejection"]["rejectedBy"].asText() shouldBe "USER"
        events(consentId, user) shouldContainExactly listOf("REQUESTED", "REJECTED_BY_USER")
        send(get("$api/api/v1/consents/$consentId/accounts", user), expect = 403)
    }

    @Test
    fun `janela de 60 minutos sem autorizacao - REJECTED por CONSENT_EXPIRED`() {
        val user = newUser()
        val created = createConsent("banco-a", user)
        val consentId = created["consent"]["id"].asText()
        // Simula a passagem do tempo: o consentimento foi criado há 61 minutos
        jdbc
            .sql("update consents set created_at = :t where id = :id")
            .param("t", Timestamp.from(Instant.now().minus(Duration.ofMinutes(61))))
            .param("id", UUID.fromString(consentId))
            .update()

        val consent = getJson("$api/api/v1/consents/$consentId", user)
        consent["status"].asText() shouldBe "REJECTED"
        consent["lastEvent"].asText() shouldBe "AUTHORISATION_EXPIRED"
        consent["rejection"]["reason"].asText() shouldBe "CONSENT_EXPIRED"
        consent["rejection"]["rejectedBy"].asText() shouldBe "ASPSP"
    }

    @Test
    fun `renova pelo extends - continua AUTHORISED com nova data e evento EXTENDED`() {
        val user = newUser()
        val consentId = connect("banco-a", "approve", user)
        val before = Instant.parse(getJson("$api/api/v1/consents/$consentId", user)["expiresAt"].asText())
        val newExpiration = before.plus(Duration.ofDays(60)).truncatedTo(ChronoUnit.SECONDS)

        val extended =
            json(
                send(
                    HttpRequest
                        .newBuilder(URI("$api/api/v1/consents/$consentId/extends"))
                        .header(USER_HEADER, user)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"expirationDateTime":"$newExpiration"}""")),
                ),
            )
        extended["status"].asText() shouldBe "AUTHORISED"
        extended["extensions"].asInt() shouldBe 1
        Instant.parse(extended["expiresAt"].asText()) shouldBe newExpiration
        events(consentId, user) shouldContainExactly listOf("REQUESTED", "AUTHORISED", "EXTENDED")
    }

    @Test
    fun `revoga pelo OFCI - REJECTED por CUSTOMER_MANUALLY_REVOKED`() {
        val user = newUser()
        val consentId = connect("banco-b", "approve", user)

        val revoked = json(send(HttpRequest.newBuilder(URI("$api/api/v1/consents/$consentId")).header(USER_HEADER, user).DELETE()))
        revoked["status"].asText() shouldBe "REJECTED"
        revoked["lastEvent"].asText() shouldBe "REVOKED_BY_USER"
        revoked["rejection"]["reason"].asText() shouldBe "CUSTOMER_MANUALLY_REVOKED"
        vault.find(ConsentId.parse(consentId)) shouldBe null
    }

    @Test
    fun `usuario revoga no app do banco - o job de sincronizacao detecta`() {
        val user = newUser()
        val consentId = connect("banco-a", "approve", user)
        revokeInBankApp("banco-a", externalId(consentId))

        val result = runBlocking { syncConsents() }
        result.changed shouldBeGreaterThanOrEqual 1

        val consent = getJson("$api/api/v1/consents/$consentId", user)
        consent["status"].asText() shouldBe "REJECTED"
        consent["lastEvent"].asText() shouldBe "REVOKED_AT_TRANSMITTER"
        consent["rejection"]["reason"].asText() shouldBe "CUSTOMER_MANUALLY_REVOKED"
        consent["rejection"]["rejectedBy"].asText() shouldBe "USER"
    }

    @Test
    fun `usuario revoga no app do banco - a proxima leitura descobre e responde 403`() {
        val user = newUser()
        val consentId = connect("banco-b", "approve", user)
        revokeInBankApp("banco-b", externalId(consentId))

        send(get("$api/api/v1/consents/$consentId/accounts", user), expect = 403)
        getJson("$api/api/v1/consents/$consentId", user)["lastEvent"].asText() shouldBe "REVOKED_AT_TRANSMITTER"
    }

    @Test
    fun `token roubado - outra instituicao com certificado ICP valido recebe 401`() {
        val user = newUser()
        val consentId = connect("banco-a", "approve", user)
        val stolen = vault.find(ConsentId.parse(consentId))!!.accessToken

        // Mesmo token, mas a conexão mTLS usa o certificado de outra empresa (CNPJ diferente)
        val intruder = HttpClient.newBuilder().sslContext(sslContext(pki.intruderCert, pki.intruderKey)).build()
        val response =
            intruder.send(
                HttpRequest
                    .newBuilder(URI("https://localhost:$MTLS_PORT/banco-a/open-banking/accounts/v2/accounts"))
                    .header("Authorization", "Bearer $stolen")
                    .header("x-fapi-interaction-id", UUID.randomUUID().toString())
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        response.statusCode() shouldBe 401
        response.body() shouldContain "RFC 8705"

        // O dono legítimo continua lendo normalmente
        getJson("$api/api/v1/consents/$consentId/accounts", user).shouldNotBeEmpty()
    }

    @Test
    fun `sem certificado de cliente o handshake TLS falha`() {
        val noCert = HttpClient.newBuilder().sslContext(sslContext(null, null)).build()
        shouldThrow<IOException> {
            noCert.send(
                HttpRequest.newBuilder(URI("https://localhost:$MTLS_PORT/banco-a/open-banking/accounts/v2/accounts")).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        }
    }

    @Test
    fun `back-channel bloqueado na porta sem mTLS`() {
        val response = send(HttpRequest.newBuilder(URI("$FRONT/banco-a/open-banking/accounts/v2/accounts")).GET(), expect = 403)
        response.body() shouldContain "mtls_required"
    }

    @Test
    fun `isola os dados de cada usuario`() {
        val owner = newUser()
        val consentId = connect("banco-a", "approve", owner)
        val other = newUser()
        getJson("$api/api/v1/consents", other) shouldHaveSize 0
        send(get("$api/api/v1/consents/$consentId", other), expect = 404)
        send(get("$api/api/v1/consents/$consentId/accounts", other), expect = 404)
    }

    @Test
    fun `metricas do funil e dos ataques bloqueados`() {
        val user = newUser()
        connect("banco-a", "approve", user)
        connect("banco-b", "reject", user)
        // Gera uma rejeição de segurança: token válido usado por outro certificado
        val consentId = connect("banco-a", "approve", user)
        HttpClient
            .newBuilder()
            .sslContext(sslContext(pki.intruderCert, pki.intruderKey))
            .build()
            .send(
                HttpRequest
                    .newBuilder(URI("https://localhost:$MTLS_PORT/banco-a/open-banking/accounts/v2/accounts"))
                    .header("Authorization", "Bearer ${vault.find(ConsentId.parse(consentId))!!.accessToken}")
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            )

        val metrics = send(HttpRequest.newBuilder(URI("$api/actuator/prometheus")).GET()).body()
        metrics shouldContain Regex("""ofci_consent_transitions_total\{[^}]*event="AUTHORISED"""")
        metrics shouldContain
            Regex("""ofci_consent_transitions_total\{[^}]*event="REJECTED_BY_USER"[^}]*reason="CUSTOMER_MANUALLY_REJECTED"""")
        metrics shouldContain Regex("""ofci_consent_time_to_authorise_seconds_count\{[^}]*institution="banco-a"""")
        metrics shouldContain Regex("""ofci_transmitter_calls_seconds_count\{[^}]*institution="banco-a"""")

        val mockMetrics = send(HttpRequest.newBuilder(URI("$FRONT/actuator/prometheus")).GET()).body()
        mockMetrics shouldContain Regex("""mock_fapi_rejections_total\{[^}]*reason="token_cnf_mismatch"""")
    }

    // ---------- jornada do usuário ----------

    private fun createConsent(
        bank: String,
        user: String,
    ): JsonNode =
        json(
            send(
                HttpRequest
                    .newBuilder(URI("$api/api/v1/consents"))
                    .header(USER_HEADER, user)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"institutionId":"$bank","dataGroups":["CONTAS"]}""")),
                expect = 201,
            ),
        )

    /** Cria o consentimento, "abre" a tela do banco, decide e segue o redirect de volta ao OFCI. */
    private fun connect(
        bank: String,
        decision: String,
        user: String,
        checkPage: (String) -> Unit = {},
    ): String {
        val created = createConsent(bank, user)
        val authorizationUrl = created["authorizationUrl"].asText()
        authorizationUrl shouldContain "request_uri="
        send(HttpRequest.newBuilder(URI(authorizationUrl)).GET()).body() shouldContain "Autorizar"

        val decisionResponse =
            send(
                HttpRequest
                    .newBuilder(URI("$FRONT/$bank/auth/authorize/decision"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("${URI(authorizationUrl).rawQuery}&decision=$decision")),
                expect = 302,
            )
        val callback = decisionResponse.headers().firstValue("Location").orElseThrow()
        callback shouldContain "iss="
        checkPage(send(HttpRequest.newBuilder(URI(callback)).GET()).body())
        return created["consent"]["id"].asText()
    }

    private fun revokeInBankApp(
        bank: String,
        externalId: String,
    ) {
        send(
            HttpRequest
                .newBuilder(
                    URI("$FRONT/admin/$bank/consents/revoke?consentId=$externalId"),
                ).POST(HttpRequest.BodyPublishers.noBody()),
        )
    }

    private fun externalId(consentId: String): String =
        jdbc
            .sql("select external_id from consents where id = :id")
            .param("id", UUID.fromString(consentId))
            .query(String::class.java)
            .single()

    private fun events(
        consentId: String,
        user: String,
    ) = getJson("$api/api/v1/consents/$consentId/history", user).map { it["event"].asText() }

    private fun get(
        url: String,
        user: String,
    ) = HttpRequest.newBuilder(URI(url)).header(USER_HEADER, user).GET()

    private fun getJson(
        url: String,
        user: String = newUser(),
    ): JsonNode = json(send(get(url, user)))

    private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

    private fun send(
        builder: HttpRequest.Builder,
        expect: Int? = null,
    ): HttpResponse<String> {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        if (expect != null) {
            check(
                response.statusCode() == expect,
            ) { "Esperava $expect, veio ${response.statusCode()} em ${response.uri()}: ${response.body()}" }
        } else {
            check(response.statusCode() in 200..299) { "HTTP ${response.statusCode()} em ${response.uri()}: ${response.body()}" }
        }
        return response
    }
}
