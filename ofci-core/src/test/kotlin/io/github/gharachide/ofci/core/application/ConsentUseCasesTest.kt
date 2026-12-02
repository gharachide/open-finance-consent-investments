package io.github.gharachide.ofci.core.application

import io.github.gharachide.ofci.core.Fixtures
import io.github.gharachide.ofci.core.application.port.AccountsGateway
import io.github.gharachide.ofci.core.application.port.ConsentCreation
import io.github.gharachide.ofci.core.application.port.ConsentEvents
import io.github.gharachide.ofci.core.application.port.ConsentGateway
import io.github.gharachide.ofci.core.application.port.CustomerContext
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.RemoteConsent
import io.github.gharachide.ofci.core.application.usecase.CompleteAuthorization
import io.github.gharachide.ofci.core.application.usecase.ConsentContext
import io.github.gharachide.ofci.core.application.usecase.ConsentRejectedAtTransmitterException
import io.github.gharachide.ofci.core.application.usecase.ExtendConsent
import io.github.gharachide.ofci.core.application.usecase.GetConsent
import io.github.gharachide.ofci.core.application.usecase.ReadAccounts
import io.github.gharachide.ofci.core.application.usecase.RequestConsent
import io.github.gharachide.ofci.core.application.usecase.RevokeConsent
import io.github.gharachide.ofci.core.application.usecase.SyncConsents
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentEvent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.consent.RejectedBy
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.NotFoundException
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class ConsentUseCasesTest {
    private val institution = Fixtures.institution()
    private val directory = mockk<InstitutionDirectory> { every { find(institution.id) } returns institution }
    private val gateway = mockk<ConsentGateway>()
    private val consents = InMemoryConsentRepository()
    private val sessions = InMemoryAuthorizationSessionRepository()
    private val vault = InMemoryTokenVault()
    private val published = mutableListOf<ConsentEvent>()
    private val events = ConsentEvents { _, transition -> published += transition.event }
    private var now: Instant = Fixtures.NOW
    private val clock =
        object : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant() = now
        }
    private val ctx = ConsentContext(directory, gateway, consents, sessions, vault, events, clock)
    private val tokens = TokenSet("at", "rt", Fixtures.NOW.plusSeconds(900), "openid consent:x")

    private suspend fun requestConsent(): Consent {
        coEvery { gateway.createConsent(institution, any()) } answers {
            RemoteConsent("urn:bankA:123", ConsentStatus.AWAITING_AUTHORISATION, secondArg<ConsentCreation>().permissions, null)
        }
        coEvery { gateway.authorizationUrl(institution, any(), any()) } returns URI("http://bankA/authorize?request_uri=urn:par:1")
        return RequestConsent(
            ctx,
        )(RequestConsent.Command(Fixtures.owner, institution.id, setOf(DataGroup.CONTAS), now.plus(Duration.ofDays(90)))).consent
    }

    private suspend fun authorisedConsent(): Consent {
        val consent = requestConsent()
        coEvery { gateway.exchangeCode(institution, "code-1", any()) } returns tokens
        coEvery { gateway.fetchConsent(institution, consent.externalId) } returns
            RemoteConsent(consent.externalId, ConsentStatus.AUTHORISED, consent.permissions, consent.expiresAt)
        return CompleteAuthorization(ctx)(CompleteAuthorization.Command(sessions.all().single().state, "code-1", null))
    }

    @Test
    fun `iniciar a jornada cria o consentimento, abre a sessao PKCE e publica REQUESTED`() =
        runTest {
            val consent = requestConsent()
            consent.status shouldBe ConsentStatus.AWAITING_AUTHORISATION
            sessions.all().single().consentId shouldBe consent.id
            published shouldBe listOf(ConsentEvent.REQUESTED)
        }

    @Test
    fun `usuario aprova - AUTHORISED, tokens guardados e evento publicado`() =
        runTest {
            val consent = authorisedConsent()
            consent.status shouldBe ConsentStatus.AUTHORISED
            vault.find(consent.id) shouldBe tokens
            published shouldBe listOf(ConsentEvent.REQUESTED, ConsentEvent.AUTHORISED)
        }

    @Test
    fun `usuario recusa - REJECTED com CUSTOMER_MANUALLY_REJECTED, sem trocar code`() =
        runTest {
            requestConsent()
            val consent = CompleteAuthorization(ctx)(CompleteAuthorization.Command(sessions.all().single().state, null, "access_denied"))
            consent.rejection shouldBe Rejection(RejectionReason.CUSTOMER_MANUALLY_REJECTED, RejectedBy.USER)
            coVerify(exactly = 0) { gateway.exchangeCode(any(), any(), any()) }
        }

    @Test
    fun `state reutilizado e iss divergente sao recusados`() =
        runTest {
            requestConsent()
            val state = sessions.all().single().state
            assertThrows<InvalidAuthorizationException> {
                CompleteAuthorization(ctx)(CompleteAuthorization.Command(state, "code", null, issuer = "http://banco-falso"))
            }
            // O state foi consumido na primeira tentativa: replay não passa.
            assertThrows<InvalidAuthorizationException> { CompleteAuthorization(ctx)(CompleteAuthorization.Command(state, "code", null)) }
        }

    @Test
    fun `revogar chama a transmissora, apaga os tokens e registra REVOKED_BY_USER`() =
        runTest {
            val consent = authorisedConsent()
            coEvery { gateway.revokeConsent(institution, consent.externalId) } returns Unit

            val revoked = RevokeConsent(ctx)(Fixtures.owner, consent.id)

            revoked.rejection?.reason shouldBe RejectionReason.CUSTOMER_MANUALLY_REVOKED
            vault.find(consent.id).shouldBeNull()
            published.last() shouldBe ConsentEvent.REVOKED_BY_USER
        }

    @Test
    fun `renovar valida as regras antes de chamar o banco`() =
        runTest {
            val consent = authorisedConsent()
            val customer = CustomerContext("203.0.113.10", "OfciApp/1.0")
            coEvery { gateway.extendConsent(institution, any(), any(), customer) } returns
                RemoteConsent(consent.externalId, ConsentStatus.AUTHORISED, consent.permissions, null)

            val newDate = now.plus(Duration.ofDays(300))
            ExtendConsent(ctx)(Fixtures.owner, consent.id, newDate, customer).expiresAt shouldBe newDate

            assertThrows<io.github.gharachide.ofci.core.domain.shared.InvalidRequestException> {
                ExtendConsent(ctx)(Fixtures.owner, consent.id, now.plus(Duration.ofDays(10)), customer)
            }
            coVerify(exactly = 1) { gateway.extendConsent(any(), any(), any(), any()) }
        }

    @Test
    fun `job de sincronizacao detecta revogacao feita no app do banco`() =
        runTest {
            val consent = authorisedConsent()
            coEvery { gateway.fetchConsent(institution, consent.externalId) } returns
                RemoteConsent(
                    consent.externalId,
                    ConsentStatus.REJECTED,
                    consent.permissions,
                    null,
                    Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER),
                )

            SyncConsents(ctx)().changed shouldBe 1

            val synced = consents.findById(consent.id)!!
            synced.lastTransition?.event shouldBe ConsentEvent.REVOKED_AT_TRANSMITTER
            vault.find(consent.id).shouldBeNull()
        }

    @Test
    fun `job de sincronizacao persiste expiracoes sem chamar o banco`() =
        runTest {
            val consent = requestConsent()
            now = now.plus(Duration.ofMinutes(61))

            SyncConsents(ctx)().changed shouldBe 1

            consents.findById(consent.id)!!.rejection?.reason shouldBe RejectionReason.CONSENT_EXPIRED
            published.last() shouldBe ConsentEvent.AUTHORISATION_EXPIRED
            coVerify(exactly = 0) { gateway.fetchConsent(any(), any()) }
        }

    @Test
    fun `ler contas com consentimento revogado no banco sincroniza e bloqueia`() =
        runTest {
            val consent = authorisedConsent()
            val accounts = mockk<AccountsGateway>()
            coEvery { accounts.accounts(institution, any()) } throws ConsentRejectedAtTransmitterException("401")
            coEvery { gateway.fetchConsent(institution, consent.externalId) } returns
                RemoteConsent(
                    consent.externalId,
                    ConsentStatus.REJECTED,
                    consent.permissions,
                    null,
                    Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER),
                )

            assertThrows<ConsentNotActiveException> { ReadAccounts(ctx, accounts, SyncConsents(ctx))(Fixtures.owner, consent.id) }
            consents.findById(consent.id)!!.status shouldBe ConsentStatus.REJECTED
        }

    @Test
    fun `um usuario nao enxerga nem altera o consentimento de outro`() =
        runTest {
            val consent = authorisedConsent()
            GetConsent(ctx)(Fixtures.owner, consent.id).shouldNotBeNull()
            assertThrows<NotFoundException> { GetConsent(ctx)(Fixtures.otherOwner, consent.id) }
            assertThrows<NotFoundException> { RevokeConsent(ctx)(Fixtures.otherOwner, consent.id) }
        }

    @Test
    fun `consentimento encerrado nao pode ser revogado de novo`() =
        runTest {
            val consent = authorisedConsent()
            coEvery { gateway.revokeConsent(institution, consent.externalId) } returns Unit
            RevokeConsent(ctx)(Fixtures.owner, consent.id)
            assertThrows<InvalidConsentStateException> { RevokeConsent(ctx)(Fixtures.owner, consent.id) }
        }
}
