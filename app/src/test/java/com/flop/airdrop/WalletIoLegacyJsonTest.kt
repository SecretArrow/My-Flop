package com.flop.airdrop

import com.flop.airdrop.crypto.SecretCipher
import com.flop.airdrop.data.WalletIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Paritas format & kripto wallets.json Android <-> Node.js (main.js, spec §1–§7).
 *
 * Vektor deterministik di app/src/test/resources/wallets-json-vectors.json
 * digenerate scripts/gen_wallet_vectors.py (meniru main.js persis: AES-256-GCM
 * tanpa AAD, key v2 = SHA-256(pwBytes || "flop-wallet-fields:v2"), key v1 =
 * master key FLOP_SECRETS_KEY hex-64 / base64-32). Setiap ciphertext sudah
 * diverifikasi dekripsi balik di generator — kalau test ini gagal, paritas
 * Node ↔ Android pecah (file export/import tidak akan saling terbaca).
 *
 * Cakupan:
 *  1. Dekripsi ciphertext buatan Node: v2 (password hex-64 & utf-8), v1
 *     (master key hex-64 & base-64), mnemonic 24 kata, keystorePassword enc:v1.
 *  2. decrypt() kini v2-ONLY — ciphertext v1 lewat jalur keystorePassword
 *     WAJIB ditolak (spec main.js §3: key v1 = FLOP_SECRETS_KEY, bukan
 *     keystorePassword).
 *  3. legacyKeyFromMaster menolak bentuk master key tidak valid.
 *  4. Import file wallets.json Node utuh (2 entri): seluruh field §2 terbaca
 *     (id, mnemonic terdekripsi, derivation, address, createdAt, userAgent,
 *     faucet*, did*, keystorePassword dari file — bukan backfill).
 *  5. Import file legacy enc:v1: dengan kunci → mnemonic & keystorePassword
 *     terdekripsi; tanpa kunci → semua di-skip dengan petunjuk FLOP_SECRETS_KEY;
     kunci salah → gagal terkontrol per wallet (bukan crash).
 *  6. Export FULL_ENCRYPTED → import: roundtrip menjaga SEMUA field spec.
 */
class WalletIoLegacyJsonTest {

    private val jsonLoose = Json { ignoreUnknownKeys = true }

    private val vectors: JsonObject by lazy {
        val stream = WalletIoLegacyJsonTest::class.java.classLoader!!
            .getResourceAsStream("wallets-json-vectors.json")
            ?: error("wallets-json-vectors.json tidak ada di test resources")
        jsonLoose.parseToJsonElement(stream.readBytes().decodeToString()).jsonObject
    }

    private fun case(name: String): JsonObject =
        vectors["cases"]!!.jsonArray
            .first { it.jsonObject["name"]!!.jsonPrimitive.content == name }
            .jsonObject

    private fun s(o: JsonObject, key: String): String = o[key]!!.jsonPrimitive.content

    private val mnemonic12 = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
    private val mnemonic12B = "veteran oyster this wagon canyon tape velvet mixed hero sand dilemma purse"

    private val legacyText: String get() = s(vectors, "walletsJsonV1LegacyText")
    private val masterKey: String get() = s(case("v1_master_hex64"), "masterKey")
    private val legacyPw1: String get() = s(case("v1_keystore_password"), "plaintext")

    // ============ 1. Paritas dekripsi ciphertext buatan Node ============

    @Test
    fun `dekripsi vektor Node v2 dengan password hex64`() {
        val c = case("v2_password_hex64")
        assertEquals(s(c, "plaintext"), SecretCipher.decrypt(s(c, "ciphertext"), s(c, "password")))
    }

    @Test
    fun `dekripsi vektor Node v2 dengan password utf8`() {
        val c = case("v2_password_utf8")
        assertEquals(s(c, "plaintext"), SecretCipher.decrypt(s(c, "ciphertext"), s(c, "password")))
    }

    @Test
    fun `dekripsi vektor Node v1 dengan master key hex64`() {
        val c = case("v1_master_hex64")
        assertEquals(s(c, "plaintext"), SecretCipher.decryptV1(s(c, "ciphertext"), s(c, "masterKey")))
    }

    @Test
    fun `dekripsi vektor Node v1 dengan master key base64 32 byte`() {
        val c = case("v1_master_b64")
        assertEquals(s(c, "plaintext"), SecretCipher.decryptV1(s(c, "ciphertext"), s(c, "masterKey")))
    }

    @Test
    fun `dekripsi vektor Node mnemonic 24 kata`() {
        val c = case("v2_password_hex64_mnemonic24")
        assertEquals(s(c, "plaintext"), SecretCipher.decrypt(s(c, "ciphertext"), s(c, "password")))
    }

    @Test
    fun `dekripsi vektor Node keystorePassword enc v1`() {
        val c = case("v1_keystore_password")
        assertEquals(s(c, "plaintext"), SecretCipher.decryptV1(s(c, "ciphertext"), s(c, "masterKey")))
    }

    // ============ 2. decrypt() v2-only ============

    @Test
    fun `decrypt menolak ciphertext v1 - jalur v1 wajib lewat decryptV1`() {
        val c = case("v1_master_hex64")
        try {
            SecretCipher.decrypt(s(c, "ciphertext"), "keystorePassword-whatever")
            fail("decrypt() tidak boleh menerima enc:v1 (key v1 bukan dari keystorePassword)")
        } catch (e: IllegalArgumentException) {
            assertTrue("pesan menyebut enc:v2: ${e.message}", e.message!!.contains("enc:v2"))
        }
    }

    @Test
    fun `decrypt menolak plaintext tanpa prefix`() {
        try {
            SecretCipher.decrypt("bukan cipher", "pw")
            fail("plaintext harus ditolak")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("enc:v2"))
        }
    }

    // ============ 3. legacyKeyFromMaster ============

    @Test
    fun `legacyKeyFromMaster menerima hex64 dan base64 32 byte`() {
        assertEquals(32, SecretCipher.legacyKeyFromMaster("a".repeat(64)).size)
        assertEquals(32, SecretCipher.legacyKeyFromMaster(s(case("v1_master_b64"), "masterKey")).size)
    }

    @Test
    fun `legacyKeyFromMaster menolak bentuk tidak valid`() {
        for (bad in listOf("zz", "abc123", "a".repeat(63), "a".repeat(65))) {
            try {
                SecretCipher.legacyKeyFromMaster(bad)
                fail("harus menolak master key: $bad")
            } catch (e: IllegalArgumentException) {
                assertTrue(
                    "pesan menyebut FLOP_SECRETS_KEY: ${e.message}",
                    e.message!!.contains("FLOP_SECRETS_KEY"),
                )
            }
        }
    }

    // ============ 4. Import file wallets.json Node utuh ============

    @Test
    fun `import walletsJsonText Node - 2 entri semua field spec terbaca`() {
        val text = s(vectors, "walletsJsonText")
        val (wallets, res) = WalletIo.importFromText(text, emptyList())
        assertEquals("imported", 2, res.imported)
        assertEquals("skipped", 0, res.skipped)
        assertTrue("tanpa error: ${res.errors}", res.errors.isEmpty())

        val raw1 = jsonLoose.parseToJsonElement(text).jsonArray[0].jsonObject
        val raw2 = jsonLoose.parseToJsonElement(text).jsonArray[1].jsonObject

        // Entri 1 — one-seed (derivation null), faucet sukses, DID lengkap.
        val w1 = wallets.first { it.id == 1 }
        assertEquals("5FnYm27FXA9FSWWUay7DkLCUXHJBPECDVSgjBVXYHGYvqZaa", w1.address)
        assertEquals(null, w1.derivation)
        assertEquals(mnemonic12, w1.mnemonic)
        assertEquals("2026-11-26T20:59:28.920Z", w1.createdAt)
        assertTrue(w1.userAgent!!.contains("Chrome/131"))
        assertEquals("success", w1.faucetStatus)
        assertTrue(w1.faucetTxHash!!.startsWith("0x") && w1.faucetTxHash!!.length == 66)
        assertEquals(200, w1.faucetHttp)
        assertEquals(null, w1.faucetReason)
        assertEquals(2, w1.faucetAttempts)
        assertEquals(1, w1.faucetRequests)
        assertEquals("2026-11-26T21:00:02.480Z", w1.faucetLastAt)
        assertTrue(w1.did!!.startsWith("did:key:z6Mk"))
        assertTrue(w1.didPublicKey!!.startsWith("0x") && w1.didPublicKey!!.length == 66)
        assertTrue(w1.didAddress!!.startsWith("5"))
        assertTrue(
            "didPrivateKey terdekripsi = 0x + 64 hex",
            w1.didPrivateKey!!.startsWith("0x") && w1.didPrivateKey!!.length == 66,
        )
        assertEquals("2026-11-26T20:59:31.105Z", w1.didCreatedAt)
        assertEquals(
            "keystorePassword diambil dari file, bukan backfill acak",
            s(raw1, "keystorePassword"), w1.keystorePassword,
        )

        // Entri 2 — mode master/derivasi (derivation 50), faucet gagal.
        // mnemonic SAMA dengan entri 1 — itu disengaja: dedup v1.14 = pasangan
        // (mnemonic, derivation), bukan mnemonic saja, supaya file master-mode
        // Node (satu master mnemonic, banyak wallet //N) tetap terimpor utuh.
        val w2 = wallets.first { it.id == 51 }
        assertEquals(50, w2.derivation)
        assertEquals("5Cr7LjsgiYk3urx4D5QKRqxp7D6EW3FkCFbVeXVRuUUCUjvy", w2.address)
        assertEquals(mnemonic12, w2.mnemonic)
        assertEquals("failed", w2.faucetStatus)
        assertEquals(null, w2.faucetTxHash)
        assertEquals(null, w2.faucetHttp)
        assertEquals("limits_unreachable", w2.faucetReason)
        assertEquals(3, w2.faucetAttempts)
        assertEquals(s(raw2, "keystorePassword"), w2.keystorePassword)
    }

    // ============ 5. Import file legacy enc:v1 ============

    @Test
    fun `import file legacy enc v1 dengan FLOP_SECRETS_KEY - mnemonic dan password terdekripsi`() {
        val (wallets, res) = WalletIo.importFromText(legacyText, emptyList(), masterKey)
        assertEquals(2, res.imported)
        assertEquals(0, res.skipped)

        // Entri 201 (setengah-migrasi): keystorePassword enc:v1 → didekripsi
        // dengan master key; mnemonic enc:v2 → didekripsi dengan keystorePassword
        // HASIL dekripsi (spec main.js §3 walletForStorage).
        val a = wallets.first { it.id == 201 }
        assertEquals(legacyPw1, a.keystorePassword)
        assertEquals(mnemonic12, a.mnemonic)
        assertTrue(
            "didPrivateKey enc:v2 terdekripsi = 0x + 64 hex",
            a.didPrivateKey!!.startsWith("0x") && a.didPrivateKey!!.length == 66,
        )
        assertTrue(a.did!!.startsWith("did:key:z6Mk"))

        // Entri 202 (old-old): mnemonic masih enc:v1 (key = master key),
        // field DID tidak ada sama sekali. Mnemonic-nya BEDA dari entri 201 —
        // keduanya derivation null, jadi dedup (mnemonic, derivation) menuntut
        // mnemonic berbeda agar keduanya sah diimpor.
        val b = wallets.first { it.id == 202 }
        assertEquals(mnemonic12B, b.mnemonic)
        assertTrue(
            "keystorePassword legacy kedua = hex-64",
            Regex("^[0-9a-fA-F]{64}$").matches(b.keystorePassword),
        )
        assertTrue("password kedua beda dari pertama", b.keystorePassword != legacyPw1)
        assertEquals(null, b.didPrivateKey)
        assertEquals(null, b.did)
    }

    @Test
    fun `import file legacy TANPA kunci - semua di-skip dengan petunjuk FLOP_SECRETS_KEY`() {
        val (wallets, res) = WalletIo.importFromText(legacyText, emptyList())
        assertEquals(0, res.imported)
        assertEquals(2, res.skipped)
        assertTrue(
            "pesan mengarahkan ke FLOP_SECRETS_KEY: ${res.errors}",
            res.errors.first().contains("FLOP_SECRETS_KEY"),
        )
    }

    @Test
    fun `import file legacy kunci SALAH - gagal terkontrol per wallet`() {
        val (wallets, res) = WalletIo.importFromText(legacyText, emptyList(), "f".repeat(64))
        assertEquals(0, res.imported)
        assertEquals(2, res.skipped)
        assertTrue(
            "pesan menyebut gagal dekripsi enc:v1: ${res.errors}",
            res.errors.first().contains("gagal dekripsi enc:v1"),
        )
    }

    @Test
    fun `import file legacy dengan kunci non-hex non-base64 ditolak di level kunci`() {
        val (_, res) = WalletIo.importFromText(legacyText, emptyList(), "bukan-kunci")
        assertEquals(0, res.imported)
        assertTrue(res.errors.isNotEmpty())
    }

    // ============ 6. Roundtrip export → import menjaga semua field ============

    @Test
    fun `export FULL_ENCRYPTED lalu import menjaga semua field spec Node`() {
        val (imported1, res1) = WalletIo.importFromText(s(vectors, "walletsJsonText"), emptyList())
        assertEquals(2, res1.imported)
        val w1 = imported1.first { it.id == 1 }

        val exported = WalletIo.export(listOf(w1), WalletIo.ExportMode.FULL_ENCRYPTED)
        // seed & didPrivateKey tidak pernah polos di file export (spec §7)
        assertTrue("mnemonic tidak polos", !exported.contains(w1.mnemonic!!))
        assertTrue("didPrivateKey tidak polos", !exported.contains(w1.didPrivateKey!!))
        // keystorePassword plaintext by design (paritas main.js)
        assertTrue(exported.contains(w1.keystorePassword))

        val (imported2, res2) = WalletIo.importFromText(exported, emptyList())
        assertEquals(1, res2.imported)
        val w2 = imported2.single()
        assertEquals(w1.id, w2.id)
        assertEquals(w1.mnemonic, w2.mnemonic)
        assertEquals(w1.derivation, w2.derivation)
        assertEquals(w1.address, w2.address)
        assertEquals(w1.createdAt, w2.createdAt)
        assertEquals(w1.userAgent, w2.userAgent)
        assertEquals(w1.keystorePassword, w2.keystorePassword)
        assertEquals(w1.did, w2.did)
        assertEquals(w1.didPublicKey, w2.didPublicKey)
        assertEquals(w1.didAddress, w2.didAddress)
        assertEquals(w1.didPrivateKey, w2.didPrivateKey)
        assertEquals(w1.didCreatedAt, w2.didCreatedAt)
        assertEquals(w1.faucetStatus, w2.faucetStatus)
        assertEquals(w1.faucetTxHash, w2.faucetTxHash)
        assertEquals(w1.faucetHttp, w2.faucetHttp)
        assertEquals(w1.faucetReason, w2.faucetReason)
        assertEquals(w1.faucetAttempts, w2.faucetAttempts)
        assertEquals(w1.faucetRequests, w2.faucetRequests)
        assertEquals(w1.faucetLastAt, w2.faucetLastAt)
    }
}
