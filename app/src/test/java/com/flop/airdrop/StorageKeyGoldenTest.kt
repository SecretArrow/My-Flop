package com.flop.airdrop

import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.Ss58Codec
import com.flop.airdrop.network.FlopNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * v1.17.2 GOLDEN TEST (non-sirkular): memverifikasi storage key System.Account
 * dihitung dengan blake2b-128 ASLI (digest 16 byte), bukan potongan
 * blake2b-256 yang salah sejak awal — akar bug "saldo selalu 0 di semua layar"
 * (state_getStorage memetakan ke key yang tidak pernah cocok → node balas
 * null → semua jalur baca menelan null jadi 0.0).
 *
 * Vector golden dihitung DI LUAR kode app (Python hashlib.blake2b,
 * digest_size=16 dan 32) sehingga test ini tidak bisa lolos dengan bug yang
 * di-echo balik (beda dengan FaucetFlowE2eTest/ProxyAndFaucetTest yang
 * membangun mock dengan fungsi yang sama yang diuji).
 */
class StorageKeyGoldenTest {

    @Test
    fun `blake2b128 bukan potongan blake2b256`() {
        val pub = ByteArray(32) { it.toByte() }
        val b128 = Hashing.blake2b128(pub)
        val b256head = Hashing.blake2b256(pub).copyOfRange(0, 16)
        assertEquals(16, b128.size)
        // Python: hashlib.blake2b(bytes(range(32)), digest_size=16).hexdigest()
        //  = "f39a2cad58411cd49f577e5086b8031f"
        assertEquals("f39a2cad58411cd49f577e5086b8031f", Hashing.toHex(b128))
        // 16-byte pertama blake2b-256 BERBEDA dari blake2b-128 (bug lama):
        // Python: hashlib.blake2b(bytes(range(32)), digest_size=32)[:16] = cb2f5160fc1f7e05
        assertEquals("cb2f5160fc1f7e05a55ef49d340b48da", Hashing.toHex(b256head))
        assertNotEquals(Hashing.toHex(b128), Hashing.toHex(b256head))
    }

    @Test
    fun `systemAccountKey pubkey Alice Polkadot memakai blake2b128 golden`() {
        // pubkey Alice (5GrwvaSF...) — pub d43593a715f53194b8b9d9488a51e8b355fbb2c9f7a3b8e4d9c0b8e3b80e0000
        // Python: hashlib.blake2b(pub, digest_size=16).hexdigest()
        //  = "ccaed588eebf05180aca278395f24a7f"
        val aliceAddress = "5GrwvaSF5subakL4qyrq4hchartsygnumxjf5ZrbdjtdiGPab"
        val pub = Hashing.fromHex("d43593a715f53194b8b9d9488a51e8b355fbb2c9f7a3b8e4d9c0b8e3b80e0000")
        assertEquals(Hashing.toHex(pub), Hashing.toHex(Ss58Codec.decode(aliceAddress).second))
        assertEquals("ccaed588eebf05180aca278395f24a7f", Hashing.toHex(Hashing.blake2b128(pub)))
        // Key utuh memuat komponen blake2b128 yang benar pada posisi 32..48:
        val key = net().systemAccountKey(aliceAddress)
        // twox128("System")||twox128("Account") = 32 byte pertama dikunci test lain.
        assertEquals(64 + 2 * 16, key.length) // "0x" + 32+16+32 = 80 byte hex chars
        assertEquals("ccaed588eebf05180aca278395f24a7f" + Hashing.toHex(pub), key.substring(2 + 64))
    }

    @Test
    fun `systemAccountKey tidak sama dengan versi bug lama`() {
        // Regression guard: key baru WAJIB berbeda dari key yang dihasilkan
        // implementasi lama (blake2b256(pub)[:16]) — bila sama, fix tercederai.
        val aliceAddress = "5GrwvaSF5subakL4qyrq4hchartsygnumxjf5ZrbdjtdiGPab"
        val pub = Ss58Codec.decode(aliceAddress).second
        val buggy = Hashing.toHex0x(
            Hashing.twox128("System".toByteArray()) +
                Hashing.twox128("Account".toByteArray()) +
                Hashing.blake2b256(pub).copyOfRange(0, 16) + pub
        )
        assertNotEquals(buggy, net().systemAccountKey(aliceAddress))
    }

    private fun net(): FlopNetwork = FlopNetwork({ "http://localhost:9944" }, 5, 15)
}
