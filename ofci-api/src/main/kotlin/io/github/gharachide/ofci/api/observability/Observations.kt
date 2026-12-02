package io.github.gharachide.ofci.api.observability

import io.micrometer.core.instrument.kotlin.asContextElement
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import reactor.util.context.Context

/**
 * Executa um bloco suspenso dentro de uma Observation do Micrometer.
 *
 * Uma única Observation gera ao mesmo tempo o timer (Prometheus) e o span (Tempo). O
 * contexto é propagado de duas formas: como elemento de coroutine, para que logs e spans
 * filhos enxerguem o trace ao retomar em outra thread, e como ReactorContext, que é de onde
 * o WebClient tira o span pai.
 */
suspend fun <T> ObservationRegistry.observeSuspending(
    name: String,
    contextualName: String,
    lowCardinality: Map<String, String> = emptyMap(),
    highCardinality: Map<String, String> = emptyMap(),
    outcome: (Result<T>) -> String = { if (it.isSuccess) "success" else "error" },
    block: suspend () -> T,
): T {
    val observation =
        Observation
            .createNotStarted(name, this)
            .contextualName(contextualName)
            .parentObservation(currentObservation)
            .apply { lowCardinality.forEach { (k, v) -> lowCardinalityKeyValue(k, v) } }
            .apply { highCardinality.forEach { (k, v) -> highCardinalityKeyValue(k, v) } }
            .start()
    val coroutineElement = observation.openScope().use { asContextElement() }
    val result =
        runCatching {
            withContext(coroutineElement + ReactorContext(Context.of(ObservationThreadLocalAccessor.KEY, observation)) + MDCContext()) {
                block()
            }
        }
    observation.lowCardinalityKeyValue("outcome", outcome(result))
    result.exceptionOrNull()?.let(observation::error)
    observation.stop()
    return result.getOrThrow()
}

/** Para pontos de entrada (controllers): leva a observation da requisição HTTP e o MDC para dentro das coroutines. */
suspend fun <T> ObservationRegistry.withRequestContext(block: suspend () -> T): T =
    withContext(asContextElement() + MDCContext()) { block() }
