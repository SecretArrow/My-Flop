package com.flop.airdrop.crypto

/**
 * Hashing & encoding primitives: blake2b (via BouncyCastle), twox128 (xxhash64),
 * base58btc, hex, SS58 checksum. Semua static, thread-safe.
 */
object Hashing {

    fun blake2b256(data: ByteArray): ByteArray {
        val digest = org.bouncycastle.crypto.digests.Blake2bDigest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    fun blake2b512(data: ByteArray): ByteArray {
        val digest = org.bouncycastle.crypto.digests.Blake2bDigest(512)
        digest.update(data, 0, data.size)
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    /**
     * blake2b-128 (digest 16 byte) — hasher Blake2_128Concat Substrate untuk
     * storage key System.Account. v1.17.2 FIX: sebelumnya key dihitung dengan
     * blake2b256(pub)[:16] yang secara matematis BERBEDA dari blake2b-128
     * (digest size adalah bagian parameter block Blake2, RFC 7693), sehingga
     * semua query state_getStorage memetakan ke key yang tidak pernah cocok →
     * node mengembalikan null → saldo selalu terbaca 0 di seluruh layar.
     * Golden vector (pubkey Alice Polkadot d43593a7…b80e0000):
     *   blake2b128 = ccaed588eebf05180aca278395f24a7f
     */
    fun blake2b128(data: ByteArray): ByteArray {
        val digest = org.bouncycastle.crypto.digests.Blake2bDigest(128)
        digest.update(data, 0, data.size)
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    /** twox64 = xxhash64 dengan seed, LE (implementasi inline — see XxHash64 below). */
    fun twox64(data: ByteArray, seed: Int): ByteArray {
        val h = XxHash64.hash64(data, seed.toLong() and 0xFFFFFFFFL)
        val out = ByteArray(8)
        for (i in 0 until 8) out[i] = ((h ushr (8 * i)) and 0xFF).toByte()
        return out
    }

    /** twox128: xxhash64(seed 0) || xxhash64(seed 1), little endian. */
    fun twox128(data: ByteArray): ByteArray = twox64(data, 0) + twox64(data, 1)

    fun sha256(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)

    fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }

    fun toHex0x(bytes: ByteArray): String = "0x" + toHex(bytes)

    fun fromHex(hex: String): ByteArray {
        val h = if (hex.startsWith("0x") || hex.startsWith("0X")) hex.substring(2) else hex
        // Perilaku hexToU8a @polkadot/util: panjang ganjil → nibble '0' ditambahkan
        // di belakang (trailing), jadi "abc" -> "abc0" -> byte ...30.
        val padded = if (h.length % 2 == 0) h else h + "0"
        val out = ByteArray(padded.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(padded[i * 2], 16)
            val lo = Character.digit(padded[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex char" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/**
 * xxHash64 XXH64 — implementasi referensi (twox-hash crate / @polkadot xxhash64),
 * pure Kotlin. Dipakai untuk twox128 substrate hashing (xxh64 seed 0 || xxh64 seed 1).
 *
 * Konstanta referensi XXH64 (two's complement Kotlin Long):
 *   P1 = 0x9E3779B185EBCA87, P2 = 0xC2B2AE3D27D4EB4F, P3 = 0x165667B19E3779F9,
 *   P4 = 0x85EBCA77C2B2AE63, P5 = 0x27D4EB2F165667C5.
 */
object XxHash64 {
    private const val P1 = -0x61C8864E7A143579L    // 0x9E3779B185EBCA87
    private const val P2 = -0x3D4D51C2D82B14B1L    // 0xC2B2AE3D27D4EB4F
    private const val P3 = 0x165667B19E3779F9L
    private const val P4 = -0x7A1435883D4D519DL    // 0x85EBCA77C2B2AE63
    private const val P5 = 0x27D4EB2F165667C5L

    private fun getLong(buf: ByteArray, i: Int): Long {
        var v = 0L
        for (b in 7 downTo 0) v = (v shl 8) or (buf[i + b].toLong() and 0xFF)
        return v
    }

    private fun getInt(buf: ByteArray, i: Int): Int {
        var v = 0
        for (b in 3 downTo 0) v = (v shl 8) or (buf[i + b].toInt() and 0xFF)
        return v
    }

    private fun rotl(x: Long, r: Int): Long = (x shl r) or (x ushr (64 - r))

    private fun round(acc: Long, input: Long): Long =
        rotl(acc + input * P2, 31) * P1

    /** mergeRound referensi: h = (h ^ round(P1, v)) * P1 + P4. */
    private fun mergeRound(acc: Long, val_: Long): Long =
        (acc xor (P1 * rotl(val_ * P2, 31))) * P1 + P4

    fun hash64(input: ByteArray, seed: Long = 0): Long {
        val len = input.size
        var i = 0
        var h64: Long
        if (len >= 32) {
            val limit = len - 32
            var v1 = seed + P1 + P2
            var v2 = seed + P2
            var v3 = seed
            var v4 = seed - P1
            do {
                v1 = round(v1, getLong(input, i).also { i += 8 })
                v2 = round(v2, getLong(input, i).also { i += 8 })
                v3 = round(v3, getLong(input, i).also { i += 8 })
                v4 = round(v4, getLong(input, i).also { i += 8 })
            } while (i <= limit)
            h64 = rotl(v1, 1) + rotl(v2, 7) + rotl(v3, 12) + rotl(v4, 18)
            h64 = mergeRound(h64, v1)
            h64 = mergeRound(h64, v2)
            h64 = mergeRound(h64, v3)
            h64 = mergeRound(h64, v4)
        } else {
            h64 = seed + P5
        }
        h64 += len
        while (i + 8 <= len) {
            val k1 = round(0, getLong(input, i))
            i += 8
            h64 = h64 xor k1
            h64 = rotl(h64, 27) * P1 + P4
        }
        if (i + 4 <= len) {
            h64 = h64 xor ((getInt(input, i).toLong() and 0xFFFFFFFFL) * P1)
            i += 4
            h64 = rotl(h64, 23) * P2 + P3
        }
        while (i < len) {
            h64 = h64 xor ((input[i].toLong() and 0xFF) * P5)
            i++
            h64 = rotl(h64, 11) * P1
        }
        h64 = h64 xor (h64 ushr 33)
        h64 *= P2
        h64 = h64 xor (h64 ushr 29)
        h64 *= P3
        h64 = h64 xor (h64 ushr 32)
        return h64
    }
}
