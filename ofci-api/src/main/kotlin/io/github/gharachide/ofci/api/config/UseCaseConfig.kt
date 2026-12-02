package io.github.gharachide.ofci.api.config

import io.github.gharachide.ofci.api.config.OfciProperties
import io.github.gharachide.ofci.core.application.port.AccountsGateway
import io.github.gharachide.ofci.core.application.port.AuthorizationSessionRepository
import io.github.gharachide.ofci.core.application.port.ConsentEvents
import io.github.gharachide.ofci.core.application.port.ConsentGateway
import io.github.gharachide.ofci.core.application.port.ConsentRepository
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.application.port.Telemetry
import io.github.gharachide.ofci.core.application.port.TokenVault
import io.github.gharachide.ofci.core.application.usecase.CompleteAuthorization
import io.github.gharachide.ofci.core.application.usecase.ConsentContext
import io.github.gharachide.ofci.core.application.usecase.ExtendConsent
import io.github.gharachide.ofci.core.application.usecase.GetConsent
import io.github.gharachide.ofci.core.application.usecase.ListConsents
import io.github.gharachide.ofci.core.application.usecase.ReadAccounts
import io.github.gharachide.ofci.core.application.usecase.RequestConsent
import io.github.gharachide.ofci.core.application.usecase.RevokeConsent
import io.github.gharachide.ofci.core.application.usecase.SyncConsents
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** Liga os casos de uso (Kotlin puro, sem Spring) aos adaptadores. */
@Configuration
class UseCaseConfig {
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun consentContext(
        directory: InstitutionDirectory,
        gateway: ConsentGateway,
        consents: ConsentRepository,
        sessions: AuthorizationSessionRepository,
        vault: TokenVault,
        events: ConsentEvents,
        clock: Clock,
        telemetry: Telemetry,
    ) = ConsentContext(directory, gateway, consents, sessions, vault, events, clock, telemetry)

    @Bean fun requestConsent(ctx: ConsentContext) = RequestConsent(ctx)

    @Bean fun completeAuthorization(ctx: ConsentContext) = CompleteAuthorization(ctx)

    @Bean fun revokeConsent(ctx: ConsentContext) = RevokeConsent(ctx)

    @Bean fun extendConsent(ctx: ConsentContext) = ExtendConsent(ctx)

    @Bean fun syncConsents(ctx: ConsentContext) = SyncConsents(ctx)

    @Bean fun listConsents(ctx: ConsentContext) = ListConsents(ctx)

    @Bean fun getConsent(ctx: ConsentContext) = GetConsent(ctx)

    @Bean
    fun readAccounts(
        ctx: ConsentContext,
        accounts: AccountsGateway,
        sync: SyncConsents,
    ) = ReadAccounts(ctx, accounts, sync)

    @Bean
    fun consolidatePortfolio(
        ctx: ConsentContext,
        investments: io.github.gharachide.ofci.core.application.port.InvestmentsGateway,
        sync: SyncConsents,
        events: io.github.gharachide.ofci.core.application.port.InvestmentEvents,
    ) = io.github.gharachide.ofci.core.application.usecase
        .ConsolidatePortfolio(ctx, investments, sync, events)

    // ---------- Pix Automático ----------

    @Bean
    fun paymentContext(
        directory: InstitutionDirectory,
        gateway: io.github.gharachide.ofci.core.application.port.AutomaticPaymentsGateway,
        consents: io.github.gharachide.ofci.core.application.port.RecurringConsentRepository,
        payments: io.github.gharachide.ofci.core.application.port.RecurringPaymentRepository,
        sessions: AuthorizationSessionRepository,
        events: io.github.gharachide.ofci.core.application.port.PaymentEvents,
        clock: Clock,
        telemetry: Telemetry,
        properties: OfciProperties,
    ) = io.github.gharachide.ofci.core.application.usecase.PaymentContext(
        directory,
        gateway,
        consents,
        payments,
        sessions,
        events,
        clock,
        properties.initiator.ispb,
        telemetry,
    )

    @Bean fun requestRecurringConsent(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .RequestRecurringConsent(ctx)

    @Bean fun completeRecurringAuthorization(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .CompleteRecurringAuthorization(ctx)

    @Bean fun scheduleCharge(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .ScheduleCharge(ctx)

    @Bean fun retryCharge(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .RetryCharge(ctx)

    @Bean fun cancelCharge(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .CancelCharge(ctx)

    @Bean fun revokeRecurringConsent(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .RevokeRecurringConsent(ctx)

    @Bean fun handlePaymentNotification(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .HandlePaymentNotification(ctx)

    @Bean fun syncAutomaticPayments(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .SyncAutomaticPayments(ctx)

    @Bean fun recurringQueries(ctx: io.github.gharachide.ofci.core.application.usecase.PaymentContext) =
        io.github.gharachide.ofci.core.application.usecase
            .RecurringQueries(ctx)
}
