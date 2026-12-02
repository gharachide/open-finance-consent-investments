package io.github.gharachide.ofci.core.domain

import io.github.gharachide.ofci.core.Fixtures
import io.github.gharachide.ofci.core.Fixtures.NOW
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentEvent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus.AUTHORISED
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus.AWAITING_AUTHORISATION
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus.REJECTED
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.consent.RejectedBy
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.shared.ConsentNotActiveException
import io.github.gharachide.ofci.core.domain.shared.DomainException
import io.github.gharachide.ofci.core.domain.shared.InvalidConsentStateException
import io.github.gharachide.ofci.core.domain.shared.InvalidRequestException
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration

class ConsentTest {
    private val later = NOW.plusSeconds(60)

    private fun awaiting() = Fixtures.consent()

    private fun authorised() = Fixtures.consent().authorise(NOW.plusSeconds(30))

    private fun rejected() = Fixtures.consent().rejectByUser(NOW.plusSeconds(30))

    @Nested
    inner class Permissoes {
        @Test
        fun `expande agrupamentos e sempre inclui RESOURCES_READ`() {
            val permissions = DataGroup.permissionsFor(listOf(DataGroup.CONTAS))
            permissions shouldContainAll DataGroup.CONTAS.permissions
            permissions shouldContain Permission.RESOURCES_READ
            permissions shouldNotContain Permission.CREDIT_CARDS_ACCOUNTS_READ
        }

        @Test
        fun `exige ao menos um agrupamento`() {
            assertThrows<IllegalArgumentException> { DataGroup.permissionsFor(emptyList()) }
        }
    }

    /**
     * Tabela completa da máquina de estados: para cada estado de origem e cada ação, o estado,
     * o evento e o motivo esperados, ou a recusa. Se alguém mudar uma regra, este teste diz qual.
     */
    @Nested
    inner class TabelaDeTransicoes {
        @ParameterizedTest(name = "{0} + {1} -> {2}")
        @MethodSource("io.github.gharachide.ofci.core.domain.ConsentTest#transitions")
        fun `transicoes validas`(
            from: ConsentStatus,
            action: String,
            to: ConsentStatus,
            event: ConsentEvent,
            rejection: Rejection?,
        ) {
            val result = act(start(from), action)
            result.status shouldBe to
            result.lastTransition?.event shouldBe event
            result.lastTransition?.from shouldBe from
            result.rejection shouldBe rejection
        }

        @ParameterizedTest(name = "{0} + {1} -> recusado")
        @MethodSource("io.github.gharachide.ofci.core.domain.ConsentTest#forbidden")
        fun `transicoes proibidas`(
            from: ConsentStatus,
            action: String,
        ) {
            assertThrows<DomainException> { act(start(from), action) }
        }

        private fun start(status: ConsentStatus) =
            when (status) {
                AWAITING_AUTHORISATION -> awaiting()
                AUTHORISED -> authorised()
                REJECTED -> rejected()
            }

        private fun act(
            consent: Consent,
            action: String,
        ) = when (action) {
            "authorise" -> consent.authorise(later)
            "rejectByUser" -> consent.rejectByUser(later)
            "revoke" -> consent.revoke(later)
            "extend" -> consent.extend(consent.expiresAt.plus(Duration.ofDays(30)), later)
            "revokedAtBank" ->
                consent
                    .syncWithTransmitter(REJECTED, Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER), later)
                    .also { if (it === consent) throw InvalidConsentStateException("sem mudança") }
            else -> error(action)
        }
    }

    @Nested
    inner class Expiracao {
        @Test
        fun `aguardando autorizacao expira em 60 minutos com CONSENT_EXPIRED`() {
            val expired = awaiting().expireIfNeeded(NOW.plus(Duration.ofMinutes(61)))
            expired.status shouldBe REJECTED
            expired.rejection shouldBe Rejection(RejectionReason.CONSENT_EXPIRED, RejectedBy.ASPSP)
            expired.lastTransition?.event shouldBe ConsentEvent.AUTHORISATION_EXPIRED
            assertThrows<InvalidConsentStateException> { awaiting().authorise(NOW.plus(Duration.ofMinutes(61))) }
        }

        @Test
        fun `autorizado expira na data maxima com CONSENT_MAX_DATE_REACHED`() {
            val consent = Fixtures.consent(validity = Duration.ofDays(30)).authorise(NOW)
            val at = NOW.plus(Duration.ofDays(30))
            consent.isActive(at) shouldBe false
            consent.expireIfNeeded(at).rejection shouldBe Rejection(RejectionReason.CONSENT_MAX_DATE_REACHED, RejectedBy.ASPSP)
            consent.expireIfNeeded(at).lastTransition?.event shouldBe ConsentEvent.EXPIRED
        }

        @Test
        fun `nao revoga nem renova um consentimento que ja venceu`() {
            val consent = Fixtures.consent(validity = Duration.ofDays(1)).authorise(NOW)
            val after = NOW.plus(Duration.ofDays(2))
            assertThrows<InvalidConsentStateException> { consent.revoke(after) }
            assertThrows<InvalidConsentStateException> { consent.extend(after.plus(Duration.ofDays(30)), after) }
        }

        @Test
        fun `limita a validade a 12 meses e exige data futura`() {
            assertThrows<InvalidRequestException> { Fixtures.consent(validity = Duration.ofDays(400)) }
            assertThrows<InvalidRequestException> { Fixtures.consent(validity = Duration.ZERO) }
        }
    }

    @Nested
    inner class Renovacao {
        @Test
        fun `renova estendendo a data e registra no historico`() {
            val newDate = NOW.plus(Duration.ofDays(200))
            val extended = authorised().extend(newDate, later)
            extended.status shouldBe AUTHORISED
            extended.expiresAt shouldBe newDate
            extended.extensions shouldBe 1
            extended.lastTransition?.expiresAt shouldBe newDate
        }

        @Test
        fun `exige data posterior a atual e respeita o limite de 12 meses`() {
            val consent = authorised()
            assertThrows<InvalidRequestException> { consent.extend(consent.expiresAt.minusSeconds(1), later) }
            assertThrows<InvalidRequestException> { consent.extend(NOW.plus(Duration.ofDays(400)), later) }
        }
    }

    @Nested
    inner class Sincronizacao {
        @Test
        fun `revogacao no app do banco vira REVOKED_AT_TRANSMITTER mantendo o motivo do banco`() {
            val synced =
                authorised().syncWithTransmitter(
                    REJECTED,
                    Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER),
                    later,
                )
            synced.lastTransition?.event shouldBe ConsentEvent.REVOKED_AT_TRANSMITTER
            synced.rejection shouldBe Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER)
        }

        @Test
        fun `status igual no banco nao gera transicao`() {
            val consent = authorised()
            consent.syncWithTransmitter(AUTHORISED, null, later) shouldBe consent
        }

        @Test
        fun `rejeicao sem motivo informado vira CONSENT_TECHNICAL_ISSUE`() {
            authorised().syncWithTransmitter(REJECTED, null, later).rejection?.reason shouldBe RejectionReason.CONSENT_TECHNICAL_ISSUE
        }
    }

    @Test
    fun `historico conta a jornada inteira em ordem`() {
        val consent =
            Fixtures
                .consent()
                .authorise(NOW.plusSeconds(42))
                .extend(NOW.plus(Duration.ofDays(120)), NOW.plusSeconds(100))
                .revoke(NOW.plusSeconds(200))

        consent.history.map { it.event } shouldBe
            listOf(ConsentEvent.REQUESTED, ConsentEvent.AUTHORISED, ConsentEvent.EXTENDED, ConsentEvent.REVOKED_BY_USER)
        consent.history.map { it.sequence } shouldBe listOf(1, 2, 3, 4)
        consent.timeToAuthorise() shouldBe Duration.ofSeconds(42)
    }

    @Test
    fun `bloqueia leitura sem a permissao correspondente`() {
        val onlyAccounts = Fixtures.consent(groups = setOf(DataGroup.CONTAS)).authorise(NOW)
        onlyAccounts.ensureCanRead(Permission.ACCOUNTS_READ, NOW)
        assertThrows<ConsentNotActiveException> { onlyAccounts.ensureCanRead(Permission.CREDIT_CARDS_ACCOUNTS_READ, NOW) }
        assertThrows<ConsentNotActiveException> { Fixtures.consent().ensureCanRead(Permission.ACCOUNTS_READ, NOW) }
    }

    companion object {
        private val revokedByUser = Rejection(RejectionReason.CUSTOMER_MANUALLY_REVOKED, RejectedBy.USER)
        private val rejectedByUser = Rejection(RejectionReason.CUSTOMER_MANUALLY_REJECTED, RejectedBy.USER)

        @JvmStatic
        fun transitions(): List<Arguments> =
            listOf(
                Arguments.of(AWAITING_AUTHORISATION, "authorise", AUTHORISED, ConsentEvent.AUTHORISED, null),
                Arguments.of(AWAITING_AUTHORISATION, "rejectByUser", REJECTED, ConsentEvent.REJECTED_BY_USER, rejectedByUser),
                Arguments.of(AWAITING_AUTHORISATION, "revoke", REJECTED, ConsentEvent.REJECTED_BY_USER, rejectedByUser),
                Arguments.of(AUTHORISED, "revoke", REJECTED, ConsentEvent.REVOKED_BY_USER, revokedByUser),
                Arguments.of(AUTHORISED, "extend", AUTHORISED, ConsentEvent.EXTENDED, null),
                Arguments.of(AUTHORISED, "revokedAtBank", REJECTED, ConsentEvent.REVOKED_AT_TRANSMITTER, revokedByUser),
            )

        @JvmStatic
        fun forbidden(): List<Arguments> =
            listOf(
                Arguments.of(AWAITING_AUTHORISATION, "extend"),
                Arguments.of(AUTHORISED, "authorise"),
                Arguments.of(AUTHORISED, "rejectByUser"),
                Arguments.of(REJECTED, "authorise"),
                Arguments.of(REJECTED, "rejectByUser"),
                Arguments.of(REJECTED, "revoke"),
                Arguments.of(REJECTED, "extend"),
                Arguments.of(REJECTED, "revokedAtBank"),
            )
    }
}
