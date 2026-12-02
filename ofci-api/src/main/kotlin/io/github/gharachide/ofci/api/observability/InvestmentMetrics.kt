package io.github.gharachide.ofci.api.observability

import io.github.gharachide.ofci.core.application.port.InvestmentEvents
import io.github.gharachide.ofci.core.application.usecase.ConsolidatePortfolio
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Métricas da consolidação de investimentos. Nada de valores por usuário em rótulo: só o resultado
 * da consolidação, a situação de cada instituição e os tipos de alerta encontrados.
 */
@Component
class MicrometerInvestmentEvents(
    private val registry: MeterRegistry,
) : InvestmentEvents {
    private val audit = LoggerFactory.getLogger("ofci.audit")

    override fun consolidated(result: ConsolidatePortfolio.Result) {
        val outcome =
            when {
                result.sources.isEmpty() -> "empty"
                result.complete -> "complete"
                result.sources.any { it.status == ConsolidatePortfolio.SourceStatus.OK } -> "partial"
                else -> "failed"
            }
        registry.counter("ofci.investments.consolidations", "outcome", outcome).increment()
        result.sources.forEach {
            registry.counter("ofci.investments.sources", "institution", it.institutionId.value, "status", it.status.name).increment()
        }
        result.analysis.alerts.forEach {
            registry.counter("ofci.investments.alerts", "kind", it.kind.name, "severity", it.kind.severity.name).increment()
        }
        DistributionSummary
            .builder("ofci.investments.positions")
            .description("Posições por consolidação")
            .register(registry)
            .record(
                result.analysis.positions.size
                    .toDouble(),
            )
        audit.info(
            "Carteira consolidada: {} instituições, {} posições, resultado {}, alertas {}",
            result.sources.size,
            result.analysis.positions.size,
            outcome,
            result.analysis.alerts.map { it.kind.name },
        )
    }
}
