package io.github.gharachide.ofci.mock.payments

import io.github.gharachide.ofci.mock.config.MockProperties
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Resposta guardada para uma chave de idempotência. */
data class IdempotentResult(
    val fingerprint: String,
    val resourceId: String,
    val createdAt: Instant,
)

/**
 * O "SPI" do banco simulado: guarda consentimentos recorrentes e pagamentos, liquida contra o
 * saldo do pagador, executa os agendados na data e avisa a iniciadora por webhook.
 *
 * Para os testes e a demonstração, o relógio do banco pode ser adiantado em dias
 * (`POST /admin/clock/advance`), e o saldo de cada pagador pode ser ajustado.
 */
@Component
class PaymentEngine(
    private val properties: MockProperties,
    private val registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    val consents = ConcurrentHashMap<String, MockRecurringConsent>()
    val payments = ConcurrentHashMap<String, MockPayment>()
    val idempotency = ConcurrentHashMap<String, IdempotentResult>()
    private val balances = ConcurrentHashMap<String, BigDecimal>()
    private val dayOffset = AtomicLong(0)
    private val lostResponses = ConcurrentHashMap<String, AtomicInteger>()
    private val webhooks = Executors.newVirtualThreadPerTaskExecutor()
    private val http = RestClient.create()

    fun now(): Instant = Instant.now().plus(Duration.ofDays(dayOffset.get())).truncatedTo(ChronoUnit.SECONDS)

    fun today(): LocalDate = now().atOffset(ZoneOffset.UTC).toLocalDate()

    fun advanceDays(days: Long): LocalDate {
        dayOffset.addAndGet(days)
        process()
        return today()
    }

    fun balance(
        bankId: String,
        cpf: String,
    ): BigDecimal = balances.getOrPut("$bankId:$cpf") { properties.payments.defaultBalance }

    fun setBalance(
        bankId: String,
        cpf: String,
        amount: BigDecimal,
    ) {
        balances["$bankId:$cpf"] = amount
    }

    /** Simula a resposta perdida: o próximo pagamento é criado, mas a iniciadora recebe 504. */
    fun loseNextResponses(
        bankId: String,
        count: Int,
    ) {
        lostResponses.getOrPut(bankId) { AtomicInteger() }.set(count)
    }

    fun shouldLoseResponse(bankId: String): Boolean = lostResponses[bankId]?.let { it.getAndUpdate { n -> maxOf(0, n - 1) } > 0 } == true

    fun newConsentId(urnPrefix: String) = "$urnPrefix:rc:${UUID.randomUUID()}"

    fun newPaymentId(urnPrefix: String) = "$urnPrefix:pay:${UUID.randomUUID()}"

    fun consent(consentId: String): MockRecurringConsent? = consents.computeIfPresent(consentId) { _, c -> expire(c) }

    fun updateConsent(
        consentId: String,
        change: (MockRecurringConsent) -> MockRecurringConsent,
    ): MockRecurringConsent {
        val before = consents.getValue(consentId)
        val after = consents.computeIfPresent(consentId) { _, c -> change(expire(c)) }!!
        if (after.status != before.status) notifyConsent(after)
        return after
    }

    /** Revoga a recorrência e cancela tudo que estava agendado para ela. */
    fun revoke(
        consentId: String,
        revokedBy: String,
        revokedFrom: String,
        reason: String,
    ): MockRecurringConsent {
        val revoked =
            updateConsent(consentId) {
                it.copy(
                    status = RecurringStatus.REVOKED,
                    statusUpdateDateTime = now(),
                    revokedBy = revokedBy,
                    revokedFrom = revokedFrom,
                    revocationReason = reason,
                )
            }
        payments.values
            .filter { it.consentId == consentId && it.status in setOf(PixStatus.SCHD, PixStatus.PDNG) }
            .forEach { cancel(it.paymentId, "CANCELADO_REVOGACAO_CONSENTIMENTO", revokedFrom) }
        return revoked
    }

    fun cancel(
        paymentId: String,
        reason: String,
        from: String,
    ): MockPayment = transition(paymentId, PixStatus.CANC) { it.copy(cancellationReason = reason, cancelledFrom = from) }

    /** Sem webhook na criação: o status inicial já volta na resposta do POST. Só mudanças posteriores notificam. */
    fun register(payment: MockPayment) {
        payments[payment.paymentId] = payment
        countStatus(payment)
    }

    /** Um passo do processamento: RCVD → ACCP → ACSC/RJCT, e agendados que venceram → ACCP. */
    @Scheduled(fixedDelayString = "\${mock.payments.tick:250ms}")
    fun process() {
        val now = now()
        val delay = properties.payments.processingDelay
        payments.values.forEach { p ->
            val ready = !p.statusUpdateDateTime.plus(delay).isAfter(now)
            when {
                p.status == PixStatus.SCHD && !p.date.isAfter(today()) -> transition(p.paymentId, PixStatus.ACCP)
                p.status == PixStatus.RCVD && ready -> transition(p.paymentId, PixStatus.ACCP)
                p.status == PixStatus.ACCP && ready -> settle(p)
            }
        }
    }

    private fun settle(payment: MockPayment) {
        val consent = consents.getValue(payment.consentId)
        val key = "${payment.bankId}:${consent.cpf}"
        var settled = false
        balances.compute(key) { _, current ->
            val balance = current ?: properties.payments.defaultBalance
            if (balance >= payment.amount) {
                settled = true
                balance - payment.amount
            } else {
                balance
            }
        }
        if (settled) {
            transition(payment.paymentId, PixStatus.ACSC)
        } else {
            transition(payment.paymentId, PixStatus.RJCT) { it.copy(rejectionReason = "SALDO_INSUFICIENTE") }
        }
    }

    private fun transition(
        paymentId: String,
        to: PixStatus,
        change: (MockPayment) -> MockPayment = { it },
    ): MockPayment {
        var changed = false
        val updated =
            payments.computeIfPresent(paymentId) { _, p ->
                if (p.status.final) {
                    p
                } else {
                    changed = true
                    change(p).copy(status = to, statusUpdateDateTime = now())
                }
            }!!
        if (changed) {
            countStatus(updated)
            notifyPayment(updated)
        }
        return updated
    }

    private fun expire(consent: MockRecurringConsent): MockRecurringConsent =
        if (consent.status == RecurringStatus.AWAITING_AUTHORISATION &&
            now().isAfter(consent.creationDateTime.plus(Duration.ofMinutes(60)))
        ) {
            consent.copy(status = RecurringStatus.REJECTED, rejectionReason = "TEMPO_EXPIRADO_AUTORIZACAO", statusUpdateDateTime = now())
        } else {
            consent
        }

    private fun countStatus(p: MockPayment) {
        registry
            .counter(
                "mock.pix.payments",
                "bank",
                p.bankId,
                "status",
                p.status.name,
                "reason",
                p.rejectionReason ?: p.cancellationReason ?: "NONE",
            ).increment()
    }

    // ---------- webhooks ----------

    private fun notifyPayment(p: MockPayment) = webhook(p.clientId, "pix/recurring-payments/${p.paymentId}")

    private fun notifyConsent(c: MockRecurringConsent) = webhook(c.clientId, "recurring-consents/${c.consentId}")

    /**
     * Webhook de notificação: só avisa que algo mudou, sem dados. A iniciadora precisa buscar o
     * recurso via mTLS para saber o novo estado, então um webhook forjado não altera nada.
     */
    private fun webhook(
        clientId: String,
        path: String,
    ) {
        val base = properties.clients[clientId]?.webhookBaseUrl ?: return
        if (!properties.payments.webhooksEnabled) return
        webhooks.execute {
            val outcome =
                runCatching {
                    http
                        .post()
                        .uri("$base/open-banking/webhook/v1/automatic-payments/v2/$path")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-webhook-interaction-id", UUID.randomUUID().toString())
                        .body(mapOf("data" to mapOf("timestamp" to Instant.now().toString())))
                        .retrieve()
                        .toBodilessEntity()
                }.fold({ "delivered" }, { e ->
                    log.debug("Webhook para {} falhou: {}", clientId, e.message)
                    "failed"
                })
            registry.counter("mock.webhooks", "client", clientId, "outcome", outcome).increment()
        }
    }
}
