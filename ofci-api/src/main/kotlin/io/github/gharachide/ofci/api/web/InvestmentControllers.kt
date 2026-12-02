package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.api.observability.withRequestContext
import io.github.gharachide.ofci.core.application.usecase.ConsolidatePortfolio
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestorProfile
import io.github.gharachide.ofci.core.domain.investment.PortfolioAlert
import io.github.gharachide.ofci.core.domain.investment.PortfolioAnalysis
import io.github.gharachide.ofci.core.domain.investment.Slice
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.micrometer.observation.ObservationRegistry
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.LocalDate

data class SliceResponse(
    val key: String,
    val label: String,
    val amount: BigDecimal,
    val share: BigDecimal,
)

data class PositionResponse(
    val institutionId: String,
    val investmentId: String,
    val product: String,
    val investmentType: String,
    val name: String,
    val issuer: String,
    val issuerCnpj: String?,
    val rate: String?,
    val purchaseDate: LocalDate,
    val dueDate: LocalDate?,
    val invested: BigDecimal,
    val gross: BigDecimal,
    val net: BigDecimal,
    val taxes: BigDecimal,
    val grossReturn: BigDecimal,
    val annualizedReturn: BigDecimal?,
    val fgcCovered: Boolean,
    val liquidity: String,
)

data class AlertResponse(
    val kind: String,
    val severity: String,
    val message: String,
    val issuer: String?,
    val amount: BigDecimal?,
    val positions: List<String>,
)

data class MoveResponse(
    val product: String,
    val label: String,
    val currentShare: BigDecimal,
    val targetShare: BigDecimal,
    val amount: BigDecimal,
)

data class RebalancingResponse(
    val profile: String,
    val moves: List<MoveResponse>,
    val fgcAdjustments: List<AlertResponse>,
    val disclaimer: String =
        "Simulação educacional com uma alocação-alvo genérica por perfil. Não é recomendação de investimento.",
)

data class SourceResponse(
    val institutionId: String,
    val consentId: String,
    val products: List<String>,
    val status: String,
    val positions: Int,
    val detail: String?,
)

data class PortfolioResponse(
    val asOf: LocalDate,
    val complete: Boolean,
    val totals: Totals,
    val byProduct: List<SliceResponse>,
    val byInstitution: List<SliceResponse>,
    val byIssuer: List<SliceResponse>,
    val byIndexer: List<SliceResponse>,
    val byLiquidity: List<SliceResponse>,
    val alerts: List<AlertResponse>,
    val rebalancing: RebalancingResponse?,
    val positions: List<PositionResponse>,
    val sources: List<SourceResponse>,
) {
    data class Totals(
        val invested: BigDecimal,
        val gross: BigDecimal,
        val net: BigDecimal,
        val taxes: BigDecimal,
        val grossReturn: BigDecimal,
        val netReturn: BigDecimal,
    )

    companion object {
        fun of(
            result: ConsolidatePortfolio.Result,
            profile: InvestorProfile?,
        ): PortfolioResponse {
            val a = result.analysis
            return PortfolioResponse(
                asOf = a.asOf,
                complete = result.complete,
                totals = Totals(a.invested, a.gross, a.net, a.taxes, a.grossReturn, a.netReturn),
                byProduct = a.byProduct.map(::slice),
                byInstitution = a.byInstitution.map(::slice),
                byIssuer = a.byIssuer.map(::slice),
                byIndexer = a.byIndexer.map(::slice),
                byLiquidity = a.byLiquidity.map(::slice),
                alerts = a.alerts.map(::alert),
                rebalancing =
                    profile?.let { p ->
                        val plan = a.rebalancing(p)
                        RebalancingResponse(
                            p.name,
                            plan.moves.map { MoveResponse(it.product.name, it.product.label, it.currentShare, it.targetShare, it.amount) },
                            plan.fgcAdjustments.map(::alert),
                        )
                    },
                positions = a.positions.sortedByDescending { it.gross }.map { position(a, it) },
                sources =
                    result.sources.map {
                        SourceResponse(
                            it.institutionId.value,
                            it.consentId.value.toString(),
                            it.products.map { p ->
                                p.name
                            },
                            it.status.name,
                            it.positions,
                            it.detail,
                        )
                    },
            )
        }

        private fun slice(s: Slice) = SliceResponse(s.key, s.label, s.amount, s.share)

        private fun alert(a: PortfolioAlert) =
            AlertResponse(a.kind.name, a.kind.severity.name, a.message, a.issuer?.name, a.amount, a.positions)

        private fun position(
            a: PortfolioAnalysis,
            p: InvestmentPosition,
        ) = PositionResponse(
            p.institutionId.value,
            p.investmentId,
            p.product.name,
            p.investmentType,
            p.name,
            p.issuer.name,
            p.issuer.cnpj,
            p.rateDescription,
            p.purchaseDate,
            p.dueDate,
            p.invested,
            p.gross,
            p.net,
            p.incomeTax + p.otherTaxes,
            p.grossReturn,
            p.annualizedReturn(a.asOf),
            p.fgcCovered,
            a.liquidityOf(p).name,
        )
    }
}

@RestController
@RequestMapping("/api/v1/investments")
@Tag(name = "Investimentos", description = "Carteira consolidada a partir das APIs de investimentos do Open Finance")
class InvestmentsController(
    private val consolidate: ConsolidatePortfolio,
    private val observations: ObservationRegistry,
) {
    @GetMapping("/portfolio")
    @Operation(
        summary = "Carteira consolidada",
        description =
            "Lê, em paralelo e via mTLS, as APIs de investimentos de cada instituição com consentimento ativo e devolve " +
                "alocação, rentabilidade, concentração por emissor (incluindo o limite do FGC somado entre bancos) e, " +
                "se informado o perfil, uma simulação de rebalanceamento.",
    )
    suspend fun portfolio(
        @RequestHeader(USER_HEADER) cpf: String,
        @RequestParam(required = false) profile: InvestorProfile?,
    ): PortfolioResponse =
        observations.withRequestContext {
            PortfolioResponse.of(consolidate(Cpf.of(cpf)), profile)
        }
}
