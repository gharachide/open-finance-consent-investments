package io.github.gharachide.ofci.api.ofb

import io.github.gharachide.ofci.core.application.port.InvestmentsGateway
import io.github.gharachide.ofci.core.application.usecase.ConsentRejectedAtTransmitterException
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.investment.Indexer
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct
import io.github.gharachide.ofci.core.domain.investment.Issuer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

data class AmountDto(
    val amount: String,
    val currency: String = "BRL",
) {
    fun value() = BigDecimal(amount)
}

data class InvestmentSummaryDto(
    val brandName: String,
    val companyCnpj: String,
    val investmentType: String,
    val investmentId: String,
)

data class RemunerationDto(
    val indexer: String,
    val preFixedRate: String? = null,
    val postFixedIndexerPercentage: String? = null,
)

data class InvestmentDetailDto(
    val investmentId: String,
    val investmentType: String,
    val productName: String,
    val issuerInstitutionCnpjNumber: String? = null,
    val issuerName: String,
    val remuneration: RemunerationDto,
    val purchaseDate: String,
    val dueDate: String? = null,
)

data class InvestmentBalanceDto(
    val referenceDate: String,
    val quantity: String,
    val purchaseUnitPrice: AmountDto,
    val grossAmount: AmountDto,
    val netAmount: AmountDto,
    val incomeTax: AmountDto,
    val financialTransactionTax: AmountDto,
    val blockedBalance: AmountDto,
)

/**
 * As APIs de investimentos: para cada produto permitido, lista todas as páginas e busca detalhe e
 * saldo de cada investimento em paralelo (com limite, para não martelar a instituição).
 */
@Component
class OfbInvestmentsGateway(
    private val client: OfbClient,
    private val tokens: CertificateBoundTokens,
) : InvestmentsGateway {
    override suspend fun positions(
        institution: Institution,
        consent: Consent,
        products: List<InvestmentProduct>,
    ): List<InvestmentPosition> =
        try {
            val token = tokens.forConsent(institution, consent)
            val limit = Semaphore(MAX_PARALLEL_CALLS)
            coroutineScope {
                products
                    .flatMap { product -> list(institution, product, token).map { product to it } }
                    .map { (product, summary) -> async { limit.withPermit { position(institution, product, summary, token) } } }
                    .awaitAll()
            }
        } catch (e: TransmitterException) {
            // 401 numa API de dados: token invalidado ou consentimento encerrado. O caso de uso confirma via GET /consents.
            if (e.status == 401) throw ConsentRejectedAtTransmitterException(e.message ?: "", e)
            throw e
        }

    private suspend fun list(
        institution: Institution,
        product: InvestmentProduct,
        token: String,
    ): List<InvestmentSummaryDto> {
        val all = mutableListOf<InvestmentSummaryDto>()
        var url: String? = "${base(institution, product)}?page=1&page-size=100"
        while (url != null) {
            val page =
                client.exchange<OfbResponse<List<InvestmentSummaryDto>>>(institution, "${product.api}:list", HttpMethod.GET, url, token)!!
            all += page.data
            url = page.links?.next?.takeIf { page.data.isNotEmpty() }
        }
        return all
    }

    private suspend fun position(
        institution: Institution,
        product: InvestmentProduct,
        summary: InvestmentSummaryDto,
        token: String,
    ): InvestmentPosition =
        coroutineScope {
            val url = "${base(institution, product)}/${summary.investmentId}"
            val detail =
                async {
                    client
                        .exchange<OfbResponse<InvestmentDetailDto>>(
                            institution,
                            "${product.api}:get",
                            HttpMethod.GET,
                            url,
                            token,
                        )!!
                        .data
                }
            val balance =
                async {
                    client
                        .exchange<OfbResponse<InvestmentBalanceDto>>(
                            institution,
                            "${product.api}:balances",
                            HttpMethod.GET,
                            "$url/balances",
                            token,
                        )!!
                        .data
                }
            toPosition(institution, product, detail.await(), balance.await())
        }

    private fun toPosition(
        institution: Institution,
        product: InvestmentProduct,
        d: InvestmentDetailDto,
        b: InvestmentBalanceDto,
    ): InvestmentPosition {
        val indexer = Indexer.entries.firstOrNull { it.name == d.remuneration.indexer } ?: Indexer.NAO_SE_APLICA
        return InvestmentPosition(
            institutionId = institution.id,
            investmentId = d.investmentId,
            product = product,
            investmentType = d.investmentType,
            name = d.productName,
            issuer = Issuer(d.issuerName, d.issuerInstitutionCnpjNumber),
            indexer = indexer,
            rateDescription = rate(indexer, d.remuneration),
            purchaseDate = LocalDate.parse(d.purchaseDate),
            dueDate = d.dueDate?.let(LocalDate::parse),
            invested = (BigDecimal(b.quantity) * b.purchaseUnitPrice.value()).setScale(2, RoundingMode.HALF_EVEN),
            gross = b.grossAmount.value(),
            net = b.netAmount.value(),
            incomeTax = b.incomeTax.value(),
            otherTaxes = b.financialTransactionTax.value(),
            blocked = b.blockedBalance.value(),
        )
    }

    private fun rate(
        indexer: Indexer,
        r: RemunerationDto,
    ): String? {
        fun pct(s: String) =
            BigDecimal(s)
                .movePointRight(2)
                .stripTrailingZeros()
                .toPlainString()
                .replace('.', ',') + "%"
        return when (indexer) {
            Indexer.CDI -> r.postFixedIndexerPercentage?.let { "${pct(it)} do CDI" }
            Indexer.PRE_FIXADO -> r.preFixedRate?.let { "${pct(it)} a.a." }
            Indexer.IPCA -> r.preFixedRate?.let { "IPCA + ${pct(it)}" }
            Indexer.SELIC -> r.preFixedRate?.let { "Selic + ${pct(it)}" }
            Indexer.NAO_SE_APLICA -> null
        }
    }

    private fun base(
        institution: Institution,
        product: InvestmentProduct,
    ) = "${institution.apiBaseUrl}/${product.api}/v1/investments"

    private companion object {
        const val MAX_PARALLEL_CALLS = 6
    }
}
