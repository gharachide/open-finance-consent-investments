package io.github.gharachide.ofci.core.application.usecase

import io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository
import io.github.gharachide.ofci.core.application.port.AutomaticPaymentsGateway
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.PaymentEvents
import io.github.gharachide.ofci.core.application.port.PaymentInstruction
import io.github.gharachide.ofci.core.application.port.PaymentRefusedByTransmitterException
import io.github.gharachide.ofci.core.application.port.RecurringConsentCreation
import io.github.gharachide.ofci.core.application.port.RecurringConsentRepository
import io.github.gharachide.ofci.core.application.port.RecurringPaymentRepository
import io.github.gharachide.ofci.core.application.port.Telemetry
import io.github.gharachide.ofci.core.application.port.TransientGatewayException
import io.github.gharachide.ofci.core.domain.auth.AuthorizationPurpose
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.payment.Creditor
import io.github.gharachide.ofci.core.domain.payment.EndToEndId
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.PaymentKind
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentId
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentRejectionReason
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.github.gharachide.ofci.core.domain.payment.RecurringTerms
import io.github.gharachide.ofci.core.domain.shared.ChargeRejectedException
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.IdempotencyConflictException
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.InvalidRequestException
import io.github.gharachide.ofci.core.domain.shared.NotFoundException
import kotlinx.coroutines.delay
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Dependências dos casos de uso de Pix Automático. Assim como em [ConsentContext], toda
 * gravação passa por [persist], que publica um evento para cada transição nova.
 */
class PaymentContext(
    val directory: InstitutionDirectory,
    val gateway: AutomaticPaymentsGateway,
    val consents: RecurringConsentRepository,
    val payments: RecurringPaymentRepository,
    val sessions: AuthorizationSessionRepository,
    val events: PaymentEvents,
    val clock: Clock,
    /** ISPB da iniciadora, usado para gerar o `endToEndId`. */
    val initiatorIspb: String,
    val telemetry: Telemetry = Telemetry.None,
    /** Esperas entre reenvios da mesma cobrança após falha transitória. */
    val submissionBackoff: List<Long> = listOf(200, 600),
) {
    fun now(): Instant = clock.instant()

    fun today(): LocalDate = now().atOffset(ZoneOffset.UTC).toLocalDate()

    fun institution(id: InstitutionId): Institution =
        directory.find(id) ?: throw NotFoundException("Instituição $id não encontrada no Diretório")

    fun consent(id: RecurringConsentId): RecurringConsent =
        consents.findById(id)?.let(::refreshed) ?: throw NotFoundException("Consentimento recorrente $id não encontrado")

    /** Mesmo erro para "não existe" e "é de outra pessoa", para não vazar a existência do recurso. */
    fun ownedByPayer(
        id: RecurringConsentId,
        payer: Cpf,
    ): RecurringConsent = consent(id).takeIf { it.payer == payer } ?: throw NotFoundException("Consentimento recorrente $id não encontrado")

    fun ownedByCreditor(
        id: RecurringConsentId,
        creditorCnpj: String,
    ): RecurringConsent =
        consent(id).takeIf { it.creditor.cnpj == creditorCnpj } ?: throw NotFoundException("Consentimento recorrente $id não encontrado")

    fun persist(
        before: RecurringConsent?,
        after: RecurringConsent,
    ): RecurringConsent {
        if (before == after) return after
        consents.save(after)
        after.history.drop(before?.history?.size ?: 0).forEach { events.consentTransitioned(after, it) }
        return after
    }

    fun persist(
        consent: RecurringConsent,
        before: RecurringPayment?,
        after: RecurringPayment,
    ): RecurringPayment {
        if (before == after) return after
        payments.save(after)
        after.history.drop(before?.history?.size ?: 0).forEach { events.paymentTransitioned(after, consent, it) }
        return after
    }

    fun refreshed(consent: RecurringConsent): RecurringConsent = persist(consent, consent.expireIfNeeded(now()))

    /**
     * Referências (períodos) já cobradas. Só cobranças agendadas ocupam o período: o primeiro
     * pagamento (matrícula) é avulso, retentativas pertencem à cobrança original e cancelar libera o período.
     */
    fun chargedReferences(consentId: RecurringConsentId): Set<String> =
        payments
            .findByConsent(consentId)
            .filter { it.kind == PaymentKind.SCHEDULED && it.status != PaymentStatus.CANC && !it.wasRefusedAtSubmission }
            .map { it.reference }
            .toSet()

    fun newPayment(
        consent: RecurringConsent,
        kind: PaymentKind,
        amount: Money,
        date: LocalDate,
        idempotencyKey: String,
        original: RecurringPayment? = null,
    ) = RecurringPayment(
        id = PaymentId.new(),
        consentId = consent.id,
        kind = kind,
        amount = amount,
        date = date,
        reference = original?.reference ?: consent.terms.interval.reference(date),
        endToEndId = EndToEndId.generate(initiatorIspb, now()),
        idempotencyKey = idempotencyKey,
        createdAt = now(),
        originalPaymentId = original?.id,
        attempt = (original?.attempt ?: 0) + 1,
    )

    /**
     * Envia a cobrança à detentora. Em falha transitória (rede, timeout, 5xx), reenvia com a
     * **mesma** chave de idempotência e o mesmo `endToEndId`: se a primeira chegou e só a
     * resposta se perdeu, a detentora devolve o pagamento já criado. Se todas as tentativas
     * falharem, a cobrança fica "não enviada" e o job de sincronização tenta de novo depois.
     */
    suspend fun submit(
        consent: RecurringConsent,
        payment: RecurringPayment,
        userToken: String? = null,
    ): RecurringPayment {
        if (payment.isSubmitted || payment.isFinal) return payment
        val institution = institution(consent.institutionId)
        val original = payment.originalPaymentId?.let { payments.findById(it) }
        val instruction =
            PaymentInstruction(
                consentExternalId = consent.externalId,
                endToEndId = payment.endToEndId,
                amount = payment.amount,
                date = payment.date,
                reference = payment.reference,
                creditor = consent.creditor,
                remittanceInformation = "${consent.terms.description} · ${payment.reference}",
                originalExternalId = original?.externalId,
            )
        var attempt = 0
        while (true) {
            attempt++
            try {
                val remote =
                    telemetry.span("payment.submit", mapOf("kind" to payment.kind.name, "attempt" to attempt.toString())) {
                        gateway.createPayment(institution, instruction, payment.idempotencyKey, userToken)
                    }
                return persist(consent, payment, payment.submitted(remote.externalId, remote.status, remote.rejectionReason, now()))
            } catch (e: PaymentRefusedByTransmitterException) {
                return persist(consent, payment, payment.refusedAtSubmission(e.code, now()))
            } catch (e: TransientGatewayException) {
                val wait = submissionBackoff.getOrNull(attempt - 1) ?: return payment
                events.submissionRetried(payment, attempt + 1)
                delay(wait)
            }
        }
    }

    suspend fun refresh(
        consent: RecurringConsent,
        payment: RecurringPayment,
    ): RecurringPayment {
        if (payment.isFinal) return payment
        if (!payment.isSubmitted) return submit(consent, payment)
        val remote =
            telemetry.span("payment.fetch") { gateway.fetchPayment(institution(consent.institutionId), payment.externalId!!) }
        return persist(consent, payment, payment.observe(remote.status, remote.rejectionReason, now()))
    }

    suspend fun syncConsent(consent: RecurringConsent): RecurringConsent {
        val remote =
            telemetry.span(
                "recurring-consent.sync",
            ) { gateway.fetchRecurringConsent(institution(consent.institutionId), consent.externalId) }
        val synced = persist(consent, consent.syncWithTransmitter(remote.status, remote.revocation, remote.rejectionReason, now()))
        // A detentora cancela as cobranças agendadas de uma recorrência revogada: busca o estado delas.
        if (synced.status == RecurringConsentStatus.REVOKED && consent.status != RecurringConsentStatus.REVOKED) refreshAll(synced)
        return synced
    }

    suspend fun refreshAll(consent: RecurringConsent) {
        payments.findByConsent(consent.id).filter { it.isSubmitted && !it.isFinal }.forEach { refresh(consent, it) }
    }
}

/** Passo 1 (checkout da escola): cria o consentimento recorrente na detentora e devolve a URL de autorização. */
class RequestRecurringConsent(
    private val ctx: PaymentContext,
) {
    data class Command(
        val payer: Cpf,
        val institutionId: InstitutionId,
        val creditor: Creditor,
        val terms: RecurringTerms,
    )

    data class Result(
        val consent: RecurringConsent,
        val authorizationUrl: URI,
    )

    suspend operator fun invoke(command: Command): Result {
        val now = ctx.now()
        val institution = ctx.institution(command.institutionId)
        if (command.terms.startDate.isBefore(ctx.today())) throw InvalidRequestException("A vigência não pode começar no passado")
        val remote =
            ctx.telemetry.span("recurring-consent.create", mapOf("institution" to institution.id.value)) {
                ctx.gateway.createRecurringConsent(institution, RecurringConsentCreation(command.payer, command.creditor, command.terms))
            }
        val consent = RecurringConsent.requested(command.payer, institution.id, remote.externalId, command.creditor, command.terms, now)
        ctx.persist(null, consent)

        val session = AuthorizationSession.start(ConsentId(consent.id.value), institution.id, now, AuthorizationPurpose.RECURRING_PAYMENT)
        ctx.sessions.save(session)
        val url = ctx.telemetry.span("fapi.par") { ctx.gateway.authorizationUrl(institution, consent, session) }
        return Result(consent, url)
    }
}

/** Passo 2: o pagador volta da detentora. Se autorizou e há primeiro pagamento (matrícula), ele sai na hora. */
class CompleteRecurringAuthorization(
    private val ctx: PaymentContext,
) {
    data class Result(
        val consent: RecurringConsent,
        val firstPayment: RecurringPayment?,
    )

    suspend operator fun invoke(command: CompleteAuthorization.Command): Result {
        val session = ctx.sessions.consume(command.state) ?: throw InvalidAuthorizationException("state desconhecido ou já utilizado")
        if (session.purpose !=
            AuthorizationPurpose.RECURRING_PAYMENT
        ) {
            throw InvalidAuthorizationException("state não pertence a uma jornada de pagamento")
        }
        if (session.isExpired(ctx.now())) throw InvalidAuthorizationException("A sessão de autorização expirou")
        val consent = ctx.consent(RecurringConsentId(session.consentId.value))
        val institution = ctx.institution(session.institutionId)
        if (command.issuer != null && command.issuer != institution.issuer.toString()) {
            throw InvalidAuthorizationException("iss da resposta não corresponde à instituição da jornada")
        }
        if (command.code == null) {
            val current = ctx.consent(consent.id)
            if (current.isFinal) return Result(current, null) // o webhook do banco chegou antes do redirect
            return Result(ctx.persist(current, current.rejectByUser(ctx.now())), null)
        }

        val tokens = ctx.telemetry.span("fapi.token-exchange") { ctx.gateway.exchangeCode(institution, command.code, session) }
        val remote = ctx.telemetry.span("recurring-consent.check") { ctx.gateway.fetchRecurringConsent(institution, consent.externalId) }
        if (remote.status != RecurringConsentStatus.AUTHORISED) {
            val reason = remote.rejectionReason ?: RecurringConsentRejectionReason.NAO_INFORMADO
            return Result(ctx.persist(consent, consent.rejectByTransmitter(reason, ctx.now())), null)
        }
        // Relê: enquanto o usuário voltava do banco, o webhook da detentora pode já ter sincronizado o AUTHORISED.
        val current = ctx.consent(consent.id)
        val authorised =
            if (current.status == RecurringConsentStatus.AUTHORISED) current else ctx.persist(current, current.authorise(ctx.now()))
        val first =
            authorised.terms.firstPayment?.let { amount ->
                // A chave de idempotência do primeiro pagamento é derivada do consentimento: um callback repetido não cobra de novo.
                val key = "first-${authorised.id}"
                val payment =
                    ctx.payments.findByIdempotencyKey(authorised.id, key)
                        ?: ctx.newPayment(authorised, PaymentKind.FIRST_PAYMENT, amount, ctx.today(), key).also { ctx.payments.save(it) }
                ctx.submit(authorised, payment, tokens.accessToken)
            }
        return Result(authorised, first)
    }
}

/** A escola agenda a cobrança do período (D+2 a D+10), sempre com uma chave de idempotência. */
class ScheduleCharge(
    private val ctx: PaymentContext,
) {
    data class Command(
        val creditorCnpj: String,
        val consentId: RecurringConsentId,
        val amount: Money,
        val date: LocalDate,
        val idempotencyKey: String,
    )

    data class Result(
        val payment: RecurringPayment,
        /** true quando a chave já tinha sido usada com o mesmo pedido: nada novo foi criado. */
        val replayed: Boolean,
    )

    suspend operator fun invoke(command: Command): Result {
        val consent = ctx.ownedByCreditor(command.consentId, command.creditorCnpj)
        ctx.payments.findByIdempotencyKey(consent.id, command.idempotencyKey)?.let { existing ->
            if (existing.amount != command.amount || existing.date != command.date || existing.kind != PaymentKind.SCHEDULED) {
                throw IdempotencyConflictException("Idempotency-Key já usada com outro pedido")
            }
            return Result(ctx.submit(consent, existing), replayed = true)
        }
        guard(ctx, consent) { consent.ensureCanCharge(command.amount, command.date, ctx.chargedReferences(consent.id), ctx.now()) }
        val payment = ctx.newPayment(consent, PaymentKind.SCHEDULED, command.amount, command.date, command.idempotencyKey)
        ctx.payments.save(payment)
        return Result(ctx.submit(consent, payment), replayed = false)
    }
}

/** Nova tentativa de uma cobrança rejeitada por falta de saldo, dentro das regras aceitas pelo pagador. */
class RetryCharge(
    private val ctx: PaymentContext,
) {
    data class Command(
        val creditorCnpj: String,
        val paymentId: PaymentId,
        val date: LocalDate,
        val idempotencyKey: String,
    )

    suspend operator fun invoke(command: Command): ScheduleCharge.Result {
        val original = ctx.payments.findById(command.paymentId) ?: throw NotFoundException("Cobrança ${command.paymentId} não encontrada")
        val consent = ctx.ownedByCreditor(original.consentId, command.creditorCnpj)
        // Todas as tentativas apontam para a cobrança original (a "raiz"), que define período, valor e janela.
        val root = original.originalPaymentId?.let { ctx.payments.findById(it) } ?: original
        ctx.payments.findByIdempotencyKey(consent.id, command.idempotencyKey)?.let { existing ->
            if (existing.originalPaymentId != root.id || existing.date != command.date) {
                throw IdempotencyConflictException("Idempotency-Key já usada com outro pedido")
            }
            return ScheduleCharge.Result(ctx.submit(consent, existing), replayed = true)
        }
        val attempts = ctx.payments.findByConsent(consent.id).filter { it.id == root.id || it.originalPaymentId == root.id }
        val latest = ctx.refresh(consent, attempts.maxBy { it.attempt })
        if (latest.id != original.id) throw InvalidConsentStateException("Retente sempre a tentativa mais recente (${latest.id})")
        if (command.date.isBefore(ctx.today())) throw InvalidRequestException("A retentativa não pode ser no passado")
        guard(ctx, consent) { latest.copy(date = root.date).ensureRetryable(consent, command.date, attempts.size) }
        val retry =
            ctx
                .newPayment(consent, PaymentKind.RETRY, root.amount, command.date, command.idempotencyKey, original = root)
                .copy(attempt = attempts.size + 1)
        ctx.payments.save(retry)
        return ScheduleCharge.Result(ctx.submit(consent, retry), replayed = false)
    }
}

private inline fun guard(
    ctx: PaymentContext,
    consent: RecurringConsent,
    block: () -> Unit,
) {
    try {
        block()
    } catch (e: ChargeRejectedException) {
        ctx.events.chargeBlocked(consent, e.code)
        throw e
    }
}

/** A escola cancela uma cobrança agendada (antes da data). */
class CancelCharge(
    private val ctx: PaymentContext,
) {
    suspend operator fun invoke(
        creditorCnpj: String,
        paymentId: PaymentId,
    ): RecurringPayment {
        val payment = ctx.payments.findById(paymentId) ?: throw NotFoundException("Cobrança $paymentId não encontrada")
        val consent = ctx.ownedByCreditor(payment.consentId, creditorCnpj)
        val current = ctx.refresh(consent, payment)
        if (current.status != PaymentStatus.SCHD && current.status != PaymentStatus.PDNG) {
            throw InvalidConsentStateException("Só cobranças agendadas ou pendentes podem ser canceladas (status ${current.status})")
        }
        val remote = ctx.gateway.cancelPayment(ctx.institution(consent.institutionId), current.externalId!!)
        return ctx.persist(consent, current, current.observe(remote.status, remote.rejectionReason, ctx.now()))
    }
}

/** O responsável encerra a recorrência pelo OFCI. As cobranças agendadas são canceladas pela detentora. */
class RevokeRecurringConsent(
    private val ctx: PaymentContext,
) {
    suspend operator fun invoke(
        payer: Cpf,
        id: RecurringConsentId,
    ): RecurringConsent {
        val consent = ctx.ownedByPayer(id, payer)
        val revoked = consent.revoke(ctx.now())
        ctx.telemetry.span(
            "recurring-consent.revoke",
        ) { ctx.gateway.revokeRecurringConsent(ctx.institution(consent.institutionId), consent) }
        val saved = ctx.persist(consent, revoked)
        ctx.refreshAll(saved)
        return saved
    }
}

/** Reação a um webhook da detentora. O webhook é só um aviso: o estado sempre vem de um GET autenticado. */
class HandlePaymentNotification(
    private val ctx: PaymentContext,
) {
    suspend fun payment(externalId: String): RecurringPayment? {
        val payment = ctx.payments.findByExternalId(externalId) ?: return null
        return ctx.refresh(ctx.consent(payment.consentId), payment)
    }

    suspend fun consent(externalId: String): RecurringConsent? {
        val consent = ctx.consents.findByExternalId(externalId) ?: return null
        return ctx.syncConsent(ctx.refreshed(consent))
    }
}

/** Rede de segurança para webhooks perdidos: consulta consentimentos abertos e cobranças não finais. */
class SyncAutomaticPayments(
    private val ctx: PaymentContext,
) {
    data class Result(
        val checked: Int,
        val changed: Int,
        val failed: Int,
    )

    suspend operator fun invoke(batchSize: Int = 200): Result {
        var checked = 0
        var changed = 0
        var failed = 0
        ctx.consents.findOpen(batchSize).forEach { original ->
            checked++
            val consent = ctx.refreshed(original)
            if (consent.status != RecurringConsentStatus.AUTHORISED) {
                if (consent != original) changed++
                return@forEach
            }
            runCatching { ctx.syncConsent(consent) }
                .onSuccess { if (it != consent) changed++ }
                .onFailure { failed++ }
        }
        ctx.payments.findOpen(batchSize).forEach { payment ->
            checked++
            runCatching { ctx.refresh(ctx.consent(payment.consentId), payment) }
                .onSuccess { if (it != payment) changed++ }
                .onFailure { failed++ }
        }
        return Result(checked, changed, failed)
    }
}

class RecurringQueries(
    private val ctx: PaymentContext,
) {
    fun consentsOf(payer: Cpf): List<RecurringConsent> =
        ctx.consents
            .findByPayer(payer)
            .map(ctx::refreshed)
            .sortedByDescending { it.createdAt }

    fun consentOf(
        payer: Cpf,
        id: RecurringConsentId,
    ): RecurringConsent = ctx.ownedByPayer(id, payer)

    fun paymentsOf(consent: RecurringConsent): List<RecurringPayment> =
        ctx.payments.findByConsent(consent.id).sortedWith(compareBy({ it.date }, { it.attempt }))

    fun consentForCreditor(
        creditorCnpj: String,
        id: RecurringConsentId,
    ): RecurringConsent = ctx.ownedByCreditor(id, creditorCnpj)

    fun payment(
        id: PaymentId,
        canSee: (RecurringConsent) -> Boolean,
    ): Pair<RecurringConsent, RecurringPayment> {
        val payment = ctx.payments.findById(id) ?: throw NotFoundException("Cobrança $id não encontrada")
        val consent = ctx.consent(payment.consentId)
        if (!canSee(consent)) throw NotFoundException("Cobrança $id não encontrada")
        return consent to payment
    }
}

/** Gera uma chave de idempotência quando quem chama não manda uma (só para uso interno). */
fun newIdempotencyKey(): String = UUID.randomUUID().toString()
