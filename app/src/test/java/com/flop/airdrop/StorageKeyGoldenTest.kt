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
 *
 * v1.17.3 FIX fixture: alamat & pubkey Alice sebelumnya PALSU (alamat
 * 5GrwvaSF5subak… gagal checksum SS58 → Ss58Codec.decode lempar
 * IllegalArgumentException; hex "d43593a715f53194…" juga bukan pubkey Alice).
 * Kini memakai Alice sr25519 ASLI polkadot-js (terverifikasi independen via
 * python substrate-interface Keypair.create_from_uri('//Alice')):
 *   address : 5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY
 *   pubkey  : d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d
 */
class StorageKeyGoldenTest {

    /** Alice sr25519 polkadot-js — address & pubkey terverifikasi substrate-interface. */
    private val aliceAddress = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"
    private val alicePubHex = "d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d"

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
        // Python: hashlib.blake2b(bytes.fromhex(alicePubHex), digest_size=16).hexdigest()
        //  = "de1e86a9a8c739864cf3cc5ec2bea59f"
        val pub = Hashing.fromHex(alicePubHex)
        assertEquals(Hashing.toHex(pub), Hashing.toHex(Ss58Codec.decode(aliceAddress).second))
        assertEquals("de1e86a9a8c739864cf3cc5ec2bea59f", Hashing.toHex(Hashing.blake2b128(pub)))
        // Key utuh memuat komponen blake2b128 yang benar pada posisi 32..48:
        val key = net().systemAccountKey(aliceAddress)
        // twox128("System")||twox128("Account") = 32 byte pertama dikunci test lain.
        // "0x" + (16+16+16+32) byte = 2 + 2*80 = 162 hex chars.
        assertEquals(2 + 2 * 80, key.length)
        assertEquals("de1e86a9a8c739864cf3cc5ec2bea59f" + Hashing.toHex(pub), key.substring(2 + 64))
    }

    @Test
    fun `systemAccountKey tidak sama dengan versi bug lama`() {
        // Regression guard: key baru WAJIB berbeda dari key yang dihasilkan
        // implementasi lama (blake2b256(pub)[:16]) — bila sama, fix tercederai.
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
