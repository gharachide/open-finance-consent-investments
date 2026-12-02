package io.github.gharachide.ofci.mock

import io.github.gharachide.ofci.mock.MockTransmitterApplication.Companion.CONFIG_NAME
import io.github.gharachide.ofci.mock.config.MockProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

/**
 * Transmissoras simuladas do Open Finance Brasil.
 *
 * Um único processo hospeda vários bancos fictícios (`/{bankId}/...`), cada um com seu
 * servidor de autorização (PAR + PKCE + private_key_jwt), API de Consentimentos v3, Accounts v2
 * e Pagamentos Automáticos v2 (Pix Automático). Os dados são gerados de forma determinística a
 * partir do CPF, então qualquer CPF válido funciona e sempre vê os mesmos números.
 */
@SpringBootApplication
@EnableConfigurationProperties(MockProperties::class)
@org.springframework.scheduling.annotation.EnableScheduling
class MockTransmitterApplication {
    companion object {
        const val CONFIG_NAME = "mock-transmitter"
    }
}

fun main(args: Array<String>) {
    runApplication<MockTransmitterApplication>(*args) {
        // Nome próprio para o arquivo de configuração: permite subir o mock no mesmo classpath
        // da API do OFCI nos testes ponta a ponta sem conflito de application.yml.
        setDefaultProperties(mapOf("spring.config.name" to CONFIG_NAME))
    }
}
