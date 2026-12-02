package io.github.gharachide.ofci.api.observability

import io.github.gharachide.ofci.core.application.port.Telemetry
import io.micrometer.observation.ObservationRegistry
import org.springframework.stereotype.Component

/**
 * Implementa os spans de negócio do núcleo como Observations (span no Tempo e timer no Prometheus).
 * O Prometheus exige o mesmo conjunto de rótulos em todas as séries de uma métrica, então os rótulos
 * do timer são fixos ([METRIC_TAGS], com "none" quando o passo não tem aquele atributo); o resto vai só para o span.
 */
@Component
class ObservationTelemetry(
    private val registry: ObservationRegistry,
) : Telemetry {
    override suspend fun <T> span(
        name: String,
        attributes: Map<String, String>,
        block: suspend () -> T,
    ): T =
        registry.observeSuspending(
            name = "ofci.aggregation.step",
            contextualName = name,
            lowCardinality = mapOf("step" to name) + METRIC_TAGS.associateWith { attributes[it] ?: "none" },
            highCardinality = attributes - METRIC_TAGS,
            block = block,
        )
}

private val METRIC_TAGS = setOf("institution", "kind")
