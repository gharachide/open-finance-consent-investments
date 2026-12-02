package io.github.gharachide.ofci.core.domain.finance

import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import java.net.URI

/**
 * Instituição transmissora, como publicada no Diretório Central do Open Finance Brasil
 * (um Authorisation Server de um participante). O OFCI só guarda o que precisa para falar
 * com ela: issuer OIDC e base das APIs.
 */
data class Institution(
    val id: InstitutionId,
    val name: String,
    val cnpj: String,
    val issuer: URI,
    val apiBaseUrl: URI,
)
