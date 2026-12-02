package io.github.gharachide.ofci.core.domain

import io.github.gharachide.ofci.core.Fixtures.NOW
import io.github.gharachide.ofci.core.School
import io.github.gharachide.ofci.core.domain.payment.ChargeViolation
import io.github.gharachide.ofci.core.domain.payment.EndToEndId
import io.github.gharachide.ofci.core.domain.payment.Interval
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.PaymentKind
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentEvent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentRejectionReason
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.github.gharachide.ofci.core.domain.payment.Revocation
import io.github.gharachide.ofci.core.domain.payment.RevokedBy
import io.github.gharachide.ofci.core.domain.payment.RevokedFrom
import io.github.gharachide.ofci.core.domain.shared.ChargeRejectedException
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDate

class PixAutomaticoTest {
    private val today = School.TODAY

    @Nested
    inner class Valores {
        @Test
        fun `formata com duas casas, como a especificacao`() {
            Money.of("1500").toString() shouldBe "1500.00"
            Money.of("99.9").toString() shouldBe "99.90"
        }

        @Test
        fun `recusa zero, negativo e mais de duas casas`() {
            listOf("0", "-1.00", "10.001").forEach { shouldThrow<IllegalArgumentException> { Money.of(it) } }
        }
    }

    @Nested
    inner class ConsentimentoRecorrente {
        @Test
        fun `autoriza e revoga pela iniciadora`() {
            val revoked = School.consent().authorise(NOW).revoke(NOW.plusSeconds(60))
            revoked.status shouldBe RecurringConsentStatus.REVOKED
            revoked.revocation shouldBe Revocation(RevokedBy.USUARIO, RevokedFrom.INICIADORA, "REVOGADO_USUARIO")
            revoked.history.map { it.event } shouldContainExactly
                listOf(RecurringConsentEvent.REQUESTED, RecurringConsentEvent.AUTHORISED, RecurringConsentEvent.REVOKED_AT_INITIATOR)
        }

        @Test
        fun `pagador recusa na detentora`() {
            val rejected = School.consent().rejectByUser(NOW)
            rejected.status shouldBe RecurringConsentStatus.REJECTED
            rejected.rejectionReason shouldBe RecurringConsentRejectionReason.REJEITADO_USUARIO
        }

        @Test
        fun `expira se o pagador nao autoriza em 60 minutos`() {
            val expired = School.consent().expireIfNeeded(NOW.plus(Duration.ofMinutes(61)))
            expired.rejectionReason shouldBe RecurringConsentRejectionReason.TEMPO_EXPIRADO_AUTORIZACAO
            shouldThrow<InvalidConsentStateException> { School.consent().authorise(NOW.plus(Duration.ofMinutes(61))) }
        }

        @Test
        fun `revogacao no app do banco chega pela sincronizacao`() {
            val bank = Revocation(RevokedBy.USUARIO, RevokedFrom.DETENTORA, "REVOGADO_USUARIO")
            val synced = School.consent().authorise(NOW).syncWithTransmitter(RecurringConsentStatus.REVOKED, bank, null, NOW)
            synced.status shouldBe RecurringConsentStatus.REVOKED
            synced.revocation shouldBe bank
            synced.history.last().event shouldBe RecurringConsentEvent.REVOKED_AT_TRANSMITTER
        }

        @Test
        fun `estado final nunca regride`() {
            val revoked = School.consent().authorise(NOW).revoke(NOW)
            revoked.syncWithTransmitter(RecurringConsentStatus.AUTHORISED, null, null, NOW) shouldBe revoked
        }
    }

    @Nested
    inner class RegrasDaCobranca {
        private val authorised = School.consent().authorise(NOW)

        private fun violation(block: () -> Unit) = shouldThrow<ChargeRejectedException>(block).code

        @Test
        fun `aceita mensalidade dentro do teto, da vigencia e da janela D+2 a D+10`() {
            authorised.ensureCanCharge(Money.of("1450.00"), today.plusDays(5), emptySet(), NOW)
        }

        @Test
        fun `barra valor acima do teto`() {
            violation { authorised.ensureCanCharge(Money.of("2000.01"), today.plusDays(5), emptySet(), NOW) } shouldBe
                ChargeViolation.ABOVE_MAXIMUM_AMOUNT.name
        }

        @Test
        fun `barra agendamento fora da janela`() {
            violation { authorised.ensureCanCharge(Money.of("100.00"), today.plusDays(1), emptySet(), NOW) } shouldBe
                ChargeViolation.SCHEDULE_WINDOW.name
            violation { authorised.ensureCanCharge(Money.of("100.00"), today.plusDays(11), emptySet(), NOW) } shouldBe
                ChargeViolation.SCHEDULE_WINDOW.name
        }

        @Test
        fun `barra segunda cobranca no mesmo mes`() {
            val date = today.plusDays(5)
            violation { authorised.ensureCanCharge(Money.of("100.00"), date, setOf(Interval.MENSAL.reference(date)), NOW) } shouldBe
                ChargeViolation.PERIOD_ALREADY_CHARGED.name
        }

        @Test
        fun `nao cobra recorrencia revogada`() {
            shouldThrow<InvalidConsentStateException> {
                authorised.revoke(NOW).ensureCanCharge(Money.of("100.00"), today.plusDays(5), emptySet(), NOW)
            }
        }

        @Test
        fun `referencia do periodo`() {
            Interval.MENSAL.reference(LocalDate.parse("2027-03-10")) shouldBe "M3-2027"
            Interval.ANUAL.reference(LocalDate.parse("2027-03-10")) shouldBe "Y2027"
        }
    }

    @Nested
    inner class Pagamento {
        private fun payment(
            kind: PaymentKind = PaymentKind.SCHEDULED,
            original: PaymentId? = null,
        ) = RecurringPayment(
            id = PaymentId.new(),
            consentId = School.consent().id,
            kind = kind,
            amount = Money.of("1450.00"),
            date = today.plusDays(2),
            reference = "M11-2026",
            endToEndId = EndToEndId.generate("12345678", NOW),
            idempotencyKey = "k1",
            createdAt = NOW,
            originalPaymentId = original,
        )

        @Test
        fun `endToEndId segue o padrao do Pix`() {
            EndToEndId.generate("12345678", NOW) shouldMatch Regex("^E1234567820261120120[0-9][a-zA-Z0-9]{11}$")
        }

        @Test
        fun `percorre agendado, aceito e liquidado`() {
            val settled =
                payment()
                    .submitted("urn:p:1", PaymentStatus.SCHD, null, NOW)
                    .observe(PaymentStatus.ACCP, null, NOW)
                    .observe(PaymentStatus.ACSC, null, NOW)
            settled.history.map { it.to } shouldContainExactly listOf(PaymentStatus.SCHD, PaymentStatus.ACCP, PaymentStatus.ACSC)
            settled.isFinal shouldBe true
        }

        @Test
        fun `webhook atrasado nao faz o status voltar`() {
            val accepted = payment().submitted("urn:p:1", PaymentStatus.ACCP, null, NOW)
            accepted.observe(PaymentStatus.RCVD, null, NOW) shouldBe accepted
            val settled = accepted.observe(PaymentStatus.ACSC, null, NOW)
            settled.observe(PaymentStatus.RJCT, "SALDO_INSUFICIENTE", NOW) shouldBe settled
        }

        @Test
        fun `polling pode pular estados intermediarios`() {
            payment().submitted("urn:p:1", PaymentStatus.RCVD, null, NOW).observe(PaymentStatus.ACSC, null, NOW).status shouldBe
                PaymentStatus.ACSC
        }

        @Test
        fun `retentativa so para saldo insuficiente, ate 3 tentativas e 7 dias`() {
            val consent = School.consent().authorise(NOW)
            val rejected = payment().submitted("urn:p:1", PaymentStatus.RJCT, "SALDO_INSUFICIENTE", NOW)
            rejected.ensureRetryable(consent, rejected.date.plusDays(1), attemptsSoFar = 1)

            shouldThrow<ChargeRejectedException> { rejected.ensureRetryable(consent, rejected.date.plusDays(8), 1) }
            shouldThrow<ChargeRejectedException> { rejected.ensureRetryable(consent, rejected.date.plusDays(1), 3) }
            val otherReason = payment().submitted("urn:p:2", PaymentStatus.RJCT, "DETALHE_PAGAMENTO_INVALIDO", NOW)
            shouldThrow<ChargeRejectedException> { otherReason.ensureRetryable(consent, rejected.date, 1) }
            val noRetry = School.consent(terms = School.terms(retryAccepted = false)).authorise(NOW)
            shouldThrow<ChargeRejectedException> { rejected.ensureRetryable(noRetry, rejected.date, 1) }
        }
    }
}
