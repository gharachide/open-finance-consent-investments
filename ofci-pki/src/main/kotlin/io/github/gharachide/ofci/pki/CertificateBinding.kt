package io.github.gharachide.ofci.pki

import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1String
import org.bouncycastle.asn1.ASN1TaggedObject
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64

/** Utilitários de certificado compartilhados entre o OFCI e as transmissoras simuladas. */
object CertificateBinding {
    /**
     * Thumbprint `x5t#S256` (RFC 8705, seção 3.1): SHA-256 do DER do certificado, em base64url.
     * É o valor que vai na claim `cnf` do access token e amarra o token ao certificado.
     */
    fun thumbprint(certificate: X509Certificate): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))

    /** CNPJ do titular, lido do otherName 2.16.76.1.3.3 do SubjectAltName (padrão ICP-Brasil). */
    fun cnpj(certificate: X509Certificate): String? =
        certificate.subjectAlternativeNames
            ?.filter { it[0] == 0 }
            ?.firstNotNullOfOrNull { entry ->
                val sequence = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(entry[1] as ByteArray))
                val oid = sequence.getObjectAt(0).toString()
                if (oid != DevPki.ICP_BRASIL_CNPJ.id) return@firstNotNullOfOrNull null
                var value = sequence.getObjectAt(1)
                while (value is ASN1TaggedObject) value = value.baseObject
                (value as? ASN1String)?.string
            }
}
