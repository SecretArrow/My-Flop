package com.flop.airdrop.crypto

/**
 * SS58 address format substrate, checksum blake2b-512 dengan prefix "SS58PRE".
 * Prefix 42 (generic substrate). Mendukung pubkey 32-byte (sr25519/ed25519).
 *
 * Format: body = prefix || pubkey ; checksum = blake2b512("SS58PRE" || body)[0..checkLen]
 * checkLen: body length <= 32 -> 2, <= 64 -> 4 (kita pakai 2 untuk prefix 42).
 */
object Ss58Codec {

    private const val PREFIX = 42
    private const val SS58PRE = "SS58PRE"

    fun encode(publicKey: ByteArray, prefix: Int = PREFIX): String {
        require(publicKey.size == 32) { "pubkey must be 32 bytes" }
        val prefixBytes = prefixBody(prefix)
        val body = prefixBytes + publicKey
        val checksum = Hashing.blake2b512(SS58PRE.toByteArray() + body)
        return Base58.encode(body + checksum.copyOfRange(0, 2))
    }

    fun decode(address: String): Pair<Int, ByteArray> {
        val data = Base58.decode(address)
        require(data.size >= 35) { "ss58 too short" }
        // simple prefix: 0-63 single byte
        val prefix = data[0].toInt() and 0xFF
        require(prefix < 64) { "unsupported ss58 prefix format" }
        val body = data.copyOfRange(0, 33)
        val checksum = data.copyOfRange(33, 35)
        val expect = Hashing.blake2b512(SS58PRE.toByteArray() + body).copyOfRange(0, 2)
        require(checksum.contentEquals(expect)) { "invalid ss58 checksum" }
        return prefix to data.copyOfRange(1, 33)
    }

    private fun prefixBody(prefix: Int): ByteArray = byteArrayOf(prefix.toByte())
}
