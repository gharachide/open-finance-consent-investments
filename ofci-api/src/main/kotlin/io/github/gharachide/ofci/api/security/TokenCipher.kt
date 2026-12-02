package io.github.gharachide.ofci.api.security

import io.github.gharachide.ofci.api.config.OfciProperties
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifra tokens em repouso com AES-256-GCM. Um vazamento do banco de dados não expõe
 * tokens capazes de ler dados financeiros. Em produção a chave viria de um KMS.
 */
@Component
class TokenCipher(
    properties: OfciProperties,
) {
    private val key =
        Base64.getDecoder().decode(properties.security.tokenEncryptionKey).let {
            require(it.size == 32) { "ofci.security.token-encryption-key deve ser uma chave AES-256 em Base64 (32 bytes)" }
            SecretKeySpec(it, "AES")
        }
    private val random = SecureRandom()

    fun encrypt(plain: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv)) }
        return Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain.toByteArray()))
    }

    fun decrypt(encoded: String): String {
        val bytes = Base64.getDecoder().decode(encoded)
        val cipher =
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            }
        return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
