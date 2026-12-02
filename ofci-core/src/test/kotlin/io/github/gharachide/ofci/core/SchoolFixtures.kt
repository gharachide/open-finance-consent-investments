package io.github.gharachide.ofci.core

import io.github.gharachide.ofci.core.domain.payment.Creditor
import io.github.gharachide.ofci.core.domain.payment.CreditorAccount
import io.github.gharachide.ofci.core.domain.payment.Interval
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringTerms
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.time.Instant
import java.time.LocalDate

/** A história do projeto: a mensalidade da escola da Ana, paga pelo responsável via Pix Automático. */
object School {
    const val CNPJ = "33444555000166"
    val creditor = Creditor("Escola Exemplo", CNPJ, CreditorAccount("99999004", "0001", "123456", "CACC"))
    val TODAY: LocalDate = LocalDate.parse("2026-11-20")

    fun terms(
        maximum: String = "2000.00",
        firstPayment: String? = "800.00",
        retryAccepted: Boolean = true,
    ) = RecurringTerms(
        contractId = "MATRICULA-2027-ANA",
        description = "Mensalidade Ana · 2027",
        interval = Interval.MENSAL,
        maximumAmount = Money.of(maximum),
        startDate = TODAY,
        endDate = LocalDate.parse("2027-12-31"),
        retryAccepted = retryAccepted,
        firstPayment = firstPayment?.let(Money::of),
    )

    fun consent(
        now: Instant = Fixtures.NOW,
        terms: RecurringTerms = terms(),
    ) = RecurringConsent.requested(
        payer = Fixtures.owner,
        institutionId = InstitutionId("banco-a"),
        externalId = "urn:bancoa:rc:${java.util.UUID.randomUUID()}",
        creditor = creditor,
        terms = terms,
        now = now,
    )
}
