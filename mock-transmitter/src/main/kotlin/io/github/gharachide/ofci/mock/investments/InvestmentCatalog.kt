package io.github.gharachide.ofci.mock.investments

import io.github.gharachide.ofci.mock.config.Bank
import io.github.gharachide.ofci.mock.payments.PaymentEngine
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

/** As cinco famílias de API de investimentos, com a permissão e o escopo de cada uma. */
enum class Product(
    val api: String,
    val permission: String,
) {
    BANK_FIXED_INCOMES("bank-fixed-incomes", "BANK_FIXED_INCOMES_READ"),
    CREDIT_FIXED_INCOMES("credit-fixed-incomes", "CREDIT_FIXED_INCOMES_READ"),
    TREASURE_TITLES("treasure-titles", "TREASURE_TITLES_READ"),
    FUNDS("funds", "FUNDS_READ"),
    VARIABLE_INCOMES("variable-incomes", "VARIABLE_INCOMES_READ"),
    ;

    companion object {
        fun of(api: String): Product? = entries.firstOrNull { it.api == api }
    }
}

/**
 * Uma posição de investimento do banco simulado. Emissores, fundos e tickers são fictícios; as taxas
 * de mercado são premissas fixas da simulação (CDI, Selic e IPCA abaixo), não dados reais.
 */
data class Holding(
    val key: String,
    val product: Product,
    val investmentType: String,
    val name: String,
    val issuerName: String,
    val issuerCnpj: String?,
    val indexer: String,
    /** % do CDI para pós-fixados em CDI; taxa a.a. para prefixados; spread a.a. para IPCA+. */
    val rate: BigDecimal?,
    val purchaseDate: LocalDate,
    val dueDate: LocalDate?,
    val quantity: BigDecimal,
    val purchaseUnitPrice: BigDecimal,
    /** Fundos e ações: retorno anual simulado da cota, ou preço de fechamento fixo da ação. */
    val fundAnnualReturn: Double? = null,
    val closingPrice: BigDecimal? = null,
) {
    val invested: BigDecimal get() = (quantity * purchaseUnitPrice).setScale(2, RoundingMode.HALF_EVEN)
}

data class Valuation(
    val referenceDate: LocalDate,
    val updatedUnitPrice: BigDecimal,
    val gross: BigDecimal,
    val net: BigDecimal,
    val incomeTax: BigDecimal,
    val financialTransactionTax: BigDecimal,
)

@Component
class InvestmentCatalog(
    private val engine: PaymentEngine,
) {
    /** Bancos com as APIs de investimentos "fora do ar" (falha injetável para a demo e os testes). */
    val unavailable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun holdings(bank: Bank): List<Holding> = PORTFOLIOS[bank.id].orEmpty()

    fun investmentId(
        bank: Bank,
        cpf: String,
        holding: Holding,
    ): String = UUID.nameUUIDFromBytes("${bank.id}:$cpf:${holding.key}".toByteArray()).toString()

    fun today(): LocalDate = engine.today()

    fun value(holding: Holding): Valuation {
        val today = today()
        val days = ChronoUnit.DAYS.between(holding.purchaseDate, today).coerceAtLeast(0)
        val years = days / 365.0
        val gross =
            when (holding.product) {
                Product.VARIABLE_INCOMES -> holding.quantity * holding.closingPrice!!
                Product.FUNDS -> holding.invested * factor((1 + holding.fundAnnualReturn!!).pow(years))
                else -> holding.invested * factor((1 + annualRate(holding)).pow(years))
            }.setScale(2, RoundingMode.HALF_EVEN)
        val gain = (gross - holding.invested).max(BigDecimal.ZERO)
        val iof = (gain * iofRate(days)).setScale(2, RoundingMode.HALF_EVEN)
        val incomeTax = ((gain - iof) * incomeTaxRate(holding, days)).setScale(2, RoundingMode.HALF_EVEN)
        return Valuation(
            referenceDate = today,
            updatedUnitPrice = gross.divide(holding.quantity, MathContext.DECIMAL64).setScale(8, RoundingMode.HALF_EVEN),
            gross = gross,
            net = gross - incomeTax - iof,
            incomeTax = incomeTax,
            financialTransactionTax = iof,
        )
    }

    private fun factor(d: Double) = BigDecimal(d, MathContext.DECIMAL64)

    private fun annualRate(h: Holding): Double {
        val rate = h.rate?.toDouble() ?: 0.0
        return when (h.indexer) {
            "CDI" -> CDI * rate
            "SELIC" -> SELIC + rate
            "IPCA" -> (1 + IPCA) * (1 + rate) - 1
            "PRE_FIXADO" -> rate
            else -> 0.0
        }
    }

    companion object {
        // Premissas da simulação (a.a.). Não são cotações reais.
        const val CDI = 0.1115
        const val SELIC = 0.1125
        const val IPCA = 0.046

        /** LCI, LCA, CRI e CRA são isentos para pessoa física; ação só paga IR na venda. */
        private val EXEMPT = setOf("LCI", "LCA", "CRI", "CRA", "ACAO")

        /** Tabela regressiva da renda fixa; fundos de ações pagam 15% no resgate. */
        fun incomeTaxRate(
            h: Holding,
            days: Long,
        ): BigDecimal =
            when {
                h.investmentType in EXEMPT -> BigDecimal.ZERO
                h.investmentType == "FIA" -> BigDecimal("0.15")
                days <= 180 -> BigDecimal("0.225")
                days <= 360 -> BigDecimal("0.20")
                days <= 720 -> BigDecimal("0.175")
                else -> BigDecimal("0.15")
            }

        /** IOF regressivo nos primeiros 30 dias (aproximação linear da tabela). */
        fun iofRate(days: Long): BigDecimal =
            if (days >= 30) BigDecimal.ZERO else BigDecimal(30 - days).divide(BigDecimal(30), 4, RoundingMode.HALF_EVEN)

        private fun d(s: String) = LocalDate.parse(s)

        private fun n(s: String) = BigDecimal(s)

        private const val BANCO_C = "Banco C S.A."
        private const val BANCO_C_CNPJ = "44555666000164"

        /**
         * A carteira de exemplo é a mesma para qualquer CPF. A história: o investidor comprou CDB do
         * mesmo emissor (Banco C) pelo Banco A e pela plataforma do Banco B. Cada banco
         * vê menos de R$ 250 mil; somado, passa do limite do FGC.
         */
        val PORTFOLIOS: Map<String, List<Holding>> =
            mapOf(
                "banco-a" to
                    listOf(
                        Holding(
                            "cdb-a",
                            Product.BANK_FIXED_INCOMES,
                            "CDB",
                            "CDB Banco A 105% CDI",
                            "Banco A S.A.",
                            "11222333000181",
                            "CDI",
                            n("1.05"),
                            d("2025-03-10"),
                            d("2027-03-10"),
                            n("60"),
                            n("1000"),
                        ),
                        Holding(
                            "cdb-c",
                            Product.BANK_FIXED_INCOMES,
                            "CDB",
                            "CDB Banco C 120% CDI",
                            BANCO_C,
                            BANCO_C_CNPJ,
                            "CDI",
                            n("1.20"),
                            d("2025-06-02"),
                            d("2028-06-02"),
                            n("150"),
                            n("1000"),
                        ),
                        Holding(
                            "lci-a",
                            Product.BANK_FIXED_INCOMES,
                            "LCI",
                            "LCI Banco A 92% CDI",
                            "Banco A S.A.",
                            "11222333000181",
                            "CDI",
                            n("0.92"),
                            d("2026-01-15"),
                            d("2026-12-20"),
                            n("40"),
                            n("1000"),
                        ),
                        Holding(
                            "tesouro-selic",
                            Product.TREASURE_TITLES,
                            "TESOURO_SELIC",
                            "Tesouro Selic 2029",
                            "Tesouro Nacional",
                            null,
                            "SELIC",
                            n("0.0005"),
                            d("2024-08-01"),
                            d("2029-03-01"),
                            n("3.5"),
                            n("14285.71"),
                        ),
                        Holding(
                            "fundo-credito",
                            Product.FUNDS,
                            "FIM",
                            "Fundo A Crédito Privado FIC FIM",
                            "Gestora A",
                            "55666777000155",
                            "NAO_SE_APLICA",
                            null,
                            d("2025-09-01"),
                            null,
                            n("2500"),
                            n("12"),
                            fundAnnualReturn = 0.118,
                        ),
                    ),
                "banco-b" to
                    listOf(
                        Holding(
                            "cdb-c-pre",
                            Product.BANK_FIXED_INCOMES,
                            "CDB",
                            "CDB Banco C 13,2% a.a.",
                            BANCO_C,
                            BANCO_C_CNPJ,
                            "PRE_FIXADO",
                            n("0.132"),
                            d("2026-02-20"),
                            d("2029-02-20"),
                            n("110"),
                            n("1000"),
                        ),
                        Holding(
                            "debenture-d",
                            Product.CREDIT_FIXED_INCOMES,
                            "DEBENTURE",
                            "Debênture Empresa D IPCA+6,8%",
                            "Empresa D S.A.",
                            "66777888000146",
                            "IPCA",
                            n("0.068"),
                            d("2025-11-05"),
                            d("2031-11-05"),
                            n("45"),
                            n("1000"),
                        ),
                        Holding(
                            "cra-e",
                            Product.CREDIT_FIXED_INCOMES,
                            "CRA",
                            "CRA Securitizadora E IPCA+7,1%",
                            "Securitizadora E S.A.",
                            "77888999000137",
                            "IPCA",
                            n("0.071"),
                            d("2026-04-10"),
                            d("2030-04-10"),
                            n("25"),
                            n("1000"),
                        ),
                        Holding(
                            "tesouro-ipca",
                            Product.TREASURE_TITLES,
                            "TESOURO_IPCA",
                            "Tesouro IPCA+ 2035",
                            "Tesouro Nacional",
                            null,
                            "IPCA",
                            n("0.0712"),
                            d("2025-05-12"),
                            d("2035-05-15"),
                            n("10"),
                            n("3500"),
                        ),
                        Holding(
                            "acao-d",
                            Product.VARIABLE_INCOMES,
                            "ACAO",
                            "EMPRD3 (Empresa D ON)",
                            "Empresa D S.A.",
                            "66777888000146",
                            "NAO_SE_APLICA",
                            null,
                            d("2025-07-14"),
                            null,
                            n("800"),
                            n("18.90"),
                            closingPrice = n("22.40"),
                        ),
                        Holding(
                            "acao-c",
                            Product.VARIABLE_INCOMES,
                            "ACAO",
                            "BANCC4 (Banco C PN)",
                            BANCO_C,
                            BANCO_C_CNPJ,
                            "NAO_SE_APLICA",
                            null,
                            d("2025-10-01"),
                            null,
                            n("1500"),
                            n("11.30"),
                            closingPrice = n("9.80"),
                        ),
                        Holding(
                            "fundo-acoes",
                            Product.FUNDS,
                            "FIA",
                            "Fundo B Ações FIA",
                            "Gestora B",
                            "88999000000128",
                            "NAO_SE_APLICA",
                            null,
                            d("2025-12-01"),
                            null,
                            n("10000"),
                            n("2"),
                            fundAnnualReturn = 0.064,
                        ),
                    ),
            )
    }
}
