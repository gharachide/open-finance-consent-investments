package io.github.gharachide.ofci.mock.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "mock")
data class MockProperties(
    /** Base HTTPS com mTLS (back-channel): PAR, token e APIs do Open Finance. */
    val mtlsBaseUrl: String = "https://localhost:8443",
    /**
     * Base HTTP do front-channel: tela de autorização (navegador), descoberta OIDC, JWKS e
     * Diretório. Também é o `issuer`. No Docker Compose o back-channel do OFCI usa
     * `mock-transmitter`, mas o navegador só enxerga `localhost`, por isso há duas URLs.
     */
    val publicBaseUrl: String = "http://localhost:8081",
    val frontChannelBaseUrl: String? = null,
    /** Porta HTTP adicional do front-channel. 0 desliga o conector extra (testes com MockMvc). */
    val frontChannelPort: Int = 8081,
    val clients: Map<String, ClientProperties> = emptyMap(),
    val banks: List<BankProperties> = emptyList(),
    val payments: PaymentProperties = PaymentProperties(),
) {
    data class PaymentProperties(
        /** Tempo entre RCVD → ACCP → ACSC, para a liquidação ser assíncrona como no SPI. */
        val processingDelay: java.time.Duration = java.time.Duration.ofSeconds(1),
        /** Saldo inicial de cada pagador. */
        val defaultBalance: java.math.BigDecimal = java.math.BigDecimal("5000.00"),
        val webhooksEnabled: Boolean = true,
    )

    data class ClientProperties(
        val jwksUri: String,
        val redirectUris: List<String>,
        /** CNPJ esperado no certificado de cliente (OID 2.16.76.1.3.3), como o Diretório amarra o software ao certificado. */
        val cnpj: String,
        /** Base para os webhooks de notificação da iniciadora. */
        val webhookBaseUrl: String? = null,
    )

    data class BankProperties(
        val id: String,
        val name: String,
        val compeCode: String,
        val cnpj: String,
    )
}
