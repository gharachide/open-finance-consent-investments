package io.github.gharachide.ofci.pki

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class DevPkiTest {
    private fun load(path: Path) =
        Files.newInputStream(path).use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }

    @Test
    fun `gera cadeia com certificado de cliente no estilo ICP-Brasil`(
        @TempDir dir: Path,
    ) {
        val files = DevPki.generate(dir)
        val ca = load(files.caCert)
        val client = load(files.clientCert)
        val server = load(files.serverCert)

        client.verify(ca.publicKey)
        server.verify(ca.publicKey)
        CertificateBinding.cnpj(client) shouldBe DevPki.OFCI_CNPJ
        client.extendedKeyUsage shouldBe listOf("1.3.6.1.5.5.7.3.2")
        server.subjectAlternativeNames.map { it[1] } shouldBe listOf("localhost", "mock-transmitter", "127.0.0.1")
    }

    @Test
    fun `thumbprint x5t#S256 identifica o certificado`(
        @TempDir dir: Path,
    ) {
        val files = DevPki.generate(dir)
        val client = load(files.clientCert)
        val intruder = load(files.intruderCert)

        CertificateBinding.thumbprint(client).length shouldBe 43
        CertificateBinding.thumbprint(client) shouldNotBe CertificateBinding.thumbprint(intruder)
        CertificateBinding.cnpj(intruder) shouldBe DevPki.INTRUDER_CNPJ
    }

    @Test
    fun `e idempotente`(
        @TempDir dir: Path,
    ) {
        val first = DevPki.generate(dir)
        val before = Files.readString(first.caCert)
        DevPki.generate(dir)
        Files.readString(first.caCert) shouldBe before
    }
}
