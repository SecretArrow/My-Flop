package com.flop.airdrop.crypto

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * DID key Ed25519 (did:key:z6Mk...) — port fungsi DID main.js (spec 01 §4).
 *
 * - Pair ed25519 wallet: no-derivation -> seed = miniSecret mnemonic;
 *   derivation "//N" -> Ed25519HDKD hard-derive polkadot
 *   (keyHdkdEd25519): seed' = blake2b-256(compactAddLength("Ed25519HDKD")
 *   || seed || cc32).
 * - did:key = multibase base58btc multicodec 0xed01 || pubkey.
 * - didAddress = SS58 prefix 42 dari pubkey ed25519.
 * - Verifikasi: sign "flop-did-verify|<addr>|<ts>" harus valid.
 */
object DidKey {

    val MULTICODEC_ED25519_PUB: ByteArray = byteArrayOf(0xed.toByte(), 0x01.toByte())

    /** did:key:z6Mk... dari public key Ed25519 32-byte. */
    fun fromPublicKey(publicKey: ByteArray): String {
        require(publicKey.size == 32) { "ed25519 pubkey must be 32 bytes" }
        return "did:key:z" + Base58.encode(MULTICODEC_ED25519_PUB + publicKey)
    }

    /** Decode did:key -> public key 32-byte. */
    fun decode(did: String): ByteArray {
        require(did.startsWith("did:key:z")) { "not a did:key:z multibase" }
        val bytes = Base58.decode(did.substring("did:key:z".length))
        require(bytes.size == 34 && bytes[0] == 0xed.toByte() && bytes[1] == 0x01.toByte()) {
            "invalid ed25519-pub multicodec"
        }
        return bytes.copyOfRange(2, 34)
    }

    /** didAddress (SS58 prefix 42) dari pubkey ed25519. */
    fun didAddress(publicKey: ByteArray): String = Ss58Codec.encode(publicKey, 42)

    /**
     * Seed Ed25519 wallet (didPrivateKey):
     * - no derivation: seed = miniSecret mnemonic.
     * - derivation "//N": Ed25519HDKD hard (polkadot keyHdkdEd25519):
     *   seed' = blake2b-256( compactAddLength("Ed25519HDKD") || seed || cc )
     *   di mana compactAddLength("Ed25519HDKD") = 0x2c || "Ed25519HDKD" (11 byte,
     *   compact single-byte 11*4=0x2c) dan cc = chain code 32-byte junction
     *   (numerik: bnToU8a LE-256 — lihat Sr25519Keyring.junctionChainCode).
     *   (Persis @polkadot util-crypto keyHdkdEd25519: blake2AsU8a(union(HDKD, seed, cc)).)
     */
    fun deriveSeed(miniSecret: ByteArray, hardJunctions: List<String> = emptyList()): ByteArray {
        require(miniSecret.size == 32)
        var seed = miniSecret.copyOf()
        for (j in hardJunctions) {
            val cc = Sr25519Keyring().junctionChainCode(j)
            val hdkd = "Ed25519HDKD".toByteArray(Charsets.UTF_8)
            // compactAddLength: 11 < 64 -> prefix single-byte compact = 11*4 = 0x2c
            val prefix = byteArrayOf((hdkd.size * 4).toByte()) + hdkd
            seed = Hashing.blake2b256(prefix + seed + cc)
        }
        return seed
    }

    /** Pair Ed25519 RFC8032 dari seed 32-byte (BouncyCastle, deterministik). */
    class Ed25519Pair(seed: ByteArray) {
        private val priv = Ed25519PrivateKeyParameters(seed, 0)
        val publicKey: ByteArray = priv.generatePublicKey().encoded

        fun sign(message: ByteArray): ByteArray {
            val signer = Ed25519Signer()
            signer.init(true, priv)
            signer.update(message, 0, message.size)
            return signer.generateSignature()
        }

        fun verify(message: ByteArray, signature: ByteArray): Boolean = try {
            val signer = Ed25519Signer()
            signer.init(false, priv.generatePublicKey())
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * buildDidFields — persis main.js: buat pair ed25519 dari mnemonic(+derivasi),
     * did = did:key multibase, verifikasi round-trip decode, dan sign sample
     * "flop-did-verify|<walletAddr>|<now>" yang harus valid.
     */
    fun buildDidFields(
        walletAddress: String,
        miniSecret: ByteArray,
        derivation: String?,
        storePrivateKey: Boolean,
        nowMs: Long
    ): Map<String, String> {
        val junctions = derivation
            ?.split("//")
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val seed = deriveSeed(miniSecret, junctions)
        val pair = Ed25519Pair(seed)
        val pub = pair.publicKey
        val did = fromPublicKey(pub)
        check(decode(did).contentEquals(pub)) { "verifikasi DID gagal (decode != public key)" }
        val sample = "flop-did-verify|$walletAddress|$nowMs".toByteArray()
        val sig = pair.sign(sample)
        check(pair.verify(sample, sig)) { "verifikasi tanda tangan DID gagal" }
        val fields = linkedMapOf(
            "did" to did,
            "didPublicKey" to Hashing.toHex0x(pub),
            "didAddress" to Ss58Codec.encode(pub, 42),
            "didCreatedAt" to java.time.Instant.ofEpochMilli(nowMs).toString(),
        )
        if (storePrivateKey) fields["didPrivateKey"] = Hashing.toHex0x(seed)
        return fields
    }
}
