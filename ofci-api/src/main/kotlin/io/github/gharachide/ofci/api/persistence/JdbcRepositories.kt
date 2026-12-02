package io.github.gharachide.ofci.api.persistence

import io.github.gharachide.ofci.api.security.TokenCipher
import io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository
import io.github.gharachide.ofci.core.application.port.ConsentRepository
import io.github.gharachide.ofci.core.application.port.TokenVault
import io.github.gharachide.ofci.core.domain.auth.AuthorizationPurpose
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.Pkce
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentEvent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.ConsentTransition
import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.consent.RejectedBy
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

private fun ResultSet.instant(column: String): Instant = getTimestamp(column).toInstant()

private fun Instant.ts(): Timestamp = Timestamp.from(this)

@Repository
class JdbcConsentRepository(
    private val jdbc: JdbcClient,
) : ConsentRepository {
    override fun save(consent: Consent): Consent {
        jdbc
            .sql(
                """
                insert into consents (id, owner_cpf, institution_id, external_id, permissions, status, rejection_reason, rejected_by,
                                      created_at, status_updated_at, expires_at)
                values (:id, :owner, :institution, :external, :permissions, :status, :reason, :by, :created, :updated, :expires)
                on conflict (id) do update set
                    status = excluded.status,
                    rejection_reason = excluded.rejection_reason,
                    rejected_by = excluded.rejected_by,
                    status_updated_at = excluded.status_updated_at,
                    expires_at = excluded.expires_at
                """.trimIndent(),
            ).param("id", consent.id.value)
            .param("owner", consent.owner.value)
            .param("institution", consent.institutionId.value)
            .param("external", consent.externalId)
            .param("permissions", consent.permissions.joinToString(",") { it.name })
            .param("status", consent.status.name)
            .param("reason", consent.rejection?.reason?.name)
            .param("by", consent.rejection?.rejectedBy?.name)
            .param("created", consent.createdAt.ts())
            .param("updated", consent.statusUpdatedAt.ts())
            .param("expires", consent.expiresAt.ts())
            .update()
        appendTransitions(consent)
        return consent
    }

    /** Insere só as linhas novas do histórico; `on conflict do nothing` torna a gravação idempotente. */
    private fun appendTransitions(consent: Consent) {
        val persisted =
            jdbc
                .sql("select coalesce(max(sequence), 0) from consent_transitions where consent_id = :id")
                .param("id", consent.id.value)
                .query(Int::class.java)
                .single()
        consent.history.filter { it.sequence > persisted }.forEach { t ->
            jdbc
                .sql(
                    """
                    insert into consent_transitions (consent_id, sequence, event, from_status, to_status, rejection_reason, rejected_by, expires_at, occurred_at)
                    values (:id, :seq, :event, :from, :to, :reason, :by, :expires, :at)
                    on conflict do nothing
                    """.trimIndent(),
                ).param("id", consent.id.value)
                .param("seq", t.sequence)
                .param("event", t.event.name)
                .param("from", t.from?.name)
                .param("to", t.to.name)
                .param("reason", t.rejection?.reason?.name)
                .param("by", t.rejection?.rejectedBy?.name)
                .param("expires", t.expiresAt?.ts())
                .param("at", t.at.ts())
                .update()
        }
    }

    private fun history(id: UUID): List<ConsentTransition> =
        jdbc
            .sql("select * from consent_transitions where consent_id = :id order by sequence")
            .param("id", id)
            .query { rs, _ ->
                ConsentTransition(
                    sequence = rs.getInt("sequence"),
                    event = ConsentEvent.valueOf(rs.getString("event")),
                    from = rs.getString("from_status")?.let(ConsentStatus::valueOf),
                    to = ConsentStatus.valueOf(rs.getString("to_status")),
                    at = rs.instant("occurred_at"),
                    rejection =
                        rs.getString("rejection_reason")?.let {
                            Rejection(RejectionReason.valueOf(it), RejectedBy.valueOf(rs.getString("rejected_by")))
                        },
                    expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
                )
            }.list()

    override fun findOpen(limit: Int): List<Consent> =
        jdbc
            .sql("select * from consents where status <> 'REJECTED' order by status_updated_at limit :limit")
            .param("limit", limit)
            .query(::map)
            .list()

    override fun findById(id: ConsentId): Consent? =
        jdbc
            .sql("select * from consents where id = :id")
            .param("id", id.value)
            .query(::map)
            .optional()
            .orElse(null)

    override fun findByOwner(owner: Cpf): List<Consent> =
        jdbc
            .sql("select * from consents where owner_cpf = :owner order by created_at desc")
            .param("owner", owner.value)
            .query(::map)
            .list()

    /** Contagem por instituição e status, usada nas métricas de negócio. */
    fun countByInstitutionAndStatus(): List<Triple<String, String, Long>> =
        jdbc
            .sql("select institution_id, status, count(*) as total from consents group by institution_id, status")
            .query { rs, _ -> Triple(rs.getString("institution_id"), rs.getString("status"), rs.getLong("total")) }
            .list()

    private fun map(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Consent =
        Consent(
            id = ConsentId(rs.getObject("id", UUID::class.java)),
            history = history(rs.getObject("id", UUID::class.java)),
            owner = Cpf.of(rs.getString("owner_cpf")),
            institutionId = InstitutionId(rs.getString("institution_id")),
            externalId = rs.getString("external_id"),
            permissions =
                rs
                    .getString("permissions")
                    .split(",")
                    .map(Permission::valueOf)
                    .toSet(),
            status = ConsentStatus.valueOf(rs.getString("status")),
            createdAt = rs.instant("created_at"),
            statusUpdatedAt = rs.instant("status_updated_at"),
            expiresAt = rs.instant("expires_at"),
            rejection =
                rs.getString("rejection_reason")?.let {
                    Rejection(RejectionReason.valueOf(it), RejectedBy.valueOf(rs.getString("rejected_by")))
                },
        )
}

@Repository
class JdbcAuthorizationSessionRepository(
    private val jdbc: JdbcClient,
) : AuthorizationSessionRepository {
    override fun save(session: AuthorizationSession) {
        jdbc
            .sql(
                """
                insert into authorization_sessions (state, nonce, code_verifier, consent_id, institution_id, created_at, purpose)
                values (:state, :nonce, :verifier, :consent, :institution, :created, :purpose)
                """.trimIndent(),
            ).param("state", session.state)
            .param("purpose", session.purpose.name)
            .param("nonce", session.nonce)
            .param("verifier", session.pkce.codeVerifier)
            .param("consent", session.consentId.value)
            .param("institution", session.institutionId.value)
            .param("created", session.createdAt.ts())
            .update()
    }

    /** `delete ... returning` torna a leitura e a remoção atômicas: dois callbacks com o mesmo state não passam. */
    override fun consume(state: String): AuthorizationSession? =
        jdbc
            .sql("delete from authorization_sessions where state = :state returning *")
            .param("state", state)
            .query { rs, _ ->
                AuthorizationSession(
                    state = rs.getString("state"),
                    nonce = rs.getString("nonce"),
                    pkce = Pkce(rs.getString("code_verifier")),
                    consentId = ConsentId(rs.getObject("consent_id", UUID::class.java)),
                    institutionId = InstitutionId(rs.getString("institution_id")),
                    createdAt = rs.instant("created_at"),
                    purpose = AuthorizationPurpose.valueOf(rs.getString("purpose")),
                )
            }.optional()
            .orElse(null)

    override fun purposeOf(state: String): AuthorizationPurpose? =
        jdbc
            .sql("select purpose from authorization_sessions where state = :state")
            .param("state", state)
            .query(String::class.java)
            .optional()
            .map(AuthorizationPurpose::valueOf)
            .orElse(null)

    fun deleteOlderThan(limit: Instant): Int =
        jdbc
            .sql("delete from authorization_sessions where created_at < :limit")
            .param("limit", limit.ts())
            .update()
}

@Repository
class JdbcTokenVault(
    private val jdbc: JdbcClient,
    private val cipher: TokenCipher,
) : TokenVault {
    override fun store(
        consentId: ConsentId,
        tokens: TokenSet,
    ) {
        jdbc
            .sql(
                """
                insert into consent_tokens (consent_id, access_token_encrypted, refresh_token_encrypted, expires_at, scope, updated_at)
                values (:consent, :access, :refresh, :expires, :scope, now())
                on conflict (consent_id) do update set
                    access_token_encrypted = excluded.access_token_encrypted,
                    refresh_token_encrypted = excluded.refresh_token_encrypted,
                    expires_at = excluded.expires_at,
                    scope = excluded.scope,
                    updated_at = now()
                """.trimIndent(),
            ).param("consent", consentId.value)
            .param("access", cipher.encrypt(tokens.accessToken))
            .param("refresh", tokens.refreshToken?.let(cipher::encrypt))
            .param("expires", tokens.expiresAt.ts())
            .param("scope", tokens.scope)
            .update()
    }

    override fun find(consentId: ConsentId): TokenSet? =
        jdbc
            .sql("select * from consent_tokens where consent_id = :consent")
            .param("consent", consentId.value)
            .query { rs, _ ->
                TokenSet(
                    accessToken = cipher.decrypt(rs.getString("access_token_encrypted")),
                    refreshToken = rs.getString("refresh_token_encrypted")?.let(cipher::decrypt),
                    expiresAt = rs.instant("expires_at"),
                    scope = rs.getString("scope"),
                )
            }.optional()
            .orElse(null)

    override fun delete(consentId: ConsentId) {
        jdbc.sql("delete from consent_tokens where consent_id = :consent").param("consent", consentId.value).update()
    }
}
