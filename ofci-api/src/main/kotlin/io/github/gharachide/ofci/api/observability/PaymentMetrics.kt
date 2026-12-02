package io.github.gharachide.ofci.api.observability

import io.github.gharachide.ofci.api.persistence.JdbcRecurringConsentRepository
import io.github.gharachide.ofci.core.application.port.PaymentEvents
import io.github.gharachide.ofci.core.application.usecase.SyncAutomaticPayments
import io.github.gharachide.ofci.core.domain.payment.PaymentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Métricas do Pix Automático:
 * - `ofci_recurring_consent_transitions_total{event, from, to, institution}`: funil da recorrência;
 * - `ofci_payment_transitions_total{kind, from, to, reason, institution}`: ciclo de cada cobrança;
 * - `ofci_payment_time_to_final_seconds{kind, status}`: do envio até liquidar, rejeitar ou cancelar;
 * - `ofci_payment_blocked_total{violation}`: cobranças barradas pelas regras antes de sair;
 * - `ofci_payment_submission_retries_total`: reenvios com a mesma chave de idempotência.
 */
@Component
class MicrometerPaymentEvents(
    private val registry: MeterRegistry,
) : PaymentEvents {
    private val audit = LoggerFactory.getLogger("ofci.audit")

    override fun consentTransitioned(
        consent: RecurringConsent,
        transition: RecurringConsentTransition,
    ) {
        registry
            .counter(
                "ofci.recurring_consent.transitions",
                Tags.of(
                    "event",
                    transition.event.name,
                    "from",
                    transition.from?.name ?: "NONE",
                    "to",
                    transition.to.name,
                    "institution",
                    consent.institutionId.value,
                ),
            ).increment()
        withMdc("recurringConsentId" to consent.id.toString()) {
            audit.info(
                "recurring-consent {} {} -> {} ({}) {}",
                consent.id,
                transition.from,
                transition.to,
                transition.event,
                transition.detail ?: "",
            )
        }
    }

    override fun paymentTransitioned(
        payment: RecurringPayment,
        consent: RecurringConsent,
        transition: PaymentTransition,
    ) {
        registry
            .counter(
                "ofci.payment.transitions",
                Tags.of(
                    "kind",
                    payment.kind.name,
                    "from",
                    transition.from?.name ?: "NONE",
                    "to",
                    transition.to.name,
                    "reason",
                    transition.reason ?: "NONE",
                    "institution",
                    consent.institutionId.value,
                ),
            ).increment()
        if (transition.to.final) {
            val start = payment.history.first().at
            Timer
                .builder("ofci.payment.time_to_final")
                .description("Do envio da cobrança até ela liquidar, ser rejeitada ou cancelada")
                .tags("kind", payment.kind.name, "status", transition.to.name)
                .publishPercentileHistogram()
                .register(registry)
                .record(Duration.between(start, transition.at))
        }
        withMdc("paymentId" to payment.id.toString(), "endToEndId" to payment.endToEndId) {
            audit.info(
                "payment {} {} {} -> {} valor={} ref={} {}",
                payment.id,
                payment.kind,
                transition.from,
                transition.to,
                payment.amount,
                payment.reference,
                transition.reason ?: "",
            )
        }
    }

    override fun chargeBlocked(
        consent: RecurringConsent,
        violation: String,
    ) {
        registry.counter("ofci.payment.blocked", "violation", violation, "institution", consent.institutionId.value).increment()
        audit.warn("Cobrança barrada no consentimento recorrente {}: {}", consent.id, violation)
    }

    override fun submissionRetried(
        payment: RecurringPayment,
        attempt: Int,
    ) {
        registry.counter("ofci.payment.submission_retries", "kind", payment.kind.name).increment()
        audit.warn("Reenviando cobrança {} (tentativa {}) com a mesma x-idempotency-key", payment.id, attempt)
    }

    private inline fun withMdc(
        vararg entries: Pair<String, String>,
        block: () -> Unit,
    ) {
        entries.forEach { MDC.put(it.first, it.second) }
        try {
            block()
        } finally {
            entries.forEach { MDC.remove(it.first) }
        }
    }
}

/** Polling de segurança (webhooks perdidos) e o gauge `ofci_recurring_consents{institution, status}`. */
@Component
class PaymentLifecycleJob(
    registry: MeterRegistry,
    private val sync: SyncAutomaticPayments,
    private val consents: JdbcRecurringConsentRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val gauge =
        MultiGauge
            .builder(
                "ofci.recurring_consents",
            ).description("Consentimentos recorrentes por status")
            .register(registry)
    private val failures = registry.counter("ofci.payment.sync.failures")
    private val changes = registry.counter("ofci.payment.sync.changes")

    @Scheduled(
        fixedDelayString = "\${ofci.lifecycle.payment-poll-interval:30s}",
        initialDelayString = "\${ofci.lifecycle.payment-poll-interval:30s}",
    )
    fun run() {
        runCatching { runBlocking { sync() } }
            .onSuccess {
                if (it.failed > 0) failures.increment(it.failed.toDouble())
                if (it.changed > 0) {
                    // Mudança encontrada pelo polling = um webhook que não chegou (ou chegou antes do recurso existir).
                    changes.increment(it.changed.toDouble())
                    log.info("Pix Automático: {} itens verificados, {} mudaram (webhook perdido?)", it.checked, it.changed)
                }
            }.onFailure { log.warn("Falha no polling do Pix Automático: {}", it.message) }
        refreshGauge()
    }

    @Scheduled(fixedDelayString = "\${ofci.metrics.refresh-interval:15s}", initialDelayString = "5s")
    fun refreshGauge() {
        runCatching {
            gauge.register(
                consents.countByStatus().map { (institution, status, total) ->
                    MultiGauge.Row.of(Tags.of("institution", institution, "status", status), total)
                },
                true,
            )
        }
    }
}
