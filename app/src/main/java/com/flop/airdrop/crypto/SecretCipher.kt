package com.flop.airdrop.crypto

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Enkripsi field rahasia wallet — byte-compatible dengan main.js enc:v2 (spec 01 §3).
 *
 * Format: enc:v2:<b64(iv12)>.<b64(tag16)>.<b64(ciphertext)>
 * Key = SHA-256(pwBytes || "flop-wallet-fields:v2"); pwBytes = hex-decode bila
 * password adalah hex-64, selain itu utf8. AES-256-GCM, tanpa AAD.
 */
object SecretCipher {

    private const val PREFIX_V2 = "enc:v2:"
    private const val PREFIX_V1 = "enc:v1:"
    private const val LABEL = "flop-wallet-fields:v2"
    private val secureRandom = SecureRandom()

    fun isEncrypted(value: String?): Boolean =
        value != null && (value.startsWith(PREFIX_V2) || value.startsWith(PREFIX_V1))

    fun fieldKeyFromPassword(password: String): ByteArray {
        val pwBytes =
            if (password.matches(Regex("^[0-9a-fA-F]{64}$"))) Hashing.fromHex(password)
            else password.toByteArray(Charsets.UTF_8)
        return Hashing.sha256(pwBytes + LABEL.toByteArray(Charsets.UTF_8))
    }

    fun encrypt(value: String, password: String): String {
        val key = fieldKeyFromPassword(password)
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ByteArray(0))
        val ctAndTag = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val ct = ctAndTag.copyOfRange(0, ctAndTag.size - 16)
        val tag = ctAndTag.copyOfRange(ctAndTag.size - 16, ctAndTag.size)
        return PREFIX_V2 +
            java.util.Base64.getEncoder().encodeToString(iv) + "." +
            java.util.Base64.getEncoder().encodeToString(tag) + "." +
            java.util.Base64.getEncoder().encodeToString(ct)
    }

    fun decrypt(value: String, password: String): String {
        val prefix = when {
            value.startsWith(PREFIX_V2) -> PREFIX_V2
            value.startsWith(PREFIX_V1) -> PREFIX_V1
            else -> throw IllegalArgumentException("bukan ciphertext enc:")
        }
        val parts = value.substring(prefix.length).split(".")
        require(parts.size == 3) { "format ciphertext tidak valid" }
        val iv = java.util.Base64.getDecoder().decode(parts[0])
        val tag = java.util.Base64.getDecoder().decode(parts[1])
        val ct = java.util.Base64.getDecoder().decode(parts[2])
        val key = fieldKeyFromPassword(password)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct + tag), Charsets.UTF_8)
    }
}
