package com.flop.airdrop.crypto

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Enkripsi field rahasia wallet — byte-compatible dengan main.js enc:v2 (spec 01 §3).
 *
 * Format: enc:v2:<b64(iv12)>.<b64(tag16)>.<b64(ciphertext)>
 * Key v2 = SHA-256(pwBytes || "flop-wallet-fields:v2"); pwBytes = hex-decode bila
 * password adalah hex-64, selain itu utf8. AES-256-GCM, tanpa AAD.
 *
 * Skema legacy v1 ("enc:v1:", file buatan Node lama): format wire sama, tetapi
 * key-nya MASTER KEY dari env FLOP_SECRETS_KEY (hex-64 ATAU base64 32 byte) —
 * BUKAN keystorePassword. Dekripsi v1 lewat [decryptV1]; [decrypt] kini v2-only
 * agar jalur keystorePassword tidak pernah dipakai salah untuk file v1.
 */
object SecretCipher {

    private const val PREFIX_V2 = "enc:v2:"
    private const val PREFIX_V1 = "enc:v1:"
    private const val LABEL = "flop-wallet-fields:v2"
    private val secureRandom = SecureRandom()

    fun isEncrypted(value: String?): Boolean = isEncryptedV2(value) || isEncryptedV1(value)

    fun isEncryptedV2(value: String?): Boolean =
        value != null && value.startsWith(PREFIX_V2)

    fun isEncryptedV1(value: String?): Boolean =
        value != null && value.startsWith(PREFIX_V1)

    fun fieldKeyFromPassword(password: String): ByteArray {
        val pwBytes =
            if (password.matches(Regex("^[0-9a-fA-F]{64}$"))) Hashing.fromHex(password)
            else password.toByteArray(Charsets.UTF_8)
        return Hashing.sha256(pwBytes + LABEL.toByteArray(Charsets.UTF_8))
    }

    /**
     * Key skema v1 dari master key FLOP_SECRETS_KEY: hex-64 → 32 byte,
     * atau base64 yang decode jadi 32 byte; selain itu error (main.js §3:
     * "hex 64 atau base64 32 byte"). Base64 diterima dalam bentuk standar,
     * url-safe, dan tanpa padding — setara `Buffer.from(s,'base64')` Node.
     */
    fun legacyKeyFromMaster(masterKey: String): ByteArray {
        val m = masterKey.trim()
        return when {
            m.matches(Regex("^[0-9a-fA-F]{64}$")) -> Hashing.fromHex(m)
            else -> {
                // Normalisasi gaya Node: url-safe → standar + padding yang hilang.
                val normalized = m.replace('-', '+').replace('_', '/')
                    .let { it + "=".repeat((4 - it.length % 4) % 4) }
                runCatching { java.util.Base64.getDecoder().decode(normalized) }
                    .getOrNull()?.takeIf { it.size == 32 }
                    ?: throw IllegalArgumentException(
                        "FLOP_SECRETS_KEY harus hex-64 (32 byte) atau base64 32 byte"
                    )
            }
        }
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

    /** Dekripsi skema v2 SAJA — key dari keystorePassword wallet (paritas main.js §3). */
    fun decrypt(value: String, password: String): String {
        require(isEncryptedV2(value)) { "bukan ciphertext enc:v2" }
        return gcmDecode(value.substring(PREFIX_V2.length), fieldKeyFromPassword(password))
    }

    /**
     * Dekripsi skema legacy v1 — key = master key FLOP_SECRETS_KEY, BUKAN
     * keystorePassword (main.js §3: "key = master key dari ENV OS
     * FLOP_SECRETS_KEY … BUKAN dari keystorePassword").
     */
    fun decryptV1(value: String, masterKey: String): String {
        require(isEncryptedV1(value)) { "bukan ciphertext enc:v1" }
        return gcmDecode(value.substring(PREFIX_V1.length), legacyKeyFromMaster(masterKey))
    }

    /** Payload "b64(iv).b64(tag).b64(ct)" → plaintext UTF-8 (key sudah resolved). */
    private fun gcmDecode(payload: String, key: ByteArray): String {
        val parts = payload.split(".")
        require(parts.size == 3) { "format ciphertext tidak valid" }
        val iv = java.util.Base64.getDecoder().decode(parts[0])
        val tag = java.util.Base64.getDecoder().decode(parts[1])
        val ct = java.util.Base64.getDecoder().decode(parts[2])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct + tag), Charsets.UTF_8)
    }
}
