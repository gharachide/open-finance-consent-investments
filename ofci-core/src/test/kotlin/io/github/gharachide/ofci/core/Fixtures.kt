package io.github.gharachide.ofci.core

import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.DataGroup
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

object Fixtures {
    val NOW: Instant = Instant.parse("2026-11-20T12:00:00Z")
    val clock: Clock = Clock.fixed(NOW, ZoneOffset.UTC)
    val owner: Cpf = Cpf.of("529.982.247-25")
    val otherOwner: Cpf = Cpf.of("111.444.777-35")

    fun institution(id: String = "banco-a") =
        Institution(
            id = InstitutionId(id),
            name = id.replace('-', ' ').replaceFirstChar(Char::uppercase),
            cnpj = "11222333000181",
            issuer = URI("http://localhost/$id"),
            apiBaseUrl = URI("http://localhost/$id/open-banking"),
        )

    fun consent(
        institutionId: String = "banco-a",
        groups: Set<DataGroup> = setOf(DataGroup.CONTAS, DataGroup.CARTAO_DE_CREDITO),
        owner: Cpf = this.owner,
        createdAt: Instant = NOW,
        validity: Duration = Duration.ofDays(90),
    ) = Consent.requested(
        owner = owner,
        institutionId = InstitutionId(institutionId),
        externalId = "urn:$institutionId:${java.util.UUID.randomUUID()}",
        permissions = DataGroup.permissionsFor(groups),
        expiresAt = createdAt.plus(validity),
        now = createdAt,
    )
}
