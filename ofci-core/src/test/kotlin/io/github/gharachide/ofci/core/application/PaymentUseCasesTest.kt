package io.github.gharachide.ofci.core.application

import io.github.gharachide.ofci.core.Fixtures
import io.github.gharachide.ofci.core.School
import io.github.gharachide.ofci.core.application.port.AutomaticPaymentsGateway
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.PaymentEvents
import io.github.gharachide.ofci.core.application.port.PaymentInstruction
import io.github.gharachide.ofci.core.application.port.PaymentRefusedByTransmitterException
import io.github.gharachide.ofci.core.application.port.RecurringConsentCreation
import io.github.gharachide.ofci.core.application.port.RecurringConsentRepository
import io.github.gharachide.ofci.core.application.port.RecurringPaymentRepository
import io.github.gharachide.ofci.core.application.port.RemotePayment
import io.github.gharachide.ofci.core.application.port.RemoteRecurringConsent
import io.github.gharachide.ofci.core.application.port.TransientGatewayException
import io.github.gharachide.ofci.core.application.usecase.CancelCharge
import io.github.gharachide.ofci.core.application.usecase.CompleteAuthorization
import io.github.gharachide.ofci.core.application.usecase.CompleteRecurringAuthorization
import io.github.gharachide.ofci.core.application.usecase.HandlePaymentNotification
import io.github.gharachide.ofci.core.application.usecase.PaymentContext
import io.github.gharachide.ofci.core.application.usecase.RequestRecurringConsent
import io.github.gharachide.ofci.core.application.usecase.RetryCharge
import io.github.gharachide.ofci.core.application.usecase.RevokeRecurringConsent
import io.github.gharachide.ofci.core.application.usecase.ScheduleCharge
import io.github.gharachide.ofci.core.application.usecase.SyncAutomaticPayments
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.PaymentKind
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentEvent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentId
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.github.gharachide.ofci.core.domain.payment.Revocation
import io.github.gharachide.ofci.core.domain.payment.RevokedBy
import io.github.gharachide.ofci.core.domain.payment.RevokedFrom
import io.github.gharachide.ofci.core.domain.shared.ChargeRejectedException
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.IdempotencyConflictException
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.NotFoundException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class PaymentUseCasesTest {
    private val gateway = FakeBank()
    private val consents = InMemoryRecurringConsents()
    private val payments = InMemoryRecurringPayments()
    private val sessions = InMemoryAuthorizationSessionRepository()
    private val blocked = mutableListOf<String>()
    private val events =
        object : PaymentEvents {
            override fun chargeBlocked(
                consent: RecurringConsent,
                violation: String,
            ) {
                blocked += violation
            }
        }
    private val directory =
        object : InstitutionDirectory {
            override fun all() = listOf(Fixtures.institution())

            override fun find(id: InstitutionId) = all().firstOrNull { it.id == id }
        }
    private val ctx =
        PaymentContext(
            directory,
            gateway,
            consents,
            payments,
            sessions,
            events,
            Fixtures.clock,
            "12345678",
            submissionBackoff = listOf(0, 0),
        )
    private val today = School.TODAY

    private suspend fun authorised(firstPayment: String? = "800.00"): Pair<RecurringConsent, RecurringPayment?> {
        RequestRecurringConsent(ctx)(
            RequestRecurringConsent.Command(
                Fixtures.owner,
                InstitutionId("banco-a"),
                School.creditor,
                School.terms(firstPayment = firstPayment),
            ),
        )
        val state = sessions.all().single().state
        val result =
            CompleteRecurringAuthorization(ctx)(CompleteAuthorization.Command(state, "code", null, "http://localhost/banco-a"))
        return result.consent to result.firstPayment
    }

    private suspend fun schedule(
        consent: RecurringConsent,
        amount: String = "1450.00",
        date: LocalDate = today.plusDays(2),
        key: String = "mensalidade-dez",
    ) = ScheduleCharge(ctx)(ScheduleCharge.Command(School.CNPJ, consent.id, Money.of(amount), date, key))

    @Test
    fun `autorizar cobra a matricula na hora, com o token do pagador`() =
        runTest {
            val (consent, first) = authorised()
            consent.status shouldBe RecurringConsentStatus.AUTHORISED
            first!!.kind shouldBe PaymentKind.FIRST_PAYMENT
            first.amount shouldBe Money.of("800.00")
            first.status shouldBe PaymentStatus.RCVD
            gateway.userTokensUsed shouldContainExactly listOf("token-do-pagador")
        }

    @Test
    fun `webhook do banco chega antes do redirect - o callback nao falha e cobra a matricula uma vez`() =
        runTest {
            RequestRecurringConsent(ctx)(
                RequestRecurringConsent.Command(Fixtures.owner, InstitutionId("banco-a"), School.creditor, School.terms("800.00")),
            )
            val session = sessions.all().single()
            HandlePaymentNotification(ctx).let { handle ->
                val pending = consents.findById(RecurringConsentId(session.consentId.value))!!
                gateway.authorizationUrl(Fixtures.institution(), pending, session)
                handle.consent(pending.externalId)
            }
            consents.findById(RecurringConsentId(session.consentId.value))!!.status shouldBe RecurringConsentStatus.AUTHORISED

            val result =
                CompleteRecurringAuthorization(
                    ctx,
                )(CompleteAuthorization.Command(session.state, "code", null, "http://localhost/banco-a"))
            result.consent.status shouldBe RecurringConsentStatus.AUTHORISED
            result.consent.history.map { it.event } shouldContainExactly
                listOf(RecurringConsentEvent.REQUESTED, RecurringConsentEvent.AUTHORISED)
            result.firstPayment!!.status shouldBe PaymentStatus.RCVD
            gateway.created shouldHaveSize 1
        }

    @Test
    fun `pagador recusa - nada e cobrado`() =
        runTest {
            RequestRecurringConsent(ctx)(
                RequestRecurringConsent.Command(Fixtures.owner, InstitutionId("banco-a"), School.creditor, School.terms()),
            )
            val result =
                CompleteRecurringAuthorization(
                    ctx,
                )(CompleteAuthorization.Command(sessions.all().single().state, null, "access_denied", null))
            result.consent.status shouldBe RecurringConsentStatus.REJECTED
            result.firstPayment shouldBe null
            gateway.created shouldHaveSize 0
        }

    @Test
    fun `mensalidade agendada - SCHD`() =
        runTest {
            val (consent, _) = authorised()
            val result = schedule(consent)
            result.payment.status shouldBe PaymentStatus.SCHD
            result.replayed shouldBe false
        }

    @Test
    fun `mesma Idempotency-Key devolve a mesma cobranca, sem novo envio`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val first = schedule(consent)
            val again = schedule(consent)
            again.replayed shouldBe true
            again.payment.id shouldBe first.payment.id
            gateway.created shouldHaveSize 1
        }

    @Test
    fun `mesma Idempotency-Key com outro valor e conflito`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            schedule(consent)
            shouldThrow<IdempotencyConflictException> { schedule(consent, amount = "1.00") }
        }

    @Test
    fun `resposta perdida - reenvia com a mesma chave e nao cobra duas vezes`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            gateway.loseNextResponses = 1
            val result = schedule(consent)
            result.payment.status shouldBe PaymentStatus.SCHD
            gateway.calls shouldBe 2
            gateway.created shouldHaveSize 1
        }

    @Test
    fun `detentora fora do ar - cobranca fica pendente de envio e o job envia depois`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            gateway.down = true
            val pending = schedule(consent).payment
            pending.isSubmitted shouldBe false
            gateway.down = false
            SyncAutomaticPayments(ctx)()
            payments.findById(pending.id)!!.status shouldBe PaymentStatus.SCHD
            gateway.created shouldHaveSize 1
        }

    @Test
    fun `acima do teto e barrada antes de sair do OFCI`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            shouldThrow<ChargeRejectedException> { schedule(consent, amount = "2500.00") }
            blocked shouldContainExactly listOf("ABOVE_MAXIMUM_AMOUNT")
            gateway.created shouldHaveSize 0
        }

    @Test
    fun `matricula nao ocupa o periodo - a primeira mensalidade sai no mesmo mes`() =
        runTest {
            val (consent, first) = authorised()
            first!!.reference shouldBe schedule(consent).payment.reference
            schedule(consent).payment.status shouldBe PaymentStatus.SCHD
        }

    @Test
    fun `detentora recusa criar o pagamento - RJCT final, sem reenvio, e o periodo fica livre`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            gateway.refuseNext = "PAGAMENTO_DIVERGENTE_CONSENTIMENTO"
            val refused = schedule(consent).payment
            refused.status shouldBe PaymentStatus.RJCT
            refused.rejectionReason shouldBe "PAGAMENTO_DIVERGENTE_CONSENTIMENTO"
            refused.isSubmitted shouldBe false

            SyncAutomaticPayments(ctx)()
            gateway.calls shouldBe 1
            schedule(consent, key = "corrigida").payment.status shouldBe PaymentStatus.SCHD
        }

    @Test
    fun `segunda mensalidade no mesmo mes e barrada`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            schedule(consent)
            shouldThrow<ChargeRejectedException> { schedule(consent, date = today.plusDays(3), key = "outra") }
        }

    @Test
    fun `sem saldo - retentativa herda periodo e valor, e liquida`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val original = schedule(consent).payment
            gateway.settle(original.externalId!!, PaymentStatus.RJCT, "SALDO_INSUFICIENTE")
            HandlePaymentNotification(ctx).payment(original.externalId!!)!!.status shouldBe PaymentStatus.RJCT

            val retry = RetryCharge(ctx)(RetryCharge.Command(School.CNPJ, original.id, original.date.plusDays(1), "retry-1")).payment
            retry.kind shouldBe PaymentKind.RETRY
            retry.attempt shouldBe 2
            retry.reference shouldBe original.reference
            retry.amount shouldBe original.amount
            gateway.created.last().originalExternalId shouldBe original.externalId
        }

    @Test
    fun `retentativa de cobranca liquidada e recusada`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val original = schedule(consent).payment
            gateway.settle(original.externalId!!, PaymentStatus.ACSC, null)
            shouldThrow<ChargeRejectedException> {
                RetryCharge(ctx)(RetryCharge.Command(School.CNPJ, original.id, original.date, "retry-1"))
            }
        }

    @Test
    fun `revogar pela iniciadora cancela as cobrancas agendadas`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val scheduled = schedule(consent).payment
            val revoked = RevokeRecurringConsent(ctx)(Fixtures.owner, consent.id)
            revoked.status shouldBe RecurringConsentStatus.REVOKED
            payments.findById(scheduled.id)!!.status shouldBe PaymentStatus.CANC
        }

    @Test
    fun `revogacao no app do banco chega por webhook e cancela o agendado`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val scheduled = schedule(consent).payment
            gateway.revokeAtBank(consent.externalId)
            HandlePaymentNotification(ctx).consent(consent.externalId)!!.status shouldBe RecurringConsentStatus.REVOKED
            payments.findById(scheduled.id)!!.status shouldBe PaymentStatus.CANC
        }

    @Test
    fun `escola cancela uma mensalidade agendada`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            val scheduled = schedule(consent).payment
            CancelCharge(ctx)(School.CNPJ, scheduled.id).status shouldBe PaymentStatus.CANC
        }

    @Test
    fun `outra escola nao enxerga nem cobra o consentimento`() =
        runTest {
            val (consent, _) = authorised(firstPayment = null)
            shouldThrow<NotFoundException> {
                ScheduleCharge(ctx)(ScheduleCharge.Command("99888777000155", consent.id, Money.of("10.00"), today.plusDays(2), "x"))
            }
            shouldThrow<NotFoundException> { RevokeRecurringConsent(ctx)(Cpf.of("111.444.777-35"), consent.id) }
        }
}

/** Banco falso com o comportamento que importa: idempotência por chave, falhas transitórias e revogação. */
class FakeBank : AutomaticPaymentsGateway {
    private val consents = ConcurrentHashMap<String, RemoteRecurringConsent>()
    private val byKey = ConcurrentHashMap<String, RemotePayment>()
    private val paymentsById = ConcurrentHashMap<String, RemotePayment>()
    private val consentOf = ConcurrentHashMap<String, String>()
    val created = mutableListOf<PaymentInstruction>()
    val userTokensUsed = mutableListOf<String>()
    var calls = 0
    var loseNextResponses = 0
    var down = false
    var refuseNext: String? = null

    override suspend fun createRecurringConsent(
        institution: Institution,
        request: RecurringConsentCreation,
    ) = RemoteRecurringConsent("urn:bancoa:rc:${UUID.randomUUID()}", RecurringConsentStatus.AWAITING_AUTHORISATION)
        .also { consents[it.externalId] = it }

    override suspend fun fetchRecurringConsent(
        institution: Institution,
        externalId: String,
    ) = consents.getValue(externalId)

    override suspend fun revokeRecurringConsent(
        institution: Institution,
        consent: RecurringConsent,
    ): RemoteRecurringConsent {
        revokeAtBank(consent.externalId, RevokedFrom.INICIADORA)
        return consents.getValue(consent.externalId)
    }

    fun revokeAtBank(
        externalId: String,
        from: RevokedFrom = RevokedFrom.DETENTORA,
    ) {
        consents[externalId] =
            consents
                .getValue(
                    externalId,
                ).copy(status = RecurringConsentStatus.REVOKED, revocation = Revocation(RevokedBy.USUARIO, from, "REVOGADO_USUARIO"))
        paymentsById.values
            .filter { consentOf[it.externalId] == externalId && it.status == PaymentStatus.SCHD }
            .forEach { paymentsById[it.externalId] = it.copy(status = PaymentStatus.CANC, rejectionReason = "CONSENTIMENTO_REVOGADO") }
    }

    override suspend fun authorizationUrl(
        institution: Institution,
        consent: RecurringConsent,
        session: AuthorizationSession,
    ): URI {
        consents[consent.externalId] = consents.getValue(consent.externalId).copy(status = RecurringConsentStatus.AUTHORISED)
        return URI("http://banco/authorize")
    }

    override suspend fun exchangeCode(
        institution: Institution,
        code: String,
        session: AuthorizationSession,
    ) = TokenSet("token-do-pagador", null, Fixtures.NOW.plusSeconds(900), "openid recurring-payments")

    override suspend fun createPayment(
        institution: Institution,
        instruction: PaymentInstruction,
        idempotencyKey: String,
        userToken: String?,
    ): RemotePayment {
        calls++
        if (down) throw TransientGatewayException("detentora fora do ar")
        refuseNext?.let {
            refuseNext = null
            throw PaymentRefusedByTransmitterException(it, "HTTP 422")
        }
        val payment =
            byKey.getOrPut(idempotencyKey) {
                created += instruction
                userToken?.let { userTokensUsed += it }
                val status = if (instruction.date == School.TODAY) PaymentStatus.RCVD else PaymentStatus.SCHD
                RemotePayment("urn:bancoa:pay:${UUID.randomUUID()}", status).also {
                    paymentsById[it.externalId] = it
                    consentOf[it.externalId] = instruction.consentExternalId
                }
            }
        if (loseNextResponses > 0) {
            loseNextResponses--
            throw TransientGatewayException("timeout: a resposta se perdeu")
        }
        return paymentsById.getValue(payment.externalId)
    }

    fun settle(
        externalId: String,
        status: PaymentStatus,
        reason: String?,
    ) {
        paymentsById[externalId] = paymentsById.getValue(externalId).copy(status = status, rejectionReason = reason)
    }

    override suspend fun fetchPayment(
        institution: Institution,
        externalId: String,
    ) = paymentsById.getValue(externalId)

    override suspend fun cancelPayment(
        institution: Institution,
        externalId: String,
    ) = paymentsById.getValue(externalId).copy(status = PaymentStatus.CANC, rejectionReason = "CANCELADO_RECEBEDOR").also {
        paymentsById[externalId] = it
    }
}

class InMemoryRecurringConsents : RecurringConsentRepository {
    private val store = ConcurrentHashMap<RecurringConsentId, RecurringConsent>()

    override fun save(consent: RecurringConsent) = consent.also { store[it.id] = it }

    override fun findById(id: RecurringConsentId) = store[id]

    override fun findByExternalId(externalId: String) = store.values.firstOrNull { it.externalId == externalId }

    override fun findByPayer(payer: Cpf) = store.values.filter { it.payer == payer }

    override fun findOpen(limit: Int) = store.values.filter { !it.isFinal }.take(limit)
}

class InMemoryRecurringPayments : RecurringPaymentRepository {
    private val store = ConcurrentHashMap<PaymentId, RecurringPayment>()

    override fun save(payment: RecurringPayment): RecurringPayment {
        val clash =
            store.values.firstOrNull {
                it.id != payment.id &&
                    it.consentId == payment.consentId &&
                    it.idempotencyKey == payment.idempotencyKey
            }
        check(clash == null) { "chave de idempotência duplicada" }
        store[payment.id] = payment
        return payment
    }

    override fun findById(id: PaymentId) = store[id]

    override fun findByExternalId(externalId: String) = store.values.firstOrNull { it.externalId == externalId }

    override fun findByIdempotencyKey(
        consentId: RecurringConsentId,
        idempotencyKey: String,
    ) = store.values.firstOrNull { it.consentId == consentId && it.idempotencyKey == idempotencyKey }

    override fun findByConsent(consentId: RecurringConsentId) = store.values.filter { it.consentId == consentId }

    override fun findOpen(limit: Int) = store.values.filter { !it.isFinal }.take(limit)
}
