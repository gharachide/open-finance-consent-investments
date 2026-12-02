package io.github.gharachide.ofci.core.domain

import io.github.gharachide.ofci.core.domain.investment.AlertKind
import io.github.gharachide.ofci.core.domain.investment.Indexer
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct
import io.github.gharachide.ofci.core.domain.investment.InvestorProfile
import io.github.gharachide.ofci.core.domain.investment.Issuer
import io.github.gharachide.ofci.core.domain.investment.LiquidityBucket
import io.github.gharachide.ofci.core.domain.investment.PortfolioAnalysis
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.kotest.matchers.bigdecimal.shouldBeGreaterThan
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class PortfolioAnalysisTest {
    private val today = LocalDate.parse("2026-12-01")
    private val bankC = Issuer("Banco C S.A.", "44555666000164")
    private val bankA = Issuer("Banco A S.A.", "11222333000181")
    private val tesouro = Issuer("Tesouro Nacional", null)

    private fun position(
        id: String,
        institution: String = "banco-a",
        product: InvestmentProduct = InvestmentProduct.RENDA_FIXA_BANCARIA,
        type: String = "CDB",
        issuer: Issuer = bankC,
        invested: String = "100000.00",
        gross: String = invested,
        due: LocalDate? = today.plusYears(2),
        indexer: Indexer = Indexer.CDI,
    ) = InvestmentPosition(
        InstitutionId(institution),
        id,
        product,
        type,
        "$type $id",
        issuer,
        indexer,
        null,
        today.minusYears(1),
        due,
        BigDecimal(invested),
        BigDecimal(gross),
        BigDecimal(gross),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
    )

    @Test
    fun `FGC - o mesmo emissor comprado em dois bancos passa do limite, mesmo que cada banco sozinho nao passe`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position("a", "banco-a", gross = "180000.00", invested = "160000.00"),
                    position("p", "banco-b", gross = "120000.00", invested = "110000.00"),
                    position(
                        "t",
                        product = InvestmentProduct.TESOURO_DIRETO,
                        type = "TESOURO_SELIC",
                        issuer = tesouro,
                        invested = "700000.00",
                    ),
                ),
                today,
            )
        val fgc = analysis.alerts.single { it.kind == AlertKind.FGC_LIMIT_EXCEEDED }
        fgc.amount shouldBe BigDecimal("50000.00")
        fgc.message shouldContain "somando banco-a e banco-b"
        fgc.positions shouldContainExactlyInAnyOrder listOf("a", "p")

        PortfolioAnalysis(listOf(position("a", gross = "180000.00")), today)
            .alerts
            .filter { it.kind == AlertKind.FGC_LIMIT_EXCEEDED }
            .shouldBeEmpty()
    }

    @Test
    fun `FGC nao cobre debenture, CRA, fundos nem Tesouro`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position("d", product = InvestmentProduct.RENDA_FIXA_CREDITO, type = "DEBENTURE", invested = "300000.00"),
                    position("lci", type = "LCI", issuer = bankA, invested = "260000.00"),
                ),
                today,
            )
        analysis.alerts.filter { it.kind == AlertKind.FGC_LIMIT_EXCEEDED }.map { it.issuer } shouldBe listOf(bankA)
    }

    @Test
    fun `concentracao por emissor ignora o Tesouro, que e risco soberano`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position(
                        "t",
                        product = InvestmentProduct.TESOURO_DIRETO,
                        type = "TESOURO_IPCA",
                        issuer = tesouro,
                        invested = "800000.00",
                    ),
                    position("a", issuer = bankA, invested = "100000.00"),
                    position("l", issuer = bankC, invested = "100000.00"),
                ),
                today,
            )
        analysis.alerts.filter { it.kind == AlertKind.ISSUER_CONCENTRATION }.shouldBeEmpty()

        val concentrated =
            PortfolioAnalysis(listOf(position("a", issuer = bankA), position("l", issuer = bankC, invested = "300000.00")), today)
        val alert = concentrated.alerts.single { it.kind == AlertKind.ISSUER_CONCENTRATION && it.issuer == bankC }
        alert.message shouldContain "75,0%"
    }

    @Test
    fun `totais, rentabilidade e alocacoes somam 100 por cento`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position("a", invested = "100000.00", gross = "110000.00"),
                    position(
                        "acao",
                        product = InvestmentProduct.RENDA_VARIAVEL,
                        type = "ACAO",
                        invested = "50000.00",
                        gross = "40000.00",
                        due = null,
                    ),
                ),
                today,
            )
        analysis.invested shouldBe BigDecimal("150000.00")
        analysis.gross shouldBe BigDecimal("150000.00")
        analysis.grossReturn.signum() shouldBe 0
        analysis.byProduct.sumOf { it.share } shouldBe BigDecimal("1.0000")
        analysis.alerts.single { it.kind == AlertKind.POSITION_AT_LOSS }.message shouldContain "20,0%"
        analysis.positions.first().annualizedReturn(today)!! shouldBeGreaterThan BigDecimal("0.09")
    }

    @Test
    fun `liquidez - Tesouro, fundos e acoes sao diarias, renda fixa vai pelo vencimento, e vencimento proximo gera aviso`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position("curto", due = today.plusDays(20)),
                    position("medio", due = today.plusYears(2)),
                    position("longo", due = today.plusYears(5)),
                    position(
                        "t",
                        product = InvestmentProduct.TESOURO_DIRETO,
                        type = "TESOURO_SELIC",
                        issuer = tesouro,
                        due = today.plusYears(5),
                    ),
                ),
                today,
            )
        analysis.byLiquidity.map { LiquidityBucket.valueOf(it.key) } shouldContainExactlyInAnyOrder
            listOf(LiquidityBucket.ATE_1_ANO, LiquidityBucket.DE_1_A_3_ANOS, LiquidityBucket.ACIMA_DE_3_ANOS, LiquidityBucket.DIARIA)
        analysis.alerts
            .filter { it.kind == AlertKind.MATURITY_SOON }
            .single()
            .positions shouldBe listOf("curto")
    }

    @Test
    fun `rebalanceamento - so sugere o que esta fora da faixa de 5 pontos e os movimentos se compensam`() {
        val analysis =
            PortfolioAnalysis(
                listOf(
                    position("cdb", invested = "900000.00"),
                    position(
                        "t",
                        product = InvestmentProduct.TESOURO_DIRETO,
                        type = "TESOURO_SELIC",
                        issuer = tesouro,
                        invested = "100000.00",
                    ),
                ),
                today,
            )
        val plan = analysis.rebalancing(InvestorProfile.MODERADO)
        plan.moves.map { it.product } shouldContainExactlyInAnyOrder
            listOf(
                InvestmentProduct.RENDA_FIXA_BANCARIA,
                InvestmentProduct.TESOURO_DIRETO,
                InvestmentProduct.RENDA_FIXA_CREDITO,
                InvestmentProduct.FUNDOS,
                InvestmentProduct.RENDA_VARIAVEL,
            )
        plan.moves.single { it.product == InvestmentProduct.RENDA_FIXA_BANCARIA }.amount shouldBe BigDecimal("-600000.00")
        plan.moves.sumOf { it.amount } shouldBe BigDecimal("0.00")
        plan.fgcAdjustments shouldHaveSize 1
    }
}
