package io.github.gharachide.ofci.api

import io.github.gharachide.ofci.mock.MockTransmitterApplication
import io.github.gharachide.ofci.pki.DevPki
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.pem.PemSslStoreBundle
import org.springframework.boot.ssl.pem.PemSslStoreDetails
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext

/*
 * Ambiente compartilhado pelos testes ponta a ponta: PKI de desenvolvimento, PostgreSQL real
 * (embedded-postgres), banco simulado com mTLS de verdade e a API do OFCI. Tudo no mesmo
 * processo e sem Docker. O contexto Spring da API é reaproveitado entre as classes de teste.
 */

private val cpfSequence = AtomicInteger(100_000_000)

/** Cada teste usa um CPF novo (com dígitos verificadores válidos), para não depender da ordem de execução. */
fun newUser(): String {
    val base = cpfSequence.incrementAndGet().toString().map { it - '0' }

    fun digit(digits: List<Int>): Int {
        val sum = digits.mapIndexed { i, d -> d * (digits.size + 1 - i) }.sum()
        return (sum * 10 % 11).let { if (it == 10) 0 else it }
    }
    val d1 = digit(base)
    val d2 = digit(base + d1)
    return (base + d1 + d2).joinToString("")
}

private fun freePort() = ServerSocket(0).use { it.localPort }

val API_PORT = freePort()
val MTLS_PORT = freePort()
val FRONT_PORT = freePort()
val FRONT = "http://localhost:$FRONT_PORT"
val API = "http://localhost:$API_PORT"

private val pkiDir: Path = Files.createTempDirectory("ofci-pki")
val pki: DevPki.Files = DevPki.generate(pkiDir)

private val postgres: EmbeddedPostgres = EmbeddedPostgres.start()

private val mockContext: ConfigurableApplicationContext =
    SpringApplicationBuilder(MockTransmitterApplication::class.java)
        .properties("spring.config.name=${MockTransmitterApplication.CONFIG_NAME}")
        .run(
            // Argumentos de linha de comando têm precedência sobre o mock-transmitter.yml.
            "--PKI_DIR=$pkiDir",
            "--server.port=$MTLS_PORT",
            "--mock.front-channel-port=$FRONT_PORT",
            "--mock.mtls-base-url=https://localhost:$MTLS_PORT",
            "--mock.public-base-url=$FRONT",
            "--mock.front-channel-base-url=$FRONT",
            "--mock.clients.ofci.jwks-uri=$API/.well-known/jwks.json",
            "--mock.clients.ofci.redirect-uris[0]=$API/api/v1/consents/callback",
            "--mock.clients.ofci.webhook-base-url=$API",
            "--mock.payments.processing-delay=200ms",
            "--mock.payments.tick=100ms",
            // O classpath de teste tem JDBC e Flyway da API; o mock não usa banco.
            "--spring.autoconfigure.exclude=" +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
        ).also { ctx ->
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    ctx.close()
                    postgres.close()
                },
            )
        }

fun pem(path: Path): java.security.cert.X509Certificate =
    Files.newInputStream(path).use {
        java.security.cert.CertificateFactory
            .getInstance("X.509")
            .generateCertificate(it) as java.security.cert.X509Certificate
    }

/** SSLContext que confia na AC raiz de desenvolvimento e, opcionalmente, apresenta um certificado de cliente. */
fun sslContext(
    cert: Path?,
    key: Path?,
): SSLContext {
    val keyStore = cert?.let { PemSslStoreDetails.forCertificate("file:$it").withPrivateKey("file:$key") }
    val trustStore = PemSslStoreDetails.forCertificate("file:${pki.caCert}")
    return SslBundle.of(PemSslStoreBundle(keyStore, trustStore)).createSslContext()
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureObservability
abstract class EndToEndBase {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            check(mockContext.isActive)
            registry.add("server.port") { API_PORT }
            registry.add("PKI_DIR") { pkiDir.toString() }
            registry.add("spring.datasource.url") { postgres.getJdbcUrl("postgres", "postgres") }
            registry.add("spring.datasource.username") { "postgres" }
            registry.add("spring.datasource.password") { "postgres" }
            registry.add("ofci.directory.url") { "$FRONT/directory" }
            registry.add("ofci.redirect-uri") { "$API/api/v1/consents/callback" }
            // Os testes chamam os jobs diretamente; webhooks cuidam do resto
            registry.add("ofci.lifecycle.sync-interval") { "1h" }
            registry.add("ofci.lifecycle.payment-poll-interval") { "1h" }
        }
    }
}
