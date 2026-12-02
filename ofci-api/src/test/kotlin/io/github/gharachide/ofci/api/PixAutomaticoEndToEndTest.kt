package io.github.gharachide.ofci.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.github.gharachide.ofci.api.ofb.OfbClient
import io.github.gharachide.ofci.api.web.CREDITOR_HEADER
import io.github.gharachide.ofci.api.web.IDEMPOTENCY_HEADER
import io.github.gharachide.ofci.api.web.USER_HEADER
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.usecase.SyncAutomaticPayments
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID

/**
 * A história do projeto, de ponta a ponta: a escola cobra a mensalidade da Ana via Pix
 * Automático. Matrícula na autorização, mensalidades agendadas, mês sem saldo com retentativa,
 * resposta perdida sem cobrança duplicada, teto respeitado e revogação pelo responsável.
 *
 * Tudo passa por mTLS real, tokens vinculados ao certificado e mensagens JWS assinadas nos
 * dois sentidos; os status chegam por webhook (e pelo polling, quando chamado).
 */
class PixAutomaticoEndToEndTest : EndToEndBase() {
    @Autowired lateinit var sync: SyncAutomaticPayments

    @Autowired lateinit var ofb: OfbClient

    @Autowired lateinit var directory: InstitutionDirectory

    private val mapper = ObjectMapper().findAndRegisterModules()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val school = "33444555000166"
    private val today: LocalDate = LocalDate.now(ZoneOffset.UTC)

    @Test
    fun `matricula - o responsavel autoriza uma vez e o primeiro pagamento liquida`() {
        val payer = newUser()
        val consentId = authorise(payer, firstPayment = "800.00") { it shouldContain "Pix Automático autorizado" }

        val first = eventually { charges(consentId).single().takeIf { it["status"].asText() == "ACSC" } }
        first["kind"].asText() shouldBe "FIRST_PAYMENT"
        first["amount"].asText() shouldBe "800.00"
        first["history"].map { it["to"].asText() } shouldContainExactly listOf("RCVD", "ACCP", "ACSC")
        balance(payer) shouldBe "4200.00"

        val detail = getJson("$API/api/v1/recurring-consents/$consentId", USER_HEADER to payer)
        detail["consent"]["status"].asText() shouldBe "AUTHORISED"
        detail["history"].map { it["event"].asText() } shouldContainExactly listOf("REQUESTED", "AUTHORISED")

        // A matrícula não ocupa o período: a mensalidade do mesmo mês ainda pode ser agendada, aqui e no banco.
        val monthly = schedule(consentId, "1450.00", today.plusDays(2))
        monthly.statusCode() shouldBe 201
        json(monthly)["status"].asText() shouldBe "SCHD"
    }

    @Test
    fun `mensalidade - agendada de D+2 a D+10 e liquidada no dia`() {
        val payer = newUser()
        val consentId = authorise(payer)
        val charge = schedule(consentId, "1450.00", today.plusDays(2), key = "dez-2026")
        charge.statusCode() shouldBe 201
        json(charge)["status"].asText() shouldBe "SCHD"
        val paymentId = json(charge)["id"].asText()

        withBankClockAdvanced(2) {
            eventually { charge(paymentId).takeIf { it["status"].asText() == "ACSC" } }
        }
        balance(payer) shouldBe "3550.00"
    }

    @Test
    fun `mes sem saldo - rejeitada, retentada dentro da janela e liquidada`() {
        val payer = newUser()
        val consentId = authorise(payer)
        setBalance(payer, "100.00")
        val paymentId = json(schedule(consentId, "1450.00", today.plusDays(2)))["id"].asText()

        withBankClockAdvanced(2) {
            val rejected = eventually { charge(paymentId).takeIf { it["status"].asText() == "RJCT" } }
            rejected["rejectionReason"].asText() shouldBe "SALDO_INSUFICIENTE"

            setBalance(payer, "5000.00")
            val retry = send(post("$API/api/v1/billing/charges/$paymentId/retry", """{"date":"${today.plusDays(2)}"}""", school, "retry-1"))
            retry.statusCode() shouldBe 201
            val retryId = json(retry)["id"].asText()
            json(retry)["kind"].asText() shouldBe "RETRY"
            json(retry)["attempt"].asInt() shouldBe 2

            val settled = eventually { charge(retryId).takeIf { it["status"].asText() == "ACSC" } }
            settled["originalPaymentId"].asText() shouldBe paymentId
            settled["reference"].asText() shouldBe charge(paymentId)["reference"].asText()
        }
    }

    @Test
    fun `resposta perdida no caminho - reenvio com a mesma chave, nenhuma cobranca duplicada`() {
        val payer = newUser()
        val consentId = authorise(payer)
        send(
            HttpRequest
                .newBuilder(
                    URI("$FRONT/admin/banco-a/faults/lose-next-payment-response"),
                ).POST(HttpRequest.BodyPublishers.noBody()),
        )

        val charge = json(schedule(consentId, "1450.00", today.plusDays(3)))
        charge["status"].asText() shouldBe "SCHD"

        val atBank = getJson("$FRONT/admin/banco-a/recurring-consents/payments?consentId=${transmitterId(consentId, payer)}")
        atBank.size() shouldBe 1
        atBank[0]["endToEndId"].asText() shouldBe charge["endToEndId"].asText()
        metrics() shouldContain Regex("""ofci_payment_submission_retries_total\{[^}]*kind="SCHEDULED"""")
    }

    @Test
    fun `banco esquece o token de aplicacao - o OFCI pede outro sozinho`() {
        authorise(newUser()) // garante um token de aplicação em cache
        send(
            HttpRequest
                .newBuilder(URI("$FRONT/admin/banco-a/faults/forget-application-tokens"))
                .POST(HttpRequest.BodyPublishers.noBody()),
        )

        // Criar a recorrência e agendar usam o token de aplicação: 401, token novo, segunda tentativa.
        val consentId = authorise(newUser()) { it shouldContain "Pix Automático autorizado" }
        val charge = schedule(consentId, "1450.00", today.plusDays(2))
        charge.statusCode() shouldBe 201
        json(charge)["status"].asText() shouldBe "SCHD"
    }

    @Test
    fun `Idempotency-Key - repetir devolve a mesma cobranca, mudar o pedido e conflito`() {
        val consentId = authorise(newUser())
        val first = schedule(consentId, "1450.00", today.plusDays(4), key = "chave-unica")
        val again = schedule(consentId, "1450.00", today.plusDays(4), key = "chave-unica")
        again.statusCode() shouldBe 200
        json(again)["id"].asText() shouldBe json(first)["id"].asText()

        val conflict = schedule(consentId, "999.00", today.plusDays(4), key = "chave-unica")
        conflict.statusCode() shouldBe 422
        json(conflict)["code"].asText() shouldBe "IDEMPOTENCY_CONFLICT"
    }

    @Test
    fun `teto, janela e periodo sao validados antes de qualquer chamada ao banco`() {
        val consentId = authorise(newUser())
        val aboveCeiling = schedule(consentId, "2500.00", today.plusDays(2))
        aboveCeiling.statusCode() shouldBe 422
        json(aboveCeiling)["violation"].asText() shouldBe "ABOVE_MAXIMUM_AMOUNT"

        json(schedule(consentId, "100.00", today.plusDays(1)))["violation"].asText() shouldBe "SCHEDULE_WINDOW"
        schedule(consentId, "100.00", today.plusDays(5), key = "a").statusCode() shouldBe 201
        json(schedule(consentId, "100.00", today.plusDays(6), key = "b"))["violation"].asText() shouldBe "PERIOD_ALREADY_CHARGED"
        metrics() shouldContain Regex("""ofci_payment_blocked_total\{[^}]*violation="ABOVE_MAXIMUM_AMOUNT"""")
    }

    @Test
    fun `responsavel revoga no app do banco - webhook avisa e a mensalidade agendada e cancelada`() {
        val payer = newUser()
        val consentId = authorise(payer)
        val paymentId = json(schedule(consentId, "1450.00", today.plusDays(2)))["id"].asText()

        send(
            HttpRequest
                .newBuilder(URI("$FRONT/admin/banco-a/recurring-consents/revoke?consentId=${transmitterId(consentId, payer)}"))
                .POST(HttpRequest.BodyPublishers.noBody()),
        )
        val consent =
            eventually {
                getJson("$API/api/v1/recurring-consents/$consentId", USER_HEADER to payer)["consent"].takeIf {
                    it["status"].asText() ==
                        "REVOKED"
                }
            }
        consent["lastEvent"].asText() shouldBe "REVOKED_AT_TRANSMITTER"
        consent["revocation"]["revokedFrom"].asText() shouldBe "DETENTORA"
        eventually { charge(paymentId).takeIf { it["status"].asText() == "CANC" } }
    }

    @Test
    fun `responsavel revoga pelo OFCI - novas cobrancas sao recusadas`() {
        val payer = newUser()
        val consentId = authorise(payer)
        val revoked =
            json(send(HttpRequest.newBuilder(URI("$API/api/v1/recurring-consents/$consentId")).header(USER_HEADER, payer).DELETE()))
        revoked["status"].asText() shouldBe "REVOKED"
        revoked["revocation"]["revokedFrom"].asText() shouldBe "INICIADORA"
        schedule(consentId, "100.00", today.plusDays(2)).statusCode() shouldBe 409
    }

    @Test
    fun `pagador recusa na tela do banco - nada e cobrado`() {
        val payer = newUser()
        val consentId = authorise(payer, decision = "reject") { it shouldContain "não autorizado" }
        getJson("$API/api/v1/recurring-consents/$consentId", USER_HEADER to payer)["consent"]["rejectionReason"].asText() shouldBe
            "REJEITADO_USUARIO"
        charges(consentId).size() shouldBe 0
    }

    @Test
    fun `escola cancela uma mensalidade agendada e o polling confirma`() {
        val consentId = authorise(newUser())
        val paymentId = json(schedule(consentId, "1450.00", today.plusDays(7)))["id"].asText()
        val cancelled = json(send(post("$API/api/v1/billing/charges/$paymentId/cancel", "", school, null)))
        cancelled["status"].asText() shouldBe "CANC"
        runBlocking { sync() }
        charge(paymentId)["status"].asText() shouldBe "CANC"
    }

    @Test
    fun `payload assinado com outra chave - o banco recusa com BAD_SIGNATURE`() {
        val institution = directory.find(InstitutionId("banco-a"))!!
        val token = runBlocking { ofb.clientCredentialsToken(institution, "recurring-payments") }
        val url = "https://localhost:$MTLS_PORT/banco-a/open-banking/automatic-payments/v2/pix/recurring-payments"
        val forgedKey = RSAKeyGenerator(2048).keyID("forjada").generate()
        val forged =
            SignedJWT(
                JWSHeader
                    .Builder(JWSAlgorithm.PS256)
                    .keyID(forgedKey.keyID)
                    .type(JOSEObjectType.JWT)
                    .build(),
                JWTClaimsSet
                    .Builder()
                    .issuer("ofci")
                    .audience(url)
                    .issueTime(Date())
                    .jwtID(UUID.randomUUID().toString())
                    .claim("data", mapOf("payment" to mapOf("amount" to "9999.00")))
                    .build(),
            ).apply { sign(RSASSASigner(forgedKey)) }.serialize()
        // Mesmo com o certificado legítimo do OFCI e um token válido, a mensagem precisa estar assinada pela chave registrada.
        val response =
            HttpClient
                .newBuilder()
                .sslContext(sslContext(pki.clientCert, pki.clientKey))
                .build()
                .send(
                    HttpRequest
                        .newBuilder(URI(url))
                        .header("Authorization", "Bearer $token")
                        .header("Content-Type", "application/jwt")
                        .header("x-idempotency-key", UUID.randomUUID().toString())
                        .POST(HttpRequest.BodyPublishers.ofString(forged))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
        response.statusCode() shouldBe 400
        response.headers().firstValue("Content-Type").orElse("") shouldContain "application/jwt"
        val errorPayload =
            String(
                java.util.Base64
                    .getUrlDecoder()
                    .decode(response.body().split(".")[1]),
            )
        errorPayload shouldContain "BAD_SIGNATURE"
        getJson("$FRONT/actuator/prometheus", raw = true).toString() shouldContain "invalid_payload_signature"
    }

    @Test
    fun `webhook forjado nao muda nada - o estado sempre vem do banco`() {
        val consentId = authorise(newUser())
        val charge = json(schedule(consentId, "1450.00", today.plusDays(8)))
        val webhook =
            send(
                HttpRequest
                    .newBuilder(
                        URI(
                            "$API/open-banking/webhook/v1/automatic-payments/v2/pix/recurring-payments/${charge["transmitterPaymentId"].asText()}",
                        ),
                    ).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"data":{"status":"ACSC"}}""")),
            )
        webhook.statusCode() shouldBe 202
        Thread.sleep(500)
        charge(charge["id"].asText())["status"].asText() shouldBe "SCHD"
    }

    // ---------- a jornada ----------

    /** Checkout da escola: cria a recorrência, o responsável decide na tela do banco e volta ao OFCI. */
    private fun authorise(
        payer: String,
        firstPayment: String? = null,
        decision: String = "approve",
        checkPage: (String) -> Unit = {},
    ): String {
        val body =
            mapper.writeValueAsString(
                buildMap {
                    put("institutionId", "banco-a")
                    put(
                        "creditor",
                        mapOf(
                            "name" to "Escola Exemplo",
                            "cnpj" to school,
                            "account" to mapOf("ispb" to "99999004", "issuer" to "0001", "number" to "123456", "accountType" to "CACC"),
                        ),
                    )
                    put("contractId", "MATRICULA-2027-ANA")
                    put("description", "Mensalidade Ana · 2027")
                    put("interval", "MENSAL")
                    put("maximumAmount", "2000.00")
                    put("endDate", today.plusYears(1).toString())
                    put("retryAccepted", true)
                    firstPayment?.let { put("firstPayment", it) }
                },
            )
        val created =
            json(
                send(
                    HttpRequest
                        .newBuilder(URI("$API/api/v1/recurring-consents"))
                        .header(USER_HEADER, payer)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)),
                    expect = 201,
                ),
            )
        val url = created["authorizationUrl"].asText()
        send(HttpRequest.newBuilder(URI(url)).GET()).body() shouldContain "Pix Automático"
        val redirect =
            send(
                HttpRequest
                    .newBuilder(URI("$FRONT/banco-a/auth/authorize/decision"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("${URI(url).rawQuery}&decision=$decision")),
                expect = 302,
            ).headers().firstValue("Location").orElseThrow()
        checkPage(send(HttpRequest.newBuilder(URI(redirect)).GET()).body())
        return created["consent"]["id"].asText()
    }

    private fun schedule(
        consentId: String,
        amount: String,
        date: LocalDate,
        key: String = UUID.randomUUID().toString(),
    ) = send(
        post("$API/api/v1/billing/recurring-consents/$consentId/charges", """{"amount":$amount,"date":"$date"}""", school, key),
        expect = -1,
    )

    private fun post(
        url: String,
        body: String,
        creditor: String,
        idempotencyKey: String?,
    ) = HttpRequest
        .newBuilder(URI(url))
        .header(CREDITOR_HEADER, creditor)
        .header("Content-Type", "application/json")
        .apply { idempotencyKey?.let { header(IDEMPOTENCY_HEADER, it) } }
        .POST(HttpRequest.BodyPublishers.ofString(body))

    private fun charges(consentId: String) = getJson("$API/api/v1/billing/recurring-consents/$consentId/charges", CREDITOR_HEADER to school)

    private fun charge(paymentId: String) = getJson("$API/api/v1/billing/charges/$paymentId", CREDITOR_HEADER to school)

    private fun transmitterId(
        consentId: String,
        payer: String,
    ) = getJson("$API/api/v1/recurring-consents/$consentId", USER_HEADER to payer)["consent"]["transmitterConsentId"].asText()

    private fun balance(cpf: String) = getJson("$FRONT/admin/banco-a/balances/$cpf")["balance"].asText()

    private fun setBalance(
        cpf: String,
        amount: String,
    ) = send(HttpRequest.newBuilder(URI("$FRONT/admin/banco-a/balances/$cpf?amount=$amount")).PUT(HttpRequest.BodyPublishers.noBody()))

    /** O relógio do banco é compartilhado: adianta para executar agendamentos e sempre volta ao normal. */
    private fun <T> withBankClockAdvanced(
        days: Long,
        block: () -> T,
    ): T {
        send(HttpRequest.newBuilder(URI("$FRONT/admin/clock/advance?days=$days")).POST(HttpRequest.BodyPublishers.noBody()))
        try {
            return block()
        } finally {
            send(HttpRequest.newBuilder(URI("$FRONT/admin/clock/advance?days=${-days}")).POST(HttpRequest.BodyPublishers.noBody()))
        }
    }

    private fun metrics() = send(HttpRequest.newBuilder(URI("$API/actuator/prometheus")).GET()).body()

    private fun <T : Any> eventually(
        timeoutMs: Long = 10_000,
        probe: () -> T?,
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            runCatching(probe).onSuccess { if (it != null) return it }.onFailure { last = it }
            Thread.sleep(100)
        }
        throw AssertionError("Condição não atingida em ${timeoutMs}ms", last)
    }

    private fun getJson(
        url: String,
        vararg headers: Pair<String, String>,
        raw: Boolean = false,
    ): JsonNode {
        val response = send(HttpRequest.newBuilder(URI(url)).apply { headers.forEach { header(it.first, it.second) } }.GET())
        return if (raw) mapper.valueToTree(response.body()) else json(response)
    }

    private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body().ifBlank { "{}" })

    /** expect = null exige 2xx; expect = -1 aceita qualquer status. */
    private fun send(
        builder: HttpRequest.Builder,
        expect: Int? = null,
    ): HttpResponse<String> {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        when (expect) {
            -1 -> Unit
            null -> check(response.statusCode() in 200..299) { "HTTP ${response.statusCode()} em ${response.uri()}: ${response.body()}" }
            else ->
                check(response.statusCode() == expect) {
                    "Esperava $expect, veio ${response.statusCode()} em ${response.uri()}: ${response.body()}"
                }
        }
        return response
    }
}
