package io.github.gharachide.ofci.core.application

import io.github.gharachide.ofci.core.Fixtures
import io.github.gharachide.ofci.core.application.port.ConsentEvents
import io.github.gharachide.ofci.core.application.port.ConsentGateway
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.InvestmentEvents
import io.github.gharachide.ofci.core.application.port.InvestmentsGateway
import io.github.gharachide.ofci.core.application.port.RemoteConsent
import io.github.gharachide.ofci.core.application.usecase.ConsentContext
import io.github.gharachide.ofci.core.application.usecase.ConsentRejectedAtTransmitterException
import io.github.gharachide.ofci.core.application.usecase.ConsolidatePortfolio
import io.github.gharachide.ofci.core.application.usecase.ConsolidatePortfolio.SourceStatus
import io.github.gharachide.ofci.core.application.usecase.SyncConsents
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.consent.RejectedBy
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.investment.Indexer
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct
import io.github.gharachide.ofci.core.domain.investment.Issuer
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class InvestmentUseCasesTest {
    private val bankA = Fixtures.institution("banco-a")
    private val bankB = Fixtures.institution("banco-b")
    private val directory =
        object : InstitutionDirectory {
            override fun all() = listOf(bankA, bankB)

            override fun find(id: InstitutionId) = all().firstOrNull { it.id == id }
        }
    private val consentGateway = mockk<ConsentGateway>()
    private val consents = InMemoryConsentRepository()
    private val ctx =
        ConsentContext(
            directory,
            consentGateway,
            consents,
            InMemoryAuthorizationSessionRepository(),
            InMemoryTokenVault(),
            ConsentEvents { _, _ -> },
            Fixtures.clock,
        )
    private val behaviour = mutableMapOf<String, suspend () -> List<InvestmentPosition>>()
    private val asked = mutableMapOf<String, List<InvestmentProduct>>()
    private val gateway =
        object : InvestmentsGateway {
            override suspend fun positions(
                institution: Institution,
                consent: Consent,
                products: List<InvestmentProduct>,
            ): List<InvestmentPosition> {
                asked[institution.id.value] = products
                return behaviour.getValue(institution.id.value)()
            }
        }
    private val results = mutableListOf<ConsolidatePortfolio.Result>()
    private val consolidate = ConsolidatePortfolio(ctx, gateway, SyncConsents(ctx), InvestmentEvents { results += it })

    private fun authorised(
        institution: String,
        groups: Set<DataGroup> = setOf(DataGroup.INVESTIMENTOS),
    ): Consent = consents.save(Fixtures.consent(institution, groups).authorise(Fixtures.NOW))

    private fun cdb(
        institution: String,
        amount: String,
    ) = InvestmentPosition(
        InstitutionId(institution),
        "cdb-$institution",
        InvestmentProduct.RENDA_FIXA_BANCARIA,
        "CDB",
        "CDB Banco C",
        Issuer("Banco C S.A.", "44555666000164"),
        Indexer.CDI,
        "120% do CDI",
        LocalDate.parse("2025-06-02"),
        LocalDate.parse("2028-06-02"),
        BigDecimal(amount),
        BigDecimal(amount),
        BigDecimal(amount),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
    )

    @Test
    fun `consolida as duas instituicoes e so le os produtos que o consentimento permite`() =
        runTest {
            authorised("banco-a")
            authorised("banco-b")
            authorised("banco-b", setOf(DataGroup.CONTAS)) // sem investimentos: ignorado
            behaviour["banco-a"] = { listOf(cdb("banco-a", "180000.00")) }
            behaviour["banco-b"] = { listOf(cdb("banco-b", "120000.00")) }

            val result = consolidate(Fixtures.owner)

            result.complete shouldBe true
            result.analysis.gross shouldBe BigDecimal("300000.00")
            result.analysis.alerts.map { it.kind.name } shouldBe listOf("FGC_LIMIT_EXCEEDED", "ISSUER_CONCENTRATION")
            asked.getValue("banco-a") shouldBe InvestmentProduct.entries
            results.single() shouldBe result
        }

    @Test
    fun `uma instituicao fora do ar nao derruba a carteira - resultado parcial com a origem de cada posicao`() =
        runTest {
            authorised("banco-a")
            authorised("banco-b")
            behaviour["banco-a"] = { listOf(cdb("banco-a", "180000.00")) }
            behaviour["banco-b"] = { throw IllegalStateException("HTTP 503 em funds:list") }

            val result = consolidate(Fixtures.owner)

            result.complete shouldBe false
            result.sources.map { it.institutionId.value to it.status } shouldContainExactlyInAnyOrder
                listOf("banco-a" to SourceStatus.OK, "banco-b" to SourceStatus.UNAVAILABLE)
            result.analysis.gross shouldBe BigDecimal("180000.00")
        }

    @Test
    fun `revogado no app do banco - 401, sincroniza e a instituicao sai da carteira`() =
        runTest {
            authorised("banco-a")
            val bankB = authorised("banco-b")
            behaviour["banco-a"] = { listOf(cdb("banco-a", "180000.00")) }
            behaviour["banco-b"] = { throw ConsentRejectedAtTransmitterException("401") }
            coEvery { consentGateway.fetchConsent(any(), bankB.externalId) } returns
                RemoteConsent(
                    bankB.externalId,
                    ConsentStatus.REJECTED,
                    bankB.permissions,
                    null,
                    Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER),
                )

            val result = consolidate(Fixtures.owner)

            result.sources.single { it.institutionId.value == "banco-b" }.status shouldBe SourceStatus.CONSENT_ENDED
            consents.findById(bankB.id)!!.status shouldBe ConsentStatus.REJECTED
            consolidate(Fixtures.owner).sources.map { it.institutionId.value } shouldBe listOf("banco-a")
        }

    @Test
    fun `sem consentimento de investimentos - carteira vazia, sem chamar ninguem`() =
        runTest {
            authorised("banco-a", setOf(DataGroup.CONTAS))
            val result = consolidate(Fixtures.owner)
            result.sources shouldBe emptyList()
            result.analysis.gross shouldBe BigDecimal.ZERO
            asked shouldBe emptyMap()
        }
}
