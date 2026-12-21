package io.github.gharachide.ofci.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.gharachide.ofci.api.web.USER_HEADER
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

/**
 * Carteira consolidada de ponta a ponta: consentimento com o agrupamento INVESTIMENTOS nos dois bancos,
 * leitura das cinco APIs via mTLS com o token vinculado ao certificado, e a análise que só a
 * consolidação permite (o mesmo emissor somado entre bancos passa do limite do FGC).
 */
class InvestmentsEndToEndTest : EndToEndBase() {
    @Autowired lateinit var jdbc: JdbcClient

    private val mapper = ObjectMapper()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    @Test
    fun `dois bancos - carteira completa, FGC somado entre bancos e rebalanceamento`() {
        val user = newUser()
        connect("banco-a", user) { it shouldContain "Renda fixa bancária" }
        connect("banco-b", user)

        val portfolio = portfolio(user, "?profile=MODERADO")

        portfolio["complete"].asBoolean() shouldBe true
        portfolio["sources"].map { it["status"].asText() } shouldBe listOf("OK", "OK")
        portfolio["positions"].size() shouldBe 12
        portfolio["byProduct"].map { it["key"].asText() } shouldContainExactlyInAnyOrder
            listOf("RENDA_FIXA_BANCARIA", "RENDA_FIXA_CREDITO", "TESOURO_DIRETO", "FUNDOS", "RENDA_VARIAVEL")
        // Cada fatia é arredondada em 4 casas: a soma pode diferir de 1 por alguns décimos de milésimo.
        val shares = portfolio["byProduct"].sumOf { BigDecimal(it["share"].asText()) }
        ((shares - BigDecimal.ONE).abs() <= BigDecimal("0.0005")) shouldBe true

        val fgc = portfolio["alerts"].single { it["kind"].asText() == "FGC_LIMIT_EXCEEDED" }
        fgc["issuer"].asText() shouldBe "Banco C S.A."
        fgc["message"].asText() shouldContain "somando banco-a e banco-b"
        portfolio["alerts"].map { it["kind"].asText() } shouldContain "ISSUER_CONCENTRATION"

        // LCI é isenta de IR; o CDB paga pela tabela regressiva.
        val lci = portfolio["positions"].single { it["investmentType"].asText() == "LCI" }
        BigDecimal(lci["taxes"].asText()).signum() shouldBe 0
        val cdb = portfolio["positions"].first { it["investmentType"].asText() == "CDB" }
        BigDecimal(cdb["taxes"].asText()).signum() shouldBe 1
        cdb["rate"].asText() shouldContain "do CDI"

        portfolio["rebalancing"]["moves"].shouldNotBeEmpty()
        portfolio["rebalancing"]["fgcAdjustments"].size() shouldBe 1

        val metrics = send(HttpRequest.newBuilder(URI("$API/actuator/prometheus")).GET()).body()
        metrics shouldContain Regex("""ofci_investments_consolidations_total\{[^}]*outcome="complete"""")
        metrics shouldContain Regex("""ofci_transmitter_calls_seconds_count\{[^}]*api="bank-fixed-incomes:balances"""")
    }

    @Test
    fun `banco fora do ar - consolidacao parcial diz o que ficou de fora, e o risco do FGC fica escondido`() {
        val user = newUser()
        connect("banco-a", user)
        connect("banco-b", user)
        fault("banco-b", true)
        try {
            val portfolio = portfolio(user)
            portfolio["complete"].asBoolean() shouldBe false
            portfolio["sources"].associate { it["institutionId"].asText() to it["status"].asText() } shouldBe
                mapOf("banco-a" to "OK", "banco-b" to "UNAVAILABLE")
            portfolio["positions"].size() shouldBe 5
            portfolio["alerts"].none { it["kind"].asText() == "FGC_LIMIT_EXCEEDED" } shouldBe true
        } finally {
            fault("banco-b", false)
        }
        portfolio(user)["complete"].asBoolean() shouldBe true
    }

    @Test
    fun `revogado no app do banco - a instituicao sai da carteira e o consentimento fica REJECTED`() {
        val user = newUser()
        connect("banco-a", user)
        val bankB = connect("banco-b", user)
        send(
            HttpRequest
                .newBuilder(URI("$FRONT/admin/banco-b/consents/revoke?consentId=${externalId(bankB)}"))
                .POST(HttpRequest.BodyPublishers.noBody()),
        )

        val portfolio = portfolio(user)
        portfolio["sources"].single { it["institutionId"].asText() == "banco-b" }["status"].asText() shouldBe "CONSENT_ENDED"
        getJson("$API/api/v1/consents/$bankB", user)["status"].asText() shouldBe "REJECTED"
        portfolio(user)["sources"].map { it["institutionId"].asText() } shouldBe listOf("banco-a")
    }

    @Test
    fun `consentimento so de contas nao entra na carteira`() {
        val user = newUser()
        connect("banco-a", user, groups = "\"CONTAS\"")
        val portfolio = portfolio(user)
        portfolio["sources"].size() shouldBe 0
        portfolio["positions"].size() shouldBe 0
    }

    private fun portfolio(
        user: String,
        query: String = "",
    ) = getJson("$API/api/v1/investments/portfolio$query", user)

    private fun fault(
        bank: String,
        enabled: Boolean,
    ) = send(
        HttpRequest
            .newBuilder(URI("$FRONT/admin/$bank/faults/investments-unavailable?enabled=$enabled"))
            .POST(HttpRequest.BodyPublishers.noBody()),
    )

    private fun connect(
        bank: String,
        user: String,
        groups: String = "\"INVESTIMENTOS\"",
        checkPage: (String) -> Unit = {},
    ): String {
        val created =
            json(
                send(
                    HttpRequest
                        .newBuilder(URI("$API/api/v1/consents"))
                        .header(USER_HEADER, user)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"institutionId":"$bank","dataGroups":[$groups]}""")),
                    expect = 201,
                ),
            )
        val url = created["authorizationUrl"].asText()
        checkPage(send(HttpRequest.newBuilder(URI(url)).GET()).body())
        val callback =
            send(
                HttpRequest
                    .newBuilder(URI("$FRONT/$bank/auth/authorize/decision"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("${URI(url).rawQuery}&decision=approve")),
                expect = 302,
            ).headers()
                .firstValue("Location")
                .orElseThrow()
        send(HttpRequest.newBuilder(URI(callback)).GET())
        return created["consent"]["id"].asText()
    }

    private fun externalId(consentId: String): String =
        jdbc
            .sql("select external_id from consents where id = :id")
            .param("id", UUID.fromString(consentId))
            .query(String::class.java)
            .single()

    private fun getJson(
        url: String,
        user: String,
    ): JsonNode = json(send(HttpRequest.newBuilder(URI(url)).header(USER_HEADER, user).GET()))

    private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

    private fun send(
        builder: HttpRequest.Builder,
        expect: Int? = null,
    ): HttpResponse<String> {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val ok = if (expect != null) response.statusCode() == expect else response.statusCode() in 200..299
        check(ok) { "HTTP ${response.statusCode()} em ${response.uri()}: ${response.body()}" }
        return response
    }
}
