package io.github.gharachide.ofci.core.domain.investment

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Fatia de uma alocação: valor bruto e participação no total da carteira. */
data class Slice(
    val key: String,
    val label: String,
    val amount: BigDecimal,
    val share: BigDecimal,
)

enum class LiquidityBucket(
    val label: String,
) {
    DIARIA("Liquidez diária"),
    ATE_1_ANO("Vence em até 1 ano"),
    DE_1_A_3_ANOS("Vence em 1 a 3 anos"),
    ACIMA_DE_3_ANOS("Vence em mais de 3 anos"),
}

enum class AlertKind(
    val severity: Severity,
) {
    /** O mesmo emissor, somado em todas as instituições, passou do limite do FGC. */
    FGC_LIMIT_EXCEEDED(Severity.HIGH),

    /** Um único emissor privado concentra parte grande demais da carteira. */
    ISSUER_CONCENTRATION(Severity.MEDIUM),
    MATURITY_SOON(Severity.INFO),
    POSITION_AT_LOSS(Severity.INFO),
}

enum class Severity { HIGH, MEDIUM, INFO }

data class PortfolioAlert(
    val kind: AlertKind,
    val message: String,
    val issuer: Issuer? = null,
    val amount: BigDecimal? = null,
    val positions: List<String> = emptyList(),
)

/** Perfil do investidor e a alocação-alvo usada só para a sugestão de rebalanceamento. */
enum class InvestorProfile(
    val label: String,
    val target: Map<InvestmentProduct, Int>,
) {
    CONSERVADOR(
        "Conservador",
        mapOf(
            InvestmentProduct.RENDA_FIXA_BANCARIA to 50,
            InvestmentProduct.TESOURO_DIRETO to 35,
            InvestmentProduct.RENDA_FIXA_CREDITO to 10,
            InvestmentProduct.FUNDOS to 5,
            InvestmentProduct.RENDA_VARIAVEL to 0,
        ),
    ),
    MODERADO(
        "Moderado",
        mapOf(
            InvestmentProduct.RENDA_FIXA_BANCARIA to 30,
            InvestmentProduct.TESOURO_DIRETO to 25,
            InvestmentProduct.RENDA_FIXA_CREDITO to 15,
            InvestmentProduct.FUNDOS to 15,
            InvestmentProduct.RENDA_VARIAVEL to 15,
        ),
    ),
    ARROJADO(
        "Arrojado",
        mapOf(
            InvestmentProduct.RENDA_FIXA_BANCARIA to 15,
            InvestmentProduct.TESOURO_DIRETO to 15,
            InvestmentProduct.RENDA_FIXA_CREDITO to 15,
            InvestmentProduct.FUNDOS to 20,
            InvestmentProduct.RENDA_VARIAVEL to 35,
        ),
    ),
    ;

    init {
        require(target.values.sum() == 100) { "A alocação-alvo de $name precisa somar 100%" }
    }
}

/** Um movimento sugerido: positivo é aportar na classe, negativo é reduzir. */
data class RebalanceMove(
    val product: InvestmentProduct,
    val currentShare: BigDecimal,
    val targetShare: BigDecimal,
    val amount: BigDecimal,
)

data class Rebalancing(
    val profile: InvestorProfile,
    val moves: List<RebalanceMove>,
    /** Ajustes que vêm antes da alocação: tirar o excedente do FGC do emissor concentrado. */
    val fgcAdjustments: List<PortfolioAlert>,
)

/**
 * A análise que só existe depois da consolidação: cada banco enxerga a própria fatia, mas o
 * limite do FGC e o risco de emissor são por CPF e por emissor, somando todas as instituições.
 */
class PortfolioAnalysis(
    val positions: List<InvestmentPosition>,
    val asOf: LocalDate,
) {
    val invested: BigDecimal = positions.sumOf { it.invested }
    val gross: BigDecimal = positions.sumOf { it.gross }
    val net: BigDecimal = positions.sumOf { it.net }
    val taxes: BigDecimal = positions.sumOf { it.incomeTax + it.otherTaxes }
    val grossReturn: BigDecimal = ratio(gross - invested, invested)
    val netReturn: BigDecimal = ratio(net - invested, invested)

    val byProduct: List<Slice> =
        slices(positions.groupBy { it.product }) { it.name to it.label }

    val byInstitution: List<Slice> =
        slices(positions.groupBy { it.institutionId }) { it.value to it.value }

    val byIndexer: List<Slice> =
        slices(positions.groupBy { it.indexer }) { it.name to it.label }

    val byLiquidity: List<Slice> =
        slices(positions.groupBy { liquidityOf(it) }) { it.name to it.label }

    /** Exposição por emissor privado (sem Tesouro e sem fundos, que já são diversificados). */
    val byIssuer: List<Slice> =
        slices(positions.filter { !it.issuer.isSovereign && it.product != InvestmentProduct.FUNDOS }.groupBy { it.issuer.key }) { key ->
            key to positions.first { it.issuer.key == key }.issuer.name
        }

    val alerts: List<PortfolioAlert> by lazy { fgcAlerts() + concentrationAlerts() + maturityAlerts() + lossAlerts() }

    fun liquidityOf(p: InvestmentPosition): LiquidityBucket {
        val due = p.dueDate
        if (due == null || p.product in DAILY_LIQUIDITY) return LiquidityBucket.DIARIA
        val days = ChronoUnit.DAYS.between(asOf, due)
        return when {
            days <= 365 -> LiquidityBucket.ATE_1_ANO
            days <= 3 * 365 -> LiquidityBucket.DE_1_A_3_ANOS
            else -> LiquidityBucket.ACIMA_DE_3_ANOS
        }
    }

    fun rebalancing(profile: InvestorProfile): Rebalancing {
        val current = byProduct.associate { InvestmentProduct.valueOf(it.key) to it.share }
        val moves =
            InvestmentProduct.entries.mapNotNull { product ->
                val share = current[product] ?: BigDecimal.ZERO
                val target = BigDecimal(profile.target.getValue(product)).movePointLeft(2)
                if ((target - share).abs() <= REBALANCE_TOLERANCE) return@mapNotNull null
                RebalanceMove(product, share, target, ((target - share) * gross).setScale(2, RoundingMode.HALF_EVEN))
            }
        return Rebalancing(profile, moves, alerts.filter { it.kind == AlertKind.FGC_LIMIT_EXCEEDED })
    }

    private fun fgcAlerts(): List<PortfolioAlert> =
        positions
            .filter { it.fgcCovered }
            .groupBy { it.issuer.key }
            .mapNotNull { (_, held) ->
                val issuer = held.first().issuer
                val covered = held.sumOf { it.gross }
                if (covered <= FGC_LIMIT) return@mapNotNull null
                val institutions = held.map { it.institutionId.value }.distinct().sorted()
                val where = if (institutions.size > 1) "somando ${institutions.joinToString(" e ")}" else "em ${institutions.single()}"
                PortfolioAlert(
                    AlertKind.FGC_LIMIT_EXCEEDED,
                    "R$ ${money(covered)} em ${issuer.name} $where: R$ ${money(covered - FGC_LIMIT)} acima do limite de " +
                        "R$ 250.000,00 do FGC por CPF e por instituição",
                    issuer,
                    covered - FGC_LIMIT,
                    held.map { it.investmentId },
                )
            }

    private fun concentrationAlerts(): List<PortfolioAlert> =
        byIssuer
            .filter { it.share > ISSUER_CONCENTRATION_LIMIT }
            .map { slice ->
                val held = positions.filter { it.issuer.key == slice.key }
                PortfolioAlert(
                    AlertKind.ISSUER_CONCENTRATION,
                    "${slice.label} concentra ${percent(
                        slice.share,
                    )} da carteira (limite sugerido: ${percent(ISSUER_CONCENTRATION_LIMIT)})",
                    held.first().issuer,
                    slice.amount,
                    held.map { it.investmentId },
                )
            }

    private fun maturityAlerts(): List<PortfolioAlert> =
        positions
            .filter { p -> p.dueDate?.let { !it.isBefore(asOf) && ChronoUnit.DAYS.between(asOf, it) <= MATURITY_WINDOW_DAYS } == true }
            .map {
                PortfolioAlert(
                    AlertKind.MATURITY_SOON,
                    "${it.name} vence em ${it.dueDate}",
                    it.issuer,
                    it.gross,
                    listOf(it.investmentId),
                )
            }

    private fun lossAlerts(): List<PortfolioAlert> =
        positions
            .filter { it.grossGain.signum() < 0 }
            .map {
                PortfolioAlert(
                    AlertKind.POSITION_AT_LOSS,
                    "${it.name} está ${percent(it.grossReturn.abs())} abaixo do custo de compra",
                    it.issuer,
                    it.grossGain,
                    listOf(it.investmentId),
                )
            }

    private fun <K> slices(
        groups: Map<K, List<InvestmentPosition>>,
        naming: (K) -> Pair<String, String>,
    ): List<Slice> =
        groups
            .map { (k, list) ->
                val (key, label) = naming(k)
                val amount = list.sumOf { it.gross }
                Slice(key, label, amount, ratio(amount, gross))
            }.sortedByDescending { it.amount }

    companion object {
        /** Limite do FGC por CPF, por instituição ou conglomerado. */
        val FGC_LIMIT = BigDecimal("250000.00")
        val ISSUER_CONCENTRATION_LIMIT = BigDecimal("0.20")
        val REBALANCE_TOLERANCE = BigDecimal("0.05")
        const val MATURITY_WINDOW_DAYS = 30L
        private val DAILY_LIQUIDITY = setOf(InvestmentProduct.TESOURO_DIRETO, InvestmentProduct.FUNDOS, InvestmentProduct.RENDA_VARIAVEL)

        fun money(v: BigDecimal): String =
            java.text.NumberFormat
                .getNumberInstance(java.util.Locale.of("pt", "BR"))
                .apply {
                    minimumFractionDigits = 2
                    maximumFractionDigits = 2
                }.format(v)

        fun percent(v: BigDecimal): String = "${v.movePointRight(2).setScale(1, RoundingMode.HALF_EVEN).toPlainString().replace('.', ',')}%"
    }
}
