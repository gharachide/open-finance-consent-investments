package io.github.gharachide.ofci.api.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties(prefix = "ofci")
data class OfciProperties(
    /** `client_id` do OFCI no Diretório do Open Finance Brasil. */
    val clientId: String,
    val redirectUri: String,
    val directory: DirectoryProperties = DirectoryProperties(),
    /** Instituições fixas, usadas quando o Diretório não está configurado ou não responde. */
    val institutions: List<InstitutionProperties> = emptyList(),
    val security: SecurityProperties = SecurityProperties(),
    val transmitter: TransmitterProperties = TransmitterProperties(),
    val initiator: InitiatorProperties = InitiatorProperties(),
) {
    /** Dados da iniciadora de pagamentos (o OFCI), usados no `endToEndId` e em `cnpjInitiator`. */
    data class InitiatorProperties(
        val ispb: String = "12345678",
        val cnpj: String = "12345678000195",
    )

    data class DirectoryProperties(
        /** Base do Diretório de participantes (em produção, `https://data.directory.openbankingbrasil.org.br`). */
        val url: String? = null,
        val refreshInterval: Duration = Duration.ofMinutes(5),
    )

    data class InstitutionProperties(
        val id: String,
        val name: String,
        val cnpj: String,
        /** Issuer OIDC; a descoberta é feita em `{issuer}/.well-known/openid-configuration`. */
        val issuer: String,
        val apiBaseUrl: String,
    )

    data class SecurityProperties(
        /** Chave privada RSA (PEM) usada para assinar client_assertion e request objects. Vazio = gera uma chave efêmera. */
        val signingKeyPath: String? = null,
        /** Chave AES-256 (Base64) usada para cifrar os tokens das transmissoras em repouso. */
        val tokenEncryptionKey: String = "",
    )

    data class TransmitterProperties(
        val connectTimeout: Duration = Duration.ofSeconds(2),
        val readTimeout: Duration = Duration.ofSeconds(5),
    )
}
