package io.github.gharachide.ofci.core.application.usecase

import io.github.gharachide.ofci.core.application.port.InvestmentEvents
import io.github.gharachide.ofci.core.application.port.InvestmentsGateway
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.investment.InvestmentPosition
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct
import io.github.gharachide.ofci.core.domain.investment.PortfolioAnalysis
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.ZoneOffset

/**
 * Consolida a carteira de investimentos do usuário em todas as instituições onde ele autorizou
 * o compartilhamento. As instituições são lidas em paralelo; uma que falhe não derruba as outras:
 * o resultado diz de onde veio cada posição e o que ficou de fora.
 */
class ConsolidatePortfolio(
    private val ctx: ConsentContext,
    private val gateway: InvestmentsGateway,
    private val sync: SyncConsents,
    private val events: InvestmentEvents = InvestmentEvents.None,
) {
    enum class SourceStatus { OK, UNAVAILABLE, CONSENT_ENDED }

    data class Source(
        val institutionId: InstitutionId,
        val consentId: ConsentId,
        val products: List<InvestmentProduct>,
        val status: SourceStatus,
        val positions: Int,
        val detail: String? = null,
    )

    data class Result(
        val analysis: PortfolioAnalysis,
        val sources: List<Source>,
    ) {
        val complete: Boolean get() = sources.isNotEmpty() && sources.all { it.status == SourceStatus.OK }
    }

    suspend operator fun invoke(owner: Cpf): Result {
        // Um consentimento ativo com alguma permissão de investimentos por instituição (o mais recente).
        val eligible =
            ctx.consents
                .findByOwner(owner)
                .map { ctx.refreshed(it) }
                .filter { it.status == ConsentStatus.AUTHORISED && InvestmentProduct.readableWith(it.permissions).isNotEmpty() }
                .groupBy { it.institutionId }
                .map { (_, list) -> list.maxBy { it.createdAt } }

        val fetched = coroutineScope { eligible.map { async { fetch(it) } }.awaitAll() }
        val result =
            Result(
                PortfolioAnalysis(fetched.flatMap { it.second }, ctx.now().atOffset(ZoneOffset.UTC).toLocalDate()),
                fetched.map { it.first },
            )
        events.consolidated(result)
        return result
    }

    private suspend fun fetch(consent: Consent): Pair<Source, List<InvestmentPosition>> {
        val products = InvestmentProduct.readableWith(consent.permissions)

        fun source(
            status: SourceStatus,
            count: Int = 0,
            detail: String? = null,
        ) = Source(consent.institutionId, consent.id, products, status, count, detail)

        return try {
            val positions =
                ctx.telemetry.span("investments.fetch", mapOf("institution" to consent.institutionId.value)) {
                    gateway.positions(ctx.institution(consent.institutionId), consent, products)
                }
            source(SourceStatus.OK, positions.size) to positions
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConsentRejectedAtTransmitterException) {
            // O banco recusou o token: confirma no GET /consents se o compartilhamento acabou lá.
            val synced = sync.syncOne(consent)
            if (synced.status == ConsentStatus.AUTHORISED) {
                source(SourceStatus.UNAVAILABLE, detail = "A instituição recusou o acesso: ${e.message}") to emptyList()
            } else {
                source(SourceStatus.CONSENT_ENDED, detail = "Consentimento encerrado na instituição (${synced.rejection?.reason})") to
                    emptyList()
            }
        } catch (e: Exception) {
            source(SourceStatus.UNAVAILABLE, detail = e.message) to emptyList()
        }
    }
}
