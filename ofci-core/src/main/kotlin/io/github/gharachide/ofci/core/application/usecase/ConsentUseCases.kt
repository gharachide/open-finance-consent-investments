package io.github.gharachide.ofci.core.application.usecase

import io.github.gharachide.ofci.core.application.port.AccountsGateway
import io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository
import io.github.gharachide.ofci.core.application.port.ConsentCreation
import io.github.gharachide.ofci.core.application.port.ConsentEvents
import io.github.gharachide.ofci.core.application.port.ConsentGateway
import io.github.gharachide.ofci.core.application.port.ConsentRepository
import io.github.gharachide.ofci.core.application.port.CustomerContext
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.Telemetry
import io.github.gharachide.ofci.core.application.port.TokenVault
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.finance.Account
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import io.github.gharachide.ofci.core.domain.shared.NotFoundException
import java.net.URI
import java.time.Clock
import java.time.Instant

/**
 * Dependências comuns dos casos de uso. Toda gravação passa por [persist], que salva o
 * agregado e publica um evento para cada transição nova: assim é impossível mudar o estado
 * sem que métrica e trilha de auditoria fiquem sabendo.
 */
class ConsentContext(
    val directory: InstitutionDirectory,
    val gateway: ConsentGateway,
    val consents: ConsentRepository,
    val sessions: AuthorizationSessionRepository,
    val vault: TokenVault,
    val events: ConsentEvents,
    val clock: Clock,
    val telemetry: Telemetry = Telemetry.None,
) {
    fun now(): Instant = clock.instant()

    fun institution(id: InstitutionId): Institution =
        directory.find(id) ?: throw NotFoundException("Instituição $id não encontrada no Diretório")

    fun owned(
        id: ConsentId,
        owner: Cpf,
    ): Consent {
        val consent = consents.findById(id)
        // Mesmo erro para "não existe" e "é de outra pessoa", para não vazar a existência do recurso.
        if (consent == null || consent.owner != owner) throw NotFoundException("Consentimento $id não encontrado")
        return consent
    }

    /** Persiste e publica as transições que [before] ainda não tinha. */
    fun persist(
        before: Consent?,
        after: Consent,
    ): Consent {
        if (before == after) return after
        consents.save(after)
        val known = before?.history?.size ?: 0
        after.history.drop(known).forEach { events.transitioned(after, it) }
        if (after.status == ConsentStatus.REJECTED) vault.delete(after.id)
        return after
    }

    /** Aplica a expiração (se venceu) e persiste antes de qualquer outra regra. */
    fun refreshed(consent: Consent): Consent = persist(consent, consent.expireIfNeeded(now()))
}

/** Passo 1: cria o consentimento na transmissora e devolve para onde redirecionar o usuário. */
class RequestConsent(
    private val ctx: ConsentContext,
) {
    data class Command(
        val owner: Cpf,
        val institutionId: InstitutionId,
        val dataGroups: Set<DataGroup>,
        val expiresAt: Instant,
    )

    data class Result(
        val consent: Consent,
        val authorizationUrl: URI,
    )

    suspend operator fun invoke(command: Command): Result {
        val now = ctx.now()
        val institution = ctx.institution(command.institutionId)
        val permissions = DataGroup.permissionsFor(command.dataGroups)
        Consent.validateExpiration(command.expiresAt, now)

        val remote =
            ctx.telemetry.span("consent.create", mapOf("institution" to institution.id.value)) {
                ctx.gateway.createConsent(institution, ConsentCreation(command.owner, permissions, command.expiresAt))
            }
        val consent = Consent.requested(command.owner, institution.id, remote.externalId, remote.permissions, command.expiresAt, now)
        ctx.persist(null, consent)

        val session = AuthorizationSession.start(consent.id, institution.id, now)
        ctx.sessions.save(session)
        val url = ctx.telemetry.span("fapi.par") { ctx.gateway.authorizationUrl(institution, consent, session) }
        return Result(consent, url)
    }
}

/** Passo 2: o usuário volta da transmissora com `code` (aprovou) ou `error` (recusou). */
class CompleteAuthorization(
    private val ctx: ConsentContext,
) {
    data class Command(
        val state: String,
        val code: String?,
        val error: String?,
        /** Parâmetro `iss` da resposta de autorização (RFC 9207), contra ataques de mix-up. */
        val issuer: String? = null,
    )

    suspend operator fun invoke(command: Command): Consent {
        val session =
            ctx.telemetry.span("authorization.validate-state") {
                val found = ctx.sessions.consume(command.state) ?: throw InvalidAuthorizationException("state desconhecido ou já utilizado")
                if (found.isExpired(ctx.now())) throw InvalidAuthorizationException("A sessão de autorização expirou")
                found
            }
        val consent = ctx.refreshed(ctx.consents.findById(session.consentId) ?: throw NotFoundException("Consentimento não encontrado"))
        val institution = ctx.institution(session.institutionId)
        if (command.issuer != null && command.issuer != institution.issuer.toString()) {
            throw InvalidAuthorizationException("iss da resposta não corresponde à instituição da jornada")
        }

        if (command.code == null) return ctx.persist(consent, consent.rejectByUser(ctx.now()))

        val tokens = ctx.telemetry.span("fapi.token-exchange") { ctx.gateway.exchangeCode(institution, command.code, session) }
        val remote = ctx.telemetry.span("consent.check") { ctx.gateway.fetchConsent(institution, consent.externalId) }
        if (remote.status != ConsentStatus.AUTHORISED) {
            val reason = remote.rejection?.reason ?: RejectionReason.CONSENT_TECHNICAL_ISSUE
            return ctx.persist(consent, consent.rejectByTransmitter(reason, ctx.now()))
        }
        val authorised = consent.authorise(ctx.now())
        ctx.vault.store(authorised.id, tokens)
        return ctx.persist(consent, authorised)
    }
}

class RevokeConsent(
    private val ctx: ConsentContext,
) {
    suspend operator fun invoke(
        owner: Cpf,
        id: ConsentId,
    ): Consent {
        val consent = ctx.refreshed(ctx.owned(id, owner))
        val revoked = consent.revoke(ctx.now())
        ctx.gateway.revokeConsent(ctx.institution(consent.institutionId), consent.externalId)
        return ctx.persist(consent, revoked)
    }
}

/** Renovação: estende a data de expiração sem nova jornada de redirecionamento. */
class ExtendConsent(
    private val ctx: ConsentContext,
) {
    suspend operator fun invoke(
        owner: Cpf,
        id: ConsentId,
        newExpiration: Instant,
        customer: CustomerContext,
    ): Consent {
        val consent = ctx.refreshed(ctx.owned(id, owner))
        val extended = consent.extend(newExpiration, ctx.now()) // valida as regras antes de chamar o banco
        ctx.telemetry.span("consent.extend") {
            ctx.gateway.extendConsent(ctx.institution(consent.institutionId), consent, newExpiration, customer)
        }
        return ctx.persist(consent, extended)
    }
}

/**
 * Job de ciclo de vida: aplica expirações e sincroniza com a transmissora, detectando
 * revogações feitas fora do OFCI (por exemplo, no app do banco).
 */
class SyncConsents(
    private val ctx: ConsentContext,
) {
    data class Result(
        val checked: Int,
        val changed: Int,
        val failed: Int,
    )

    suspend operator fun invoke(batchSize: Int = 200): Result {
        var changed = 0
        var failed = 0
        val open = ctx.consents.findOpen(batchSize)
        open.forEach { original ->
            val consent = ctx.refreshed(original)
            if (consent != original) changed++
            if (consent.status != ConsentStatus.AUTHORISED) return@forEach
            runCatching { syncOne(consent) }
                .onSuccess { if (it != consent) changed++ }
                .onFailure { failed++ }
        }
        return Result(open.size, changed, failed)
    }

    suspend fun syncOne(consent: Consent): Consent {
        val remote =
            ctx.telemetry.span("consent.sync", mapOf("institution" to consent.institutionId.value)) {
                ctx.gateway.fetchConsent(ctx.institution(consent.institutionId), consent.externalId)
            }
        return ctx.persist(consent, consent.syncWithTransmitter(remote.status, remote.rejection, ctx.now()))
    }
}

class ListConsents(
    private val ctx: ConsentContext,
) {
    operator fun invoke(owner: Cpf): List<Consent> =
        ctx.consents
            .findByOwner(owner)
            .map(ctx::refreshed)
            .sortedByDescending(Consent::createdAt)
}

class GetConsent(
    private val ctx: ConsentContext,
) {
    operator fun invoke(
        owner: Cpf,
        id: ConsentId,
    ): Consent = ctx.refreshed(ctx.owned(id, owner))
}

/** Prova de uso: lê as contas com o token vinculado ao certificado, respeitando as permissões. */
class ReadAccounts(
    private val ctx: ConsentContext,
    private val accounts: AccountsGateway,
    private val sync: SyncConsents,
) {
    suspend operator fun invoke(
        owner: Cpf,
        id: ConsentId,
    ): List<Account> {
        val consent = ctx.refreshed(ctx.owned(id, owner))
        consent.ensureCanRead(Permission.ACCOUNTS_READ, ctx.now())
        return try {
            accounts.accounts(ctx.institution(consent.institutionId), consent)
        } catch (e: ConsentRejectedAtTransmitterException) {
            // O banco recusou o token: confirma o estado do consentimento lá e registra o motivo.
            val synced = sync.syncOne(consent)
            if (synced.status == ConsentStatus.AUTHORISED) throw e.cause ?: e
            throw ConsentNotActiveException("O consentimento foi encerrado na transmissora (${synced.rejection?.reason})")
        }
    }
}

/** Lançada pelo adaptador quando a transmissora recusa o token do consentimento (HTTP 401 numa API de dados). */
class ConsentRejectedAtTransmitterException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
