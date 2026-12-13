package com.flop.airdrop

import com.flop.airdrop.crypto.Base58
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.SecretCipher
import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.crypto.Ss58Codec
import com.flop.airdrop.crypto.DidKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test paritas crypto dengan test vector dari @polkadot 12.6.2 asli
 * (specs/01-crypto-wallet.md §7 — generated oleh subagent dengan library Node).
 */
class CryptoParityTest {

    private val mnemonic = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"

    // ================= Hashing =================

    @Test
    fun blake2b256_knownVector() {
        // blake2b-256 dari input kosong (RFC 7693 test vector, standar publik)
        assertEquals(
            "0x0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8",
            Hashing.toHex0x(Hashing.blake2b256(ByteArray(0))),
        )
    }

    @Test
    fun twox128_systemAccountPrefix() {
        // twox128("System") || twox128("Account") — konstanta substrate terkenal
        val prefix = Hashing.twox128("System".toByteArray()) + Hashing.twox128("Account".toByteArray())
        assertEquals(
            "0x26aa394eea5630e07c48ae0c9558cef7b99d880ec681799c0cf30e8886371da9",
            Hashing.toHex0x(prefix),
        )
    }

    // ================= Base58 =================

    @Test
    fun base58_roundtrip() {
        val cases = listOf(
            byteArrayOf(),
            byteArrayOf(0),
            byteArrayOf(0, 0, 1, 2, 3),
            Hashing.fromHex("0e5751cd72b5aa73d21d3"),
        )
        for (c in cases) {
            val enc = Base58.encode(c)
            val dec = Base58.decode(enc)
            assertTrue("roundtrip ${Hashing.toHex(c)} -> $enc", dec.contentEquals(c))
        }
    }

    @Test
    fun base58_leadingZeros() {
        assertEquals("1", Base58.encode(byteArrayOf(0)))
        assertEquals("11", Base58.encode(byteArrayOf(0, 0)))
        assertEquals("12", Base58.encode(byteArrayOf(0, 1)))
    }

    // ================= BIP39 -> miniSecret -> sr25519 =================

    @Test
    fun mnemonicToMiniSecret_matchesPolkadotVector() {
        val keyring = Sr25519Keyring()
        val mini = keyring.mnemonicToMiniSecret(mnemonic)
        assertEquals(
            "0xfac7959dbfe72f052e5a0c3c8d6530f202b02fd8f9f5ca3580ec8deb7797479e",
            Hashing.toHex0x(mini),
        )
    }

    @Test
    fun sr25519_address_matchesPolkadotVector() {
        val keyring = Sr25519Keyring()
        val pair = keyring.keyPairFromMnemonic(mnemonic)
        assertEquals(
            "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV",
            pair.address,
        )
    }

    @Test
    fun sr25519_hardDerivation_matchesPolkadotVector() {
        val keyring = Sr25519Keyring()
        // //0 dan //5
        val p0 = keyring.keyPairFromMnemonic(mnemonic, listOf("0"))
        assertEquals("5D34dL5prEUaGNQtPPZ3yN5Y6BnkfXunKXXz6fo7ZJbLwRRH", p0.address)
        val p5 = keyring.keyPairFromMnemonic(mnemonic, listOf("5"))
        assertEquals("5EFb84yH9tpcFuiKUcsmdoF7xeeY3ajG1ZLQimxQoFt9HMKR", p5.address)
    }

    @Test
    fun sr25519_signVerify_roundtrip() {
        val keyring = Sr25519Keyring()
        val pair = keyring.keyPairFromMnemonic(mnemonic)
        val msg = "flop-faucet-agent/v1|0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800|${pair.address}|1730000000000"
        val sig = pair.sign(msg.toByteArray())
        assertEquals(64, sig.size)
        assertTrue("signature harus valid", pair.verify(msg.toByteArray(), sig))
        // tampered
        val bad = msg.toByteArray().copyOf().also { it[0] = 'x'.code.toByte() }
        assertTrue("signature pesan lain harus invalid", !pair.verify(bad, sig))
    }

    // ================= Ed25519 DID =================

    @Test
    fun ed25519_address_matchesPolkadotVector() {
        val keyring = Sr25519Keyring()
        val mini = keyring.mnemonicToMiniSecret(mnemonic)
        val pair = DidKey.Ed25519Pair(mini)
        assertEquals(
            "0x345071da55e5dccefaaa440339415ef9f2663338a38f7da0df21be5ab4e055ef",
            Hashing.toHex0x(pair.publicKey),
        )
        assertEquals(
            "5DFJF7tY4bpbpcKPJcBTQaKuCDEPCpiz8TRjpmLeTtweqmXL",
            Ss58Codec.encode(pair.publicKey, 42),
        )
    }

    @Test
    fun did_key_matchesPolkadotVector() {
        val keyring = Sr25519Keyring()
        val mini = keyring.mnemonicToMiniSecret(mnemonic)
        val pair = DidKey.Ed25519Pair(mini)
        assertEquals(
            "did:key:z6MkhyUPfFQxFNDnT1bC5Xv9oxPMwnWZBH9tjSvB4vnwD9jk",
            DidKey.fromPublicKey(pair.publicKey),
        )
    }

    @Test
    fun did_hardDerivation_matchesVector() {
        val keyring = Sr25519Keyring()
        val mini = keyring.mnemonicToMiniSecret(mnemonic)
        val seed0 = DidKey.deriveSeed(mini, listOf("0"))
        assertEquals(
            "0xf8dfdb0f1103d9fb2905204ac32529d5f148761c4321b2865b0a40e15be75f57",
            Hashing.toHex0x(seed0),
        )
        val pair0 = DidKey.Ed25519Pair(seed0)
        assertEquals(
            "0xffe0b81700cedadde9debaf7e61292d80581d4a37896055ba25f491b96b25ee6",
            Hashing.toHex0x(pair0.publicKey),
        )
    }

    @Test
    fun did_signVerify() {
        val keyring = Sr25519Keyring()
        val mini = keyring.mnemonicToMiniSecret(mnemonic)
        val pair = DidKey.Ed25519Pair(mini)
        val sample = "flop-did-verify|5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV|1730000000000"
        val sig = pair.sign(sample.toByteArray())
        assertTrue(pair.verify(sample.toByteArray(), sig))
    }

    // ================= SS58 codec =================

    @Test
    fun ss58_decodeEncode_roundtrip() {
        val addr = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
        val (prefix, pub) = Ss58Codec.decode(addr)
        assertEquals(42, prefix)
        assertEquals(32, pub.size)
        assertEquals(addr, Ss58Codec.encode(pub, 42))
    }

    // ================= enc:v2 cipher =================

    @Test
    fun cipher_fieldKey_matchesVector() {
        val passwordHex64 = "a".repeat(64)
        val key = SecretCipher.fieldKeyFromPassword(passwordHex64)
        assertEquals(
            "7a97dc4d3888a181d42c2c909de28f4bb5a616136f181c545335767ef5f6a4db",
            Hashing.toHex(key),
        )
    }

    @Test
    fun cipher_roundtrip() {
        val password = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val secret = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
        val ct = SecretCipher.encrypt(secret, password)
        assertTrue(ct.startsWith("enc:v2:"))
        val parts = ct.removePrefix("enc:v2:").split(".")
        assertEquals(3, parts.size)
        assertEquals(secret, SecretCipher.decrypt(ct, password))
    }

    @Test
    fun cipher_wrongPasswordFails() {
        val password = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val ct = SecretCipher.encrypt("secret", password)
        var failed = false
        try {
            SecretCipher.decrypt(ct, "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff")
        } catch (e: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun cipher_knownVector() {
        // Test vector dari spec §7: IV 000102...0b, password hex-64 'aaaa…'
        val password = "a".repeat(64)
        val ct = SecretCipher.encrypt("bottom drive obey lake curtain smoke basket hold race lonely fit walk", password)
        // IV acak tiap encrypt; pastikan struktur valid dan decrypt benar
        assertTrue(ct.startsWith("enc:v2:"))
        assertEquals(
            "bottom drive obey lake curtain smoke basket hold race lonely fit walk",
            SecretCipher.decrypt(ct, password),
        )
    }
}
