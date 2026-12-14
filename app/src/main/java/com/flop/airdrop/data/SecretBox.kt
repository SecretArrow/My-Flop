package com.flop.airdrop.data

import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/**
 * Kunci per-install untuk enkripsi SecretCipher data yang tidak punya password
 * alami (file proxy ber-kredensial + secret DataStore) — v1.13, audit 05 P0-1/P0-2.
 *
 * Key = hex-64 acak (SecureRandom 32 byte), dibuat sekali dan disimpan di
 * filesDir/.secretbox_key. SecretCipher menerima hex-64 sebagai kunci mentah
 * (fieldKeyFromPassword) — skema enc tetap AES-256-GCM enc:v2, TIDAK ada
 * crypto baru.
 *
 * Catatan desain (paritas wallets.json Node): file kunci berada satu direktori
 * dengan data. Perlindungan efektif untuk kebocoran file TUNGGAL (proxy*.txt
 * atau preferences_pb yang di-export/dicopy sendirian tidak bisa dibaca);
 * bukan terhadap akses penuh filesDir (rooted) — risiko yang sama dengan
 * keystorePassword wallets.json (by-design, kompatibel main.js), diterima
 * supaya tetap bisa di-unit-test di JVM (AndroidKeyStore tidak tersedia di
 * unit test; menambah path Keystore terpisah = dependensi test ganda).
 */
class SecretBox(private val dir: File) {

    private val cached = AtomicReference<String?>(null)

    /** Kunci hex-64 — load sekali, buat bila belum ada. Gagal baca = buat baru. */
    fun key(): String = cached.get() ?: loadOrCreate().also { cached.set(it) }

    private fun loadOrCreate(): String {
        val f = File(dir, KEY_FILE)
        val existing = runCatching {
            if (f.exists()) f.readText().trim() else null
        }.getOrNull()
        if (existing != null && existing.matches(Regex("^[0-9a-f]{64}$"))) return existing
        val fresh = HashingHex.random64()
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$KEY_FILE.tmp")
            java.io.FileOutputStream(tmp).use {
                it.write(fresh.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!tmp.renameTo(f)) {
                java.io.FileOutputStream(f).use {
                    it.write(fresh.toByteArray(Charsets.UTF_8))
                    it.fd.sync()
                }
                tmp.delete()
            }
        }
        return fresh
    }

    companion object {
        const val KEY_FILE = ".secretbox_key"
    }
}

/** Helper hex kecil — pakai Hashing yang sudah ada, tanpa dependensi baru. */
private object HashingHex {
    private val random = SecureRandom()
    fun random64(): String {
        val b = ByteArray(32)
        random.nextBytes(b)
        return com.flop.airdrop.crypto.Hashing.toHex(b)
    }
}
