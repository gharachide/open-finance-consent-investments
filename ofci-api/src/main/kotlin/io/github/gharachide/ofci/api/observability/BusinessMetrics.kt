package io.github.gharachide.ofci.api.observability

import io.github.gharachide.ofci.api.persistence.JdbcAuthorizationSessionRepository
import io.github.gharachide.ofci.api.persistence.JdbcConsentRepository
import io.github.gharachide.ofci.core.application.port.ConsentEvents
import io.github.gharachide.ofci.core.application.usecase.SyncConsents
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentEvent
import io.github.gharachide.ofci.core.domain.consent.ConsentTransition
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/**
 * Cada transição do consentimento vira:
 * - métrica `ofci_consent_transitions_total{event, from, to, institution, reason, rejected_by}`;
 * - para AUTHORISED, o tempo que o usuário levou na tela do banco (`ofci_consent_time_to_authorise_seconds`);
 * - uma linha de auditoria no logger `ofci.audit`, que no Loki fica ligada ao trace.
 */
@Component
class MicrometerConsentEvents(
    private val registry: MeterRegistry,
) : ConsentEvents {
    private val audit = LoggerFactory.getLogger("ofci.audit")

    override fun transitioned(
        consent: Consent,
        transition: ConsentTransition,
    ) {
        Counter
            .builder("ofci.consent.transitions")
            .description("Transições da máquina de estados do consentimento")
            .tags(
                Tags.of(
                    "event",
                    transition.event.name,
                    "from",
                    transition.from?.name ?: "NONE",
                    "to",
                    transition.to.name,
                    "institution",
                    consent.institutionId.value,
                    "reason",
                    transition.rejection?.reason?.name ?: "NONE",
                    "rejected_by",
                    transition.rejection?.rejectedBy?.name ?: "NONE",
                ),
            ).register(registry)
            .increment()

        if (transition.event == ConsentEvent.AUTHORISED) {
            Timer
                .builder("ofci.consent.time_to_authorise")
                .description("Tempo entre criar o consentimento e o usuário autorizar na transmissora")
                .tag("institution", consent.institutionId.value)
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(5))
                .register(registry)
                .record(Duration.between(consent.createdAt, transition.at))
        }

        MDC.putCloseable("consentId", consent.id.toString()).use {
            audit.info(
                "consent.transition event={} from={} to={} consentId={} institution={} owner={} reason={} rejectedBy={} sequence={}",
                transition.event,
                transition.from,
                transition.to,
                consent.id,
                consent.institutionId,
                consent.owner,
                transition.rejection?.reason,
                transition.rejection?.rejectedBy,
                transition.sequence,
            )
        }
    }
}

/**
 * Job de ciclo de vida (expiração + sincronização com as transmissoras) e o gauge de estoque
 * `ofci_consents{institution, status}`.
 */
@Component
class ConsentLifecycleJob(
    registry: MeterRegistry,
    private val sync: SyncConsents,
    private val consents: JdbcConsentRepository,
    private val sessions: JdbcAuthorizationSessionRepository,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val gauge = MultiGauge.builder("ofci.consents").description("Consentimentos por instituição e status").register(registry)
    private val syncFailures = registry.counter("ofci.consent.sync.failures")

    @Scheduled(fixedDelayString = "\${ofci.lifecycle.sync-interval:60s}", initialDelayString = "\${ofci.lifecycle.sync-interval:60s}")
    fun run() {
        runCatching { runBlocking { sync() } }
            .onSuccess {
                if (it.failed > 0) {
                    syncFailures.increment(it.failed.toDouble())
                    log.warn("Ciclo de vida: falha ao sincronizar {} de {} consentimentos", it.failed, it.checked)
                }
                if (it.changed > 0) log.info("Ciclo de vida: {} consentimentos verificados, {} mudaram de estado", it.checked, it.changed)
            }.onFailure { log.warn("Falha no job de ciclo de vida: {}", it.message) }
        refreshGauges()
    }

    @Scheduled(fixedDelayString = "\${ofci.metrics.refresh-interval:15s}", initialDelayString = "5s")
    fun refreshGauges() {
        runCatching {
            gauge.register(
                consents.countByInstitutionAndStatus().map { (institution, status, total) ->
                    MultiGauge.Row.of(Tags.of("institution", institution, "status", status), total)
                },
                true,
            )
            sessions.deleteOlderThan(clock.instant().minus(AuthorizationSession.TTL.multipliedBy(6)))
        }.onFailure { log.warn("Falha ao atualizar métricas de consentimento: {}", it.message) }
    }
}
