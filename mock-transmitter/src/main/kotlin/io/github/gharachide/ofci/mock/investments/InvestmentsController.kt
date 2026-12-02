package io.github.gharachide.ofci.mock.investments

import com.fasterxml.jackson.annotation.JsonInclude
import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.config.clientCertificate
import io.github.gharachide.ofci.mock.consent.MockConsent
import io.github.gharachide.ofci.mock.web.Amount
import io.github.gharachide.ofci.mock.web.Envelope
import io.github.gharachide.ofci.mock.web.OfbException
import io.github.gharachide.ofci.mock.web.paged
import io.github.gharachide.ofci.mock.web.single
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode

data class InvestmentSummary(
    val brandName: String,
    val companyCnpj: String,
    val investmentType: String,
    val investmentId: String,
)

data class Remuneration(
    val indexer: String,
    val preFixedRate: String?,
    val postFixedIndexerPercentage: String?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class InvestmentDetail(
    val investmentId: String,
    val investmentType: String,
    val productName: String,
    val issuerInstitutionCnpjNumber: String?,
    val issuerName: String,
    val remuneration: Remuneration,
    val purchaseDate: String,
    val dueDate: String?,
)

data class InvestmentBalance(
    val referenceDate: String,
    val quantity: String,
    val purchaseUnitPrice: Amount,
    val updatedUnitPrice: Amount,
    val grossAmount: Amount,
    val netAmount: Amount,
    val incomeTax: Amount,
    val financialTransactionTax: Amount,
    val blockedBalance: Amount,
)

/**
 * As cinco APIs de investimentos (`/{api}/v1/investments`, `/{id}` e `/{id}/balances`). Cada uma exige
 * o token do consentimento, vinculado ao certificado, com a permissão e o escopo daquele produto.
 */
@RestController
@RequestMapping("/{bankId}/open-banking/{api}/v1/investments")
class InvestmentsController(
    private val banks: Banks,
    private val tokens: Tokens,
    private val catalog: InvestmentCatalog,
    private val properties: MockProperties,
) {
    @GetMapping
    fun list(
        @PathVariable bankId: String,
        @PathVariable api: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam("page-size", defaultValue = "25") pageSize: Int,
        request: HttpServletRequest,
    ): Envelope<List<InvestmentSummary>> {
        val (product, consent) = authorize(bankId, api, authorization, request)
        val bank = banks.get(bankId)
        val items =
            catalog.holdings(bank).filter { it.product == product }.map {
                InvestmentSummary(bank.name, bank.cnpj, it.investmentType, catalog.investmentId(bank, consent.cpf, it))
            }
        return paged(items, base(bankId, api), page, pageSize)
    }

    @GetMapping("/{investmentId}")
    fun detail(
        @PathVariable bankId: String,
        @PathVariable api: String,
        @PathVariable investmentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): Envelope<InvestmentDetail> {
        val h = holding(bankId, api, investmentId, authorization, request)
        return single(
            InvestmentDetail(
                investmentId = investmentId,
                investmentType = h.investmentType,
                productName = h.name,
                issuerInstitutionCnpjNumber = h.issuerCnpj,
                issuerName = h.issuerName,
                remuneration =
                    Remuneration(
                        indexer = h.indexer,
                        preFixedRate = h.rate?.takeIf { h.indexer in setOf("PRE_FIXADO", "IPCA", "SELIC") }?.let(::rate),
                        postFixedIndexerPercentage = h.rate?.takeIf { h.indexer == "CDI" }?.let(::rate),
                    ),
                purchaseDate = h.purchaseDate.toString(),
                dueDate = h.dueDate?.toString(),
            ),
            "${base(bankId, api)}/$investmentId",
        )
    }

    @GetMapping("/{investmentId}/balances")
    fun balances(
        @PathVariable bankId: String,
        @PathVariable api: String,
        @PathVariable investmentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): Envelope<InvestmentBalance> {
        val h = holding(bankId, api, investmentId, authorization, request)
        val v = catalog.value(h)
        return single(
            InvestmentBalance(
                referenceDate = v.referenceDate.toString(),
                quantity = h.quantity.toPlainString(),
                purchaseUnitPrice = Amount(money(h.purchaseUnitPrice)),
                updatedUnitPrice = Amount(v.updatedUnitPrice.toPlainString()),
                grossAmount = Amount(money(v.gross)),
                netAmount = Amount(money(v.net)),
                incomeTax = Amount(money(v.incomeTax)),
                financialTransactionTax = Amount(money(v.financialTransactionTax)),
                blockedBalance = Amount("0.00"),
            ),
            "${base(bankId, api)}/$investmentId/balances",
        )
    }

    private fun authorize(
        bankId: String,
        api: String,
        authorization: String,
        request: HttpServletRequest,
    ): Pair<Product, MockConsent> {
        val product = Product.of(api) ?: throw OfbException(HttpStatus.NOT_FOUND, "NOT_FOUND", "API $api não existe")
        val consent = tokens.requireConsent(bankId, authorization, request.clientCertificate(), product.permission, product.api)
        if (bankId in catalog.unavailable) {
            throw OfbException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICO_INDISPONIVEL", "API de investimentos indisponível")
        }
        return product to consent
    }

    private fun holding(
        bankId: String,
        api: String,
        investmentId: String,
        authorization: String,
        request: HttpServletRequest,
    ): Holding {
        val (product, consent) = authorize(bankId, api, authorization, request)
        val bank = banks.get(bankId)
        return catalog.holdings(bank).firstOrNull { it.product == product && catalog.investmentId(bank, consent.cpf, it) == investmentId }
            ?: throw OfbException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Investimento $investmentId não encontrado")
    }

    private fun base(
        bankId: String,
        api: String,
    ) = "${properties.mtlsBaseUrl}/$bankId/open-banking/$api/v1/investments"

    private fun rate(r: BigDecimal) = r.setScale(4, RoundingMode.HALF_EVEN).toPlainString()

    private fun money(v: BigDecimal) = v.setScale(2, RoundingMode.HALF_EVEN).toPlainString()
}
