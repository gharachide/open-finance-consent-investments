package io.github.gharachide.ofci.core.application

import io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository
import io.github.gharachide.ofci.core.application.port.ConsentRepository
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.Cpf
import java.util.concurrent.ConcurrentHashMap

class InMemoryConsentRepository : ConsentRepository {
    private val store = ConcurrentHashMap<ConsentId, Consent>()

    override fun save(consent: Consent): Consent = consent.also { store[it.id] = it }

    override fun findById(id: ConsentId): Consent? = store[id]

    override fun findByOwner(owner: Cpf): List<Consent> = store.values.filter { it.owner == owner }

    override fun findOpen(limit: Int): List<Consent> =
        store.values.filter { it.status != io.github.gharachide.ofci.core.domain.consent.ConsentStatus.REJECTED }.take(limit)
}

class InMemoryTokenVault : io.github.gharachide.ofci.core.application.port.TokenVault {
    val tokens = ConcurrentHashMap<ConsentId, io.github.gharachide.ofci.core.domain.auth.TokenSet>()

    override fun store(
        consentId: ConsentId,
        tokens: io.github.gharachide.ofci.core.domain.auth.TokenSet,
    ) {
        this.tokens[consentId] = tokens
    }

    override fun find(consentId: ConsentId) = tokens[consentId]

    override fun delete(consentId: ConsentId) {
        tokens.remove(consentId)
    }
}

class InMemoryAuthorizationSessionRepository : AuthorizationSessionRepository {
    private val store = ConcurrentHashMap<String, AuthorizationSession>()

    override fun save(session: AuthorizationSession) {
        store[session.state] = session
    }

    override fun consume(state: String): AuthorizationSession? = store.remove(state)

    override fun purposeOf(state: String) = store[state]?.purpose

    fun all(): Collection<AuthorizationSession> = store.values
}
