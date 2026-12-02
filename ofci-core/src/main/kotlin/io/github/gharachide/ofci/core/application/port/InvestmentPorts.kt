package io.github.gharachide.ofci.core.application.port

import io.github.gharachide.ofci.core.application.usecase.ConsolidatePortfolio
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct

/**
 * As APIs de investimentos de uma instituição: lista, detalhe e saldo de cada produto que o
 * consentimento permite ler. Um 401 vira `ConsentRejectedAtTransmitterException`, como nas contas.
 */
interface InvestmentsGateway {
    suspend fun positions(
        institution: Institution,
        consent: Consent,
        products: List<InvestmentProduct>,
    ): List<InvestmentPosition>
}

/** Resultado de cada consolidação, para métricas e auditoria. */
fun interface InvestmentEvents {
    fun consolidated(result: ConsolidatePortfolio.Result)

    companion object {
        val None = InvestmentEvents { }
    }
}
