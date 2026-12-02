package io.github.gharachide.ofci.core.domain.investment

import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * As cinco APIs de investimentos do Open Finance Brasil (fase 4). Cada uma tem a própria permissão
 * no consentimento e o próprio escopo OAuth, e responde em `/{api}/v1/investments`.
 */
enum class InvestmentProduct(
    val label: String,
    val api: String,
    val permission: Permission,
) {
    RENDA_FIXA_BANCARIA("Renda fixa bancária", "bank-fixed-incomes", Permission.BANK_FIXED_INCOMES_READ),
    RENDA_FIXA_CREDITO("Crédito privado", "credit-fixed-incomes", Permission.CREDIT_FIXED_INCOMES_READ),
    TESOURO_DIRETO("Tesouro Direto", "treasure-titles", Permission.TREASURE_TITLES_READ),
    FUNDOS("Fundos de investimento", "funds", Permission.FUNDS_READ),
    RENDA_VARIAVEL("Renda variável", "variable-incomes", Permission.VARIABLE_INCOMES_READ),
    ;

    /** Escopo OAuth com o mesmo nome da API, como na especificação. */
    val scope: String get() = api

    companion object {
        fun readableWith(permissions: Set<Permission>): List<InvestmentProduct> = entries.filter { it.permission in permissions }
    }
}

enum class Indexer(
    val label: String,
) {
    CDI("CDI"),
    SELIC("Selic"),
    IPCA("IPCA"),
    PRE_FIXADO("Prefixado"),
    NAO_SE_APLICA("Sem indexador"),
}

/** Quem deve o dinheiro: o risco de crédito é do emissor, não da instituição onde o título foi comprado. */
data class Issuer(
    val name: String,
    val cnpj: String?,
) {
    /** O Tesouro Nacional é risco soberano: fica fora da conta de concentração por emissor. */
    val isSovereign: Boolean get() = cnpj == null
    val key: String get() = cnpj ?: name
}

/**
 * Uma posição lida de uma instituição. Os valores vêm da API de saldos; [invested] é o custo de
 * aquisição (preço unitário de compra × quantidade).
 */
data class InvestmentPosition(
    val institutionId: InstitutionId,
    val investmentId: String,
    val product: InvestmentProduct,
    /** Tipo na nomenclatura da especificação: CDB, LCI, DEBENTURE, CRA, TESOURO_SELIC, FIM, ACAO... */
    val investmentType: String,
    val name: String,
    val issuer: Issuer,
    val indexer: Indexer,
    val rateDescription: String?,
    val purchaseDate: LocalDate,
    val dueDate: LocalDate?,
    val invested: BigDecimal,
    val gross: BigDecimal,
    val net: BigDecimal,
    val incomeTax: BigDecimal,
    val otherTaxes: BigDecimal,
    val blocked: BigDecimal = BigDecimal.ZERO,
) {
    init {
        require(invested > BigDecimal.ZERO) { "Custo de aquisição deve ser positivo" }
        require(gross >= BigDecimal.ZERO && net >= BigDecimal.ZERO) { "Saldos não podem ser negativos" }
    }

    val grossGain: BigDecimal get() = gross - invested
    val netGain: BigDecimal get() = net - invested
    val grossReturn: BigDecimal get() = ratio(grossGain, invested)

    /**
     * Coberto pelo FGC: depósitos e letras emitidos por instituições financeiras (CDB, RDB, LCI, LCA, LC).
     * Debêntures, CRI, CRA, fundos, ações e Tesouro não têm essa garantia.
     */
    val fgcCovered: Boolean get() = product == InvestmentProduct.RENDA_FIXA_BANCARIA && investmentType in FGC_COVERED_TYPES

    /** Retorno anualizado desde a compra, para comparar posições compradas em datas diferentes. */
    fun annualizedReturn(asOf: LocalDate): BigDecimal? {
        val days =
            java.time.temporal.ChronoUnit.DAYS
                .between(purchaseDate, asOf)
        if (days < 30) return null
        val factor = gross.toDouble() / invested.toDouble()
        return BigDecimal(Math.pow(factor, 365.0 / days) - 1).setScale(4, RoundingMode.HALF_EVEN)
    }

    companion object {
        val FGC_COVERED_TYPES = setOf("CDB", "RDB", "LCI", "LCA", "LC")
    }
}

internal fun ratio(
    part: BigDecimal,
    total: BigDecimal,
): BigDecimal = if (total.signum() == 0) BigDecimal.ZERO else part.divide(total, 4, RoundingMode.HALF_EVEN)
