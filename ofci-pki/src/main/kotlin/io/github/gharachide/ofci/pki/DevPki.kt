package io.github.gharachide.ofci.pki

import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.io.path.exists
import kotlin.io.path.writeText

/**
 * PKI de desenvolvimento que imita a cadeia ICP-Brasil usada no Open Finance Brasil.
 *
 * Gera uma AC raiz e três certificados finais:
 * - `mock-server`: certificado de servidor das transmissoras (TLS do back-channel);
 * - `ofci-client`: certificado de cliente do OFCI (o "BRCAC"), com o CNPJ no OID
 *   2.16.76.1.3.3 do SubjectAltName, como nos certificados e-CNPJ da ICP-Brasil;
 * - `intruder-client`: certificado válido da mesma AC, mas de outra empresa. Serve para
 *   provar que um token roubado não funciona com outro certificado (RFC 8705).
 *
 * Só para desenvolvimento e testes: em produção os certificados vêm de uma AC credenciada.
 */
object DevPki {
    /** OID do CNPJ da pessoa jurídica no SubjectAltName (DOC-ICP-04). */
    val ICP_BRASIL_CNPJ: ASN1ObjectIdentifier = ASN1ObjectIdentifier("2.16.76.1.3.3")

    /** organizationIdentifier (X.520), usado no Open Finance Brasil para o id da organização no Diretório. */
    val ORGANIZATION_IDENTIFIER: ASN1ObjectIdentifier = ASN1ObjectIdentifier("2.5.4.97")

    const val OFCI_CNPJ = "12345678000195"
    const val INTRUDER_CNPJ = "98765432000198"

    data class Files(
        val dir: Path,
    ) {
        val caCert: Path get() = dir.resolve("ca.crt")
        val serverCert: Path get() = dir.resolve("mock-server.crt")
        val serverKey: Path get() = dir.resolve("mock-server.key")
        val clientCert: Path get() = dir.resolve("ofci-client.crt")
        val clientKey: Path get() = dir.resolve("ofci-client.key")
        val intruderCert: Path get() = dir.resolve("intruder-client.crt")
        val intruderKey: Path get() = dir.resolve("intruder-client.key")

        fun exists() = listOf(caCert, serverCert, serverKey, clientCert, clientKey, intruderCert, intruderKey).all { it.exists() }
    }

    private val random = SecureRandom()

    /** Gera a PKI em [dir]. Se os arquivos já existirem, não faz nada (idempotente). */
    fun generate(
        dir: Path,
        serverNames: List<String> = listOf("localhost", "mock-transmitter"),
        force: Boolean = false,
    ): Files {
        val files = Files(dir)
        if (files.exists() && !force) return files
        java.nio.file.Files
            .createDirectories(dir)

        val caKeys = rsa()
        val caName =
            X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.C, "BR")
                .addRDN(BCStyle.O, "OFCI Dev PKI (somente teste)")
                .addRDN(BCStyle.OU, "Somente desenvolvimento - simula a ICP-Brasil")
                .addRDN(BCStyle.CN, "AC Raiz OFCI Dev")
                .build()
        val ca =
            sign(caName, caKeys, caName, caKeys.private, Duration.ofDays(3650)) { builder, utils ->
                builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
                builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
                builder.addExtension(Extension.subjectKeyIdentifier, false, utils.createSubjectKeyIdentifier(caKeys.public))
            }

        val serverKeys = rsa()
        val server =
            sign(
                X500NameBuilder(
                    BCStyle.INSTANCE,
                ).addRDN(BCStyle.C, "BR").addRDN(BCStyle.O, "Transmissoras simuladas").addRDN(BCStyle.CN, serverNames.first()).build(),
                serverKeys,
                caName,
                caKeys.private,
                Duration.ofDays(825),
            ) { builder, utils ->
                builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
                builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
                val names = serverNames.map { GeneralName(GeneralName.dNSName, it) } + GeneralName(GeneralName.iPAddress, "127.0.0.1")
                builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(names.toTypedArray()))
                builder.addExtension(Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(ca))
            }

        val (client, clientKeys) = clientCertificate("OFCI DEV - CERTIFICADO DE TESTE", OFCI_CNPJ, "ofci", caName, caKeys, ca)
        val (intruder, intruderKeys) = clientCertificate("EMPRESA INTRUSA LTDA", INTRUDER_CNPJ, "intruso", caName, caKeys, ca)

        write(files.caCert, ca)
        write(files.serverCert, server)
        write(files.serverKey, serverKeys.private)
        write(files.clientCert, client)
        write(files.clientKey, clientKeys.private)
        write(files.intruderCert, intruder)
        write(files.intruderKey, intruderKeys.private)
        return files
    }

    private fun clientCertificate(
        company: String,
        cnpj: String,
        softwareId: String,
        caName: X500Name,
        caKeys: KeyPair,
        ca: X509Certificate,
    ): Pair<X509Certificate, KeyPair> {
        val keys = rsa()
        // Subject no formato dos certificados de cliente do Open Finance Brasil (BRCAC).
        val subject =
            X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.C, "BR")
                .addRDN(BCStyle.O, company)
                .addRDN(ORGANIZATION_IDENTIFIER, "OFBBR-${java.util.UUID.nameUUIDFromBytes(cnpj.toByteArray())}")
                .addRDN(BCStyle.UID, "$softwareId-software-statement")
                .addRDN(BCStyle.SERIALNUMBER, cnpj)
                .addRDN(BCStyle.CN, "$softwareId.dev")
                .build()
        val cert =
            sign(subject, keys, caName, caKeys.private, Duration.ofDays(365)) { builder, utils ->
                builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
                builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
                val cnpjName =
                    GeneralName(GeneralName.otherName, DERSequence(arrayOf(ICP_BRASIL_CNPJ, DERTaggedObject(true, 0, DERUTF8String(cnpj)))))
                builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    GeneralNames(arrayOf(cnpjName, GeneralName(GeneralName.dNSName, "$softwareId.dev"))),
                )
                builder.addExtension(Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(ca))
            }
        return cert to keys
    }

    private fun sign(
        subject: X500Name,
        subjectKeys: KeyPair,
        issuer: X500Name,
        issuerKey: PrivateKey,
        validity: Duration,
        extensions: (JcaX509v3CertificateBuilder, JcaX509ExtensionUtils) -> Unit,
    ): X509Certificate {
        val now = Instant.now()
        val builder =
            JcaX509v3CertificateBuilder(
                issuer,
                BigInteger(128, random),
                Date.from(now.minus(Duration.ofMinutes(5))),
                Date.from(now.plus(validity)),
                subject,
                subjectKeys.public,
            )
        extensions(builder, JcaX509ExtensionUtils())
        val holder: X509CertificateHolder = builder.build(JcaContentSignerBuilder("SHA256withRSA").build(issuerKey))
        return JcaX509CertificateConverter().getCertificate(holder)
    }

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, random) }.generateKeyPair()

    private fun write(
        path: Path,
        obj: Any,
    ) {
        val out = java.io.StringWriter()
        JcaPEMWriter(
            out,
        ).use {
            it.writeObject(
                if (obj is PrivateKey) {
                    org.bouncycastle.openssl.jcajce
                        .JcaPKCS8Generator(obj, null)
                } else {
                    obj
                },
            )
        }
        path.writeText(out.toString())
    }
}

/** CLI usado pelo serviço `pki` do Docker Compose: `ofci-pki <diretório> [--force]`. */
fun main(args: Array<String>) {
    val dir = Path.of(args.firstOrNull() ?: "certs")
    val files = DevPki.generate(dir, force = "--force" in args)
    println("PKI de desenvolvimento em ${files.dir.toAbsolutePath()}:")
    Files.list(files.dir).sorted().forEach { println("  - ${it.fileName}") }
}
