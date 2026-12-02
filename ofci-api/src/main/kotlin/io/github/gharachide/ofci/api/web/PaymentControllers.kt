package io.github.gharachide.ofci.api.web

import io.github.gharachide.ofci.api.observability.withRequestContext
import io.github.gharachide.ofci.core.application.usecase.CancelCharge
import io.github.gharachide.ofci.core.application.usecase.HandlePaymentNotification
import io.github.gharachide.ofci.core.application.usecase.RecurringQueries
import io.github.gharachide.ofci.core.application.usecase.RequestRecurringConsent
import io.github.gharachide.ofci.core.application.usecase.RetryCharge
import io.github.gharachide.ofci.core.application.usecase.RevokeRecurringConsent
import io.github.gharachide.ofci.core.application.usecase.ScheduleCharge
import io.github.gharachide.ofci.core.domain.payment.Creditor
import io.github.gharachide.ofci.core.domain.payment.CreditorAccount
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentId
import io.github.gharachide.ofci.core.domain.payment.RecurringTerms
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.ObservationRegistry
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.ZoneOffset

/** CNPJ do recebedor (a escola). Em produção viria da autenticação do sistema da escola junto ao OFCI. */
const val CREDITOR_HEADER = "X-Creditor-Cnpj"
const val IDEMPOTENCY_HEADER = "Idempotency-Key"

@RestController
@RequestMapping("/api/v1/recurring-consents")
@Tag(name = "Pix Automático · pagador", description = "O responsável autoriza, acompanha e revoga a recorrência")
class RecurringConsentsController(
    private val request: RequestRecurringConsent,
    private val revoke: RevokeRecurringConsent,
    private val queries: RecurringQueries,
    private val observations: ObservationRegistry,
    private val clock: Clock,
) {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Cria o consentimento recorrente (checkout da escola)",
        description = "Cria a recorrência na detentora (mTLS + JWS) e devolve a URL de autorização. O 1º pagamento sai na autorização.",
    )
    suspend fun create(
        @RequestHeader(USER_HEADER) payerCpf: String,
        @RequestBody body: CreateRecurringConsentRequest,
    ): RecurringConsentCreatedResponse =
        observations.withRequestContext {
            val creditor =
                Creditor(
                    body.creditor.name,
                    body.creditor.cnpj,
                    with(body.creditor.account) { CreditorAccount(ispb, issuer, number, accountType) },
                )
            val terms =
                RecurringTerms(
                    contractId = body.contractId,
                    description = body.description,
                    interval = body.interval,
                    maximumAmount = Money.of(body.maximumAmount),
                    startDate = body.startDate ?: clock.instant().atOffset(ZoneOffset.UTC).toLocalDate(),
                    endDate = body.endDate,
                    retryAccepted = body.retryAccepted,
                    firstPayment = body.firstPayment?.let(Money::of),
                )
            val result = request(RequestRecurringConsent.Command(Cpf.of(payerCpf), InstitutionId(body.institutionId), creditor, terms))
            RecurringConsentCreatedResponse(RecurringConsentResponse.of(result.consent), result.authorizationUrl.toString())
        }

    @GetMapping
    @Operation(summary = "Recorrências do pagador")
    fun list(
        @RequestHeader(USER_HEADER) payerCpf: String,
    ) = queries.consentsOf(Cpf.of(payerCpf)).map(RecurringConsentResponse::of)

    @GetMapping("/{id}")
    @Operation(summary = "Recorrência com histórico e cobranças")
    fun get(
        @RequestHeader(USER_HEADER) payerCpf: String,
        @PathVariable id: String,
    ): RecurringConsentDetailResponse {
        val consent = queries.consentOf(Cpf.of(payerCpf), RecurringConsentId.parse(id))
        return RecurringConsentDetailResponse(
            RecurringConsentResponse.of(consent),
            consent.history.map(RecurringConsentTransitionResponse::of),
            queries.paymentsOf(consent).map(PaymentResponse::of),
        )
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Revoga a recorrência", description = "PATCH status=REVOKED na detentora; as cobranças agendadas são canceladas.")
    suspend fun revoke(
        @RequestHeader(USER_HEADER) payerCpf: String,
        @PathVariable id: String,
    ): RecurringConsentResponse =
        observations.withRequestContext {
            RecurringConsentResponse.of(revoke(Cpf.of(payerCpf), RecurringConsentId.parse(id)))
        }
}

@RestController
@RequestMapping("/api/v1/billing")
@Tag(name = "Pix Automático · recebedor", description = "A escola agenda, retenta e cancela cobranças dentro dos termos autorizados")
class BillingController(
    private val schedule: ScheduleCharge,
    private val retry: RetryCharge,
    private val cancel: CancelCharge,
    private val queries: RecurringQueries,
    private val observations: ObservationRegistry,
) {
    @PostMapping("/recurring-consents/{id}/charges")
    @Operation(
        summary = "Agenda a cobrança do período",
        description = "Valida teto, vigência, janela D+2 a D+10 e período antes de enviar. Repetir a chave devolve a mesma cobrança.",
    )
    suspend fun charge(
        @RequestHeader(CREDITOR_HEADER) creditorCnpj: String,
        @RequestHeader(IDEMPOTENCY_HEADER) idempotencyKey: String,
        @PathVariable id: String,
        @RequestBody body: ScheduleChargeRequest,
    ): ResponseEntity<PaymentResponse> =
        observations.withRequestContext {
            val result =
                schedule(
                    ScheduleCharge.Command(
                        creditorCnpj,
                        RecurringConsentId.parse(id),
                        Money.of(body.amount),
                        body.date,
                        idempotencyKey.take(128),
                    ),
                )
            ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED).body(PaymentResponse.of(result.payment))
        }

    @PostMapping("/charges/{paymentId}/retry")
    @Operation(
        summary = "Nova tentativa após saldo insuficiente",
        description = "Até 3 tentativas, em até 7 dias da data original, se o pagador aceitou.",
    )
    suspend fun retry(
        @RequestHeader(CREDITOR_HEADER) creditorCnpj: String,
        @RequestHeader(IDEMPOTENCY_HEADER) idempotencyKey: String,
        @PathVariable paymentId: String,
        @RequestBody body: RetryChargeRequest,
    ): ResponseEntity<PaymentResponse> =
        observations.withRequestContext {
            val result = retry(RetryCharge.Command(creditorCnpj, PaymentId.parse(paymentId), body.date, idempotencyKey.take(128)))
            ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED).body(PaymentResponse.of(result.payment))
        }

    @PostMapping("/charges/{paymentId}/cancel")
    @Operation(summary = "Cancela uma cobrança agendada")
    suspend fun cancel(
        @RequestHeader(CREDITOR_HEADER) creditorCnpj: String,
        @PathVariable paymentId: String,
    ): PaymentResponse = observations.withRequestContext { PaymentResponse.of(cancel(creditorCnpj, PaymentId.parse(paymentId))) }

    @GetMapping("/recurring-consents/{id}/charges")
    @Operation(summary = "Cobranças de uma recorrência")
    fun charges(
        @RequestHeader(CREDITOR_HEADER) creditorCnpj: String,
        @PathVariable id: String,
    ) = queries.paymentsOf(queries.consentForCreditor(creditorCnpj, RecurringConsentId.parse(id))).map(PaymentResponse::of)

    @GetMapping("/charges/{paymentId}")
    @Operation(summary = "Detalha uma cobrança, com o histórico de status")
    fun charge(
        @RequestHeader(CREDITOR_HEADER) creditorCnpj: String,
        @PathVariable paymentId: String,
    ) = PaymentResponse.of(queries.payment(PaymentId.parse(paymentId)) { it.creditor.cnpj == creditorCnpj }.second)
}

/**
 * Webhooks da detentora. A especificação pede resposta rápida (202), então o processamento é
 * assíncrono. O corpo é ignorado de propósito: o webhook só avisa que algo mudou, e o estado
 * sempre vem de um GET via mTLS com resposta assinada. Um webhook forjado não muda nada.
 */
@RestController
@RequestMapping("/open-banking/webhook/v1/automatic-payments/v2")
@Tag(name = "Webhooks", description = "Notificações da detentora")
class PaymentWebhookController(
    private val notifications: HandlePaymentNotification,
    private val registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @PostMapping("/pix/recurring-payments/{paymentId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun payment(
        @PathVariable paymentId: String,
    ) = handle("payment") { notifications.payment(paymentId) != null }

    @PostMapping("/recurring-consents/{consentId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun consent(
        @PathVariable consentId: String,
    ) = handle("recurring_consent") { notifications.consent(consentId) != null }

    private fun handle(
        resource: String,
        block: suspend () -> Boolean,
    ) {
        scope.launch {
            val outcome =
                runCatching { block() }.fold({ known -> if (known) "processed" else "unknown_resource" }, {
                    log.warn("Falha ao processar webhook de {}: {}", resource, it.message)
                    "failed"
                })
            registry.counter("ofci.webhooks.received", "resource", resource, "outcome", outcome).increment()
        }
    }
}
