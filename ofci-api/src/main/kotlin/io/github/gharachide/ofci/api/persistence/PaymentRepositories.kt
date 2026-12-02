package io.github.gharachide.ofci.api.persistence

import io.github.gharachide.ofci.core.application.port.RecurringConsentRepository
import io.github.gharachide.ofci.core.application.port.RecurringPaymentRepository
import io.github.gharachide.ofci.core.domain.payment.Creditor
import io.github.gharachide.ofci.core.domain.payment.CreditorAccount
import io.github.gharachide.ofci.core.domain.payment.Interval
import io.github.gharachide.ofci.core.domain.payment.Money
import io.github.gharachide.ofci.core.domain.payment.PaymentId
import io.github.gharachide.ofci.core.domain.payment.PaymentKind
import io.github.gharachide.ofci.core.domain.payment.PaymentStatus
import io.github.gharachide.ofci.core.domain.payment.PaymentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringConsent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentEvent
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentId
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentRejectionReason
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentStatus
import io.github.gharachide.ofci.core.domain.payment.RecurringConsentTransition
import io.github.gharachide.ofci.core.domain.payment.RecurringPayment
import io.github.gharachide.ofci.core.domain.payment.RecurringTerms
import io.github.gharachide.ofci.core.domain.payment.Revocation
import io.github.gharachide.ofci.core.domain.payment.RevokedBy
import io.github.gharachide.ofci.core.domain.payment.RevokedFrom
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.Date
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

private fun ResultSet.at(column: String): Instant = getTimestamp(column).toInstant()

private fun Instant.sql() = Timestamp.from(this)

/** Agregado + histórico (só insert) gravados na mesma transação. */
@Repository
class JdbcRecurringConsentRepository(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
) : RecurringConsentRepository {
    override fun save(consent: RecurringConsent): RecurringConsent =
        tx.execute {
            jdbc
                .sql(
                    """
                    insert into recurring_consents (id, payer_cpf, institution_id, external_id, creditor_name, creditor_cnpj, creditor_ispb,
                        creditor_issuer, creditor_number, creditor_account_type, contract_id, description, recurrence_interval, maximum_amount,
                        first_payment, start_date, end_date, retry_accepted, status, rejection_reason, revoked_by, revoked_from,
                        revocation_reason, created_at, status_updated_at)
                    values (:id, :payer, :institution, :external, :cname, :ccnpj, :ispb, :issuer, :number, :atype, :contract, :description,
                        :interval, :maximum, :first, :start, :end, :retry, :status, :rejection, :revokedBy, :revokedFrom, :revocationReason,
                        :created, :updated)
                    on conflict (id) do update set status = excluded.status, rejection_reason = excluded.rejection_reason,
                        revoked_by = excluded.revoked_by, revoked_from = excluded.revoked_from,
                        revocation_reason = excluded.revocation_reason, status_updated_at = excluded.status_updated_at
                    """.trimIndent(),
                ).param("id", consent.id.value)
                .param("payer", consent.payer.value)
                .param("institution", consent.institutionId.value)
                .param("external", consent.externalId)
                .param("cname", consent.creditor.name)
                .param("ccnpj", consent.creditor.cnpj)
                .param("ispb", consent.creditor.account.ispb)
                .param("issuer", consent.creditor.account.issuer)
                .param("number", consent.creditor.account.number)
                .param("atype", consent.creditor.account.accountType)
                .param("contract", consent.terms.contractId)
                .param("description", consent.terms.description)
                .param("interval", consent.terms.interval.name)
                .param("maximum", consent.terms.maximumAmount.value)
                .param("first", consent.terms.firstPayment?.value)
                .param("start", Date.valueOf(consent.terms.startDate))
                .param("end", Date.valueOf(consent.terms.endDate))
                .param("retry", consent.terms.retryAccepted)
                .param("status", consent.status.name)
                .param("rejection", consent.rejectionReason?.name)
                .param("revokedBy", consent.revocation?.revokedBy?.name)
                .param("revokedFrom", consent.revocation?.revokedFrom?.name)
                .param("revocationReason", consent.revocation?.reason)
                .param("created", consent.createdAt.sql())
                .param("updated", consent.statusUpdatedAt.sql())
                .update()
            consent.history.forEach { t ->
                jdbc
                    .sql(
                        """
                        insert into recurring_consent_transitions (consent_id, sequence, event, from_status, to_status, detail, occurred_at)
                        values (:id, :seq, :event, :from, :to, :detail, :at) on conflict do nothing
                        """.trimIndent(),
                    ).param("id", consent.id.value)
                    .param("seq", t.sequence)
                    .param("event", t.event.name)
                    .param("from", t.from?.name)
                    .param("to", t.to.name)
                    .param("detail", t.detail?.take(140))
                    .param("at", t.at.sql())
                    .update()
            }
            consent
        }!!

    override fun findById(id: RecurringConsentId) = where("id = :v", id.value).firstOrNull()

    override fun findByExternalId(externalId: String) = where("external_id = :v", externalId).firstOrNull()

    override fun findByPayer(payer: Cpf) = where("payer_cpf = :v", payer.value)

    override fun findOpen(limit: Int): List<RecurringConsent> =
        where("status in ('AWAITING_AUTHORISATION', 'AUTHORISED') order by status_updated_at limit :limit", null, limit)

    fun countByStatus(): List<Triple<String, String, Long>> =
        jdbc
            .sql("select institution_id, status, count(*) total from recurring_consents group by 1, 2")
            .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getLong(3)) }
            .list()

    private fun where(
        condition: String,
        value: Any?,
        limit: Int? = null,
    ): List<RecurringConsent> {
        var spec = jdbc.sql("select * from recurring_consents where $condition")
        if (value != null) spec = spec.param("v", value)
        if (limit != null) spec = spec.param("limit", limit)
        val rows = spec.query { rs, _ -> row(rs) }.list()
        return rows.map { it.copy(history = history(it.id)) }
    }

    private fun history(id: RecurringConsentId) =
        jdbc
            .sql("select * from recurring_consent_transitions where consent_id = :id order by sequence")
            .param("id", id.value)
            .query { rs, _ ->
                RecurringConsentTransition(
                    rs.getInt("sequence"),
                    RecurringConsentEvent.valueOf(rs.getString("event")),
                    rs.getString("from_status")?.let(RecurringConsentStatus::valueOf),
                    RecurringConsentStatus.valueOf(rs.getString("to_status")),
                    rs.at("occurred_at"),
                    rs.getString("detail"),
                )
            }.list()

    private fun row(rs: ResultSet): RecurringConsent =
        RecurringConsent(
            id = RecurringConsentId(rs.getObject("id", UUID::class.java)),
            payer = Cpf.of(rs.getString("payer_cpf")),
            institutionId = InstitutionId(rs.getString("institution_id")),
            externalId = rs.getString("external_id"),
            creditor =
                Creditor(
                    rs.getString("creditor_name"),
                    rs.getString("creditor_cnpj"),
                    CreditorAccount(
                        rs.getString("creditor_ispb"),
                        rs.getString("creditor_issuer"),
                        rs.getString("creditor_number"),
                        rs.getString("creditor_account_type"),
                    ),
                ),
            terms =
                RecurringTerms(
                    contractId = rs.getString("contract_id"),
                    description = rs.getString("description"),
                    interval = Interval.valueOf(rs.getString("recurrence_interval")),
                    maximumAmount = Money.of(rs.getBigDecimal("maximum_amount")),
                    startDate = rs.getDate("start_date").toLocalDate(),
                    endDate = rs.getDate("end_date").toLocalDate(),
                    retryAccepted = rs.getBoolean("retry_accepted"),
                    firstPayment = rs.getBigDecimal("first_payment")?.let(Money::of),
                ),
            status = RecurringConsentStatus.valueOf(rs.getString("status")),
            createdAt = rs.at("created_at"),
            statusUpdatedAt = rs.at("status_updated_at"),
            rejectionReason = rs.getString("rejection_reason")?.let(RecurringConsentRejectionReason::valueOf),
            revocation =
                rs.getString("revoked_by")?.let {
                    Revocation(RevokedBy.valueOf(it), RevokedFrom.valueOf(rs.getString("revoked_from")), rs.getString("revocation_reason"))
                },
            history = emptyList(),
        )
}

@Repository
class JdbcRecurringPaymentRepository(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
) : RecurringPaymentRepository {
    override fun save(payment: RecurringPayment): RecurringPayment =
        tx.execute {
            jdbc
                .sql(
                    """
                    insert into recurring_payments (id, consent_id, kind, amount, payment_date, reference, end_to_end_id, idempotency_key,
                        external_id, status, rejection_reason, original_payment_id, attempt, created_at)
                    values (:id, :consent, :kind, :amount, :date, :reference, :e2e, :key, :external, :status, :reason, :original, :attempt, :created)
                    on conflict (id) do update set external_id = excluded.external_id, status = excluded.status,
                        rejection_reason = excluded.rejection_reason
                    """.trimIndent(),
                ).param("id", payment.id.value)
                .param("consent", payment.consentId.value)
                .param("kind", payment.kind.name)
                .param("amount", payment.amount.value)
                .param("date", Date.valueOf(payment.date))
                .param("reference", payment.reference)
                .param("e2e", payment.endToEndId)
                .param("key", payment.idempotencyKey)
                .param("external", payment.externalId)
                .param("status", payment.status?.name)
                .param("reason", payment.rejectionReason)
                .param("original", payment.originalPaymentId?.value)
                .param("attempt", payment.attempt)
                .param("created", payment.createdAt.sql())
                .update()
            payment.history.forEach { t ->
                jdbc
                    .sql(
                        """
                        insert into recurring_payment_transitions (payment_id, sequence, from_status, to_status, reason, occurred_at)
                        values (:id, :seq, :from, :to, :reason, :at) on conflict do nothing
                        """.trimIndent(),
                    ).param("id", payment.id.value)
                    .param("seq", t.sequence)
                    .param("from", t.from?.name)
                    .param("to", t.to.name)
                    .param("reason", t.reason)
                    .param("at", t.at.sql())
                    .update()
            }
            payment
        }!!

    override fun findById(id: PaymentId) = where("id = :v", id.value).firstOrNull()

    override fun findByExternalId(externalId: String) = where("external_id = :v", externalId).firstOrNull()

    override fun findByIdempotencyKey(
        consentId: RecurringConsentId,
        idempotencyKey: String,
    ): RecurringPayment? =
        jdbc
            .sql("select id from recurring_payments where consent_id = :c and idempotency_key = :k")
            .param("c", consentId.value)
            .param("k", idempotencyKey)
            .query(UUID::class.java)
            .optional()
            .map { findById(PaymentId(it)) }
            .orElse(null)

    override fun findByConsent(consentId: RecurringConsentId) = where("consent_id = :v order by payment_date, attempt", consentId.value)

    override fun findOpen(limit: Int): List<RecurringPayment> =
        where("(status is null or status not in ('ACSC', 'RJCT', 'CANC')) order by created_at limit :limit", null, limit)

    private fun where(
        condition: String,
        value: Any?,
        limit: Int? = null,
    ): List<RecurringPayment> {
        var spec = jdbc.sql("select * from recurring_payments where $condition")
        if (value != null) spec = spec.param("v", value)
        if (limit != null) spec = spec.param("limit", limit)
        return spec.query { rs, _ -> row(rs) }.list().map { it.copy(history = history(it.id)) }
    }

    private fun history(id: PaymentId) =
        jdbc
            .sql("select * from recurring_payment_transitions where payment_id = :id order by sequence")
            .param("id", id.value)
            .query { rs, _ ->
                PaymentTransition(
                    rs.getInt("sequence"),
                    rs.getString("from_status")?.let(PaymentStatus::valueOf),
                    PaymentStatus.valueOf(rs.getString("to_status")),
                    rs.at("occurred_at"),
                    rs.getString("reason"),
                )
            }.list()

    private fun row(rs: ResultSet) =
        RecurringPayment(
            id = PaymentId(rs.getObject("id", UUID::class.java)),
            consentId = RecurringConsentId(rs.getObject("consent_id", UUID::class.java)),
            kind = PaymentKind.valueOf(rs.getString("kind")),
            amount = Money.of(rs.getBigDecimal("amount") as BigDecimal),
            date = rs.getDate("payment_date").toLocalDate(),
            reference = rs.getString("reference"),
            endToEndId = rs.getString("end_to_end_id"),
            idempotencyKey = rs.getString("idempotency_key"),
            createdAt = rs.at("created_at"),
            externalId = rs.getString("external_id"),
            status = rs.getString("status")?.let(PaymentStatus::valueOf),
            rejectionReason = rs.getString("rejection_reason"),
            originalPaymentId = rs.getObject("original_payment_id", UUID::class.java)?.let(::PaymentId),
            attempt = rs.getInt("attempt"),
        )
}
