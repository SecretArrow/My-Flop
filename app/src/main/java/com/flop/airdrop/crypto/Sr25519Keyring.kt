package com.flop.airdrop.crypto

import cash.z.ecc.android.bip39.Mnemonics
import cash.z.ecc.android.bip39.toSeed
import dev.sublab.sr25519.ExpansionMode
import dev.sublab.sr25519.MiniSecretKey
import dev.sublab.sr25519.deriveHard

/**
 * Port keyring @polkadot sr25519 ke Kotlin (byte-compatible, ExpansionMode.Ed25519).
 *
 * Alur identik main.js / spec 01:
 *   mnemonic BIP39 EN 12 kata
 *   -> miniSecret = PBKDF2-HMAC-SHA512(mnemonic, "mnemonic"+passphrase, 2048) 32 byte pertama
 *   -> keypair sr25519 (MiniSecretKey.expand(ED25519).toKeyPair())
 *   -> address SS58 prefix 42
 *   -> junction hard "N" (deriveHard, expand ulang mode Ed25519)
 */
class Sr25519Keyring {

    /** Mnemonic acak BIP39 12 kata. */
    fun generateMnemonic(): String {
        val m = Mnemonics.MnemonicCode(Mnemonics.WordCount.COUNT_12)
        val phrase = String(m.chars).trim()
        m.close()
        return phrase
    }

    /**
     * mnemonicToMiniSecret @polkadot (substrate-bip39): PBKDF2-HMAC-SHA512
     * dengan password = ENTROPY BIP39 (16 byte), salt = "mnemonic"+passphrase,
     * 2048 rounds, 64 byte; mini-secret = 32 byte pertama.
     */
    fun mnemonicToMiniSecret(mnemonic: String, passphrase: String = ""): ByteArray {
        val code = Mnemonics.MnemonicCode(mnemonic)
        try {
            val entropy = code.toEntropy()
            val gen = org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator(
                org.bouncycastle.crypto.digests.SHA512Digest()
            )
            gen.init(entropy, ("mnemonic" + passphrase).toByteArray(Charsets.UTF_8), 2048)
            val key = (gen.generateDerivedMacParameters(512) as org.bouncycastle.crypto.params.KeyParameter).key
            return key.copyOfRange(0, 32)
        } finally {
            code.close()
        }
    }

    fun keyPairFromMiniSecret(miniSecret: ByteArray): KeyPairFlop {
        val msk = MiniSecretKey.fromByteArray(miniSecret)
        val secret = msk.expand(ExpansionMode.ED25519)
        return KeyPairFlop(dev.sublab.sr25519.KeyPair(secret, secret.toPublicKey()))
    }

    /**
     * Derive junction hard "//N" — persis polkadot DeriveJunction.soft():
     * - junction numerik murni (regex ^\d+$): chainCode = bnToU8a(N, LE-256)
     *   yaitu 32 byte little-endian ("0" -> 32 byte 0x00, "5" -> 05 00 .. 00);
     * - junction string non-numerik: chainCode = compactAddLength(utf8(s))
     *   (prefix COMPACT SCALE length + bytes), di-pad/truncate ke 32 byte
     *   (chain code DeriveJunction selalu 32 byte).
     * KeyPair.deriveHard(cc, Ed25519) sudah meng-expand ulang ke KeyPair.
     */
    fun keyPairFromMnemonic(mnemonic: String, hardJunctions: List<String> = emptyList()): KeyPairFlop {
        var pair = keyPairFromMiniSecret(mnemonicToMiniSecret(mnemonic))
        for (j in hardJunctions) {
            pair = KeyPairFlop(pair.raw.deriveHard(junctionChainCode(j), ExpansionMode.ED25519))
        }
        return pair
    }

    /**
     * Chain code 32-byte untuk junction hard — port DeriveJunction.js @polkadot:
     * numerik -> bnToU8a LE-256; hex string -> fromHex; string lain ->
     * compactAddLength(utf8); >32 byte -> blake2b256. Hasil selalu 32 byte
     * (chainCode.fill(0) + set di @polkadot; string pendek tetap UTF-8
     * compact-prefix lalu zero-pad ke 32).
     */
    fun junctionChainCode(junction: String): ByteArray {
        val cc = ByteArray(32)
        val raw: ByteArray = if (junction.matches(Regex("^\\d+$"))) {
            // bnToU8a(N, { bitLength: 256, isLe: true }) — little-endian 32 byte
            var n = java.math.BigInteger(junction)
            val le = ByteArray(32)
            var i = 0
            while (n.signum() > 0 && i < 32) {
                val b = n.and(java.math.BigInteger.valueOf(0xFF)).toInt()
                le[i] = b.toByte()
                n = n.shiftRight(8)
                i++
            }
            le
        } else if (junction.startsWith("0x") || junction.startsWith("0X")) {
            val h = Hashing.fromHex(junction)
            if (h.size > 32) Hashing.blake2b256(h) else h
        } else {
            val utf8 = junction.toByteArray(Charsets.UTF_8)
            if (utf8.size > 32) {
                Hashing.blake2b256(utf8)
            } else {
                // compactAddLength: prefix COMPACT SCALE length + bytes
                val compact = ByteArray(1)
                compact[0] = (utf8.size * 4).toByte() // single-byte compact < 64
                compact + utf8
            }
        }
        System.arraycopy(raw, 0, cc, 0, minOf(raw.size, 32))
        return cc
    }
}

/**
 * Wrapper keypair: address SS58 prefix 42 + sign/verify context "substrate"
 * (padanan KeyringPair.sign @polkadot).
 */
class KeyPairFlop(val raw: dev.sublab.sr25519.KeyPair) {

    val publicKey: ByteArray get() = raw.publicKey.toByteArray()

    val address: String by lazy { Ss58Codec.encode(publicKey, 42) }

    fun sign(message: ByteArray): ByteArray {
        val ctx = dev.sublab.sr25519.SigningContext.fromContext("substrate".toByteArray())
        return raw.sign(ctx.bytes(message)).toByteArray()
    }

    fun verify(message: ByteArray, signature: ByteArray): Boolean = try {
        val ctx = dev.sublab.sr25519.SigningContext.fromContext("substrate".toByteArray())
        raw.verify(ctx.bytes(message), dev.sublab.sr25519.Signature.fromByteArray(signature))
    } catch (e: Exception) {
        false
    }

    companion object {
        /**
         * v1.20: verify sr25519 tanpa instance keypair — dipakai verifikasi
         * enclave signature receipt sesi compute-channel (pubkey miner).
         */
        fun verifyStatic(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
            val pub = dev.sublab.sr25519.PublicKey.fromByteArray(publicKey)
            val ctx = dev.sublab.sr25519.SigningContext.fromContext("substrate".toByteArray())
            pub.verify(ctx.bytes(message), dev.sublab.sr25519.Signature.fromByteArray(signature))
        } catch (e: Exception) {
            false
        }
    }
}
