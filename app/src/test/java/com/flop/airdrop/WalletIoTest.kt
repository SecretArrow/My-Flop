package com.flop.airdrop

import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test WalletIo (data/WalletIo.kt, 424 LOC) — engine export/import wallet
 * ke/dari file teks. SEBELUM audit ini WalletIo sama sekali TIDAK punya test
 * (temuan audit 06 lapisan A: gap P1) padahal modul ini menangani MNEMONIC
 * TERENKRIPSI (enc:v2) — bug di sini = seed phrase hilang/tak terbaca saat
 * migrasi antar device (paritas format main.js, terkait audit 01 crypto).
 *
 * Yang diuji (fungsi murni, TANPA Context — persis seperti KDoc WalletIo:
 * "Fungsi murni, tanpa Context"):
 *  1. Roundtrip FULL_ENCRYPTED: export mengenkripsi mnemonic (enc:v2, tidak
 *     plaintext di file) lalu import mendekripsi kembali lewat
 *     keystorePassword yang ikut tertulis di file.
 *  2. Roundtrip PLAINTEXT + CSV (layout 5 kolom) termasuk re-import.
 *  3. Import dua kolom address,mnemonic DAN kebalikannya mnemonic,address.
 *  4. Dedup terhadap existing (address sama / mnemonic sama).
 *  5. Validasi: address wajib mulai '5' & panjang >= 40; mnemonic harus
 *     12/15/18/21/24 kata; baris mnemonic polos tanpa address ditolak
 *     dengan petunjuk format; teks kosong error jelas.
 *  6. Alokasi id: id dari file yang bentrok dengan existing dialokasikan ulang
 *     (bukan menimpa id wallet lama).
 *  7. exportFileName mengikuti mode export (pola nama, bukan isi).
 */
class WalletIoTest {

    private val mnemonic12 = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
    private val mnemonic12b = "veteran oyster this wagon canyon tape velvet mixed hero sand dilemma purse"

    /** Address SS58-like valid utk WalletIo (mulai '5', panjang >= 40). */
    private fun addr(n: Int): String = "5WalletTest" + n.toString().padStart(3, '0') + "x".repeat(40)

    private fun wallet(id: Int, address: String, mnemonic: String? = null, password: String = "pw-$id") = Wallet(
        id = id,
        mnemonic = mnemonic,
        address = address,
        createdAt = "2026-01-01T00:00:00Z",
        keystorePassword = password,
    )

    // ================= 1. FULL_ENCRYPTED roundtrip =================

    @Test
    fun `export FULL_ENCRYPTED menyimpan mnemonic terenkripsi bukan plaintext`() {
        val text = WalletIo.export(
            listOf(wallet(1, addr(1), mnemonic12, password = "secret-pw-1")),
            WalletIo.ExportMode.FULL_ENCRYPTED,
        )
        // seed phrase TIDAK boleh muncul polos di file export
        assertFalse("mnemonic tidak boleh plaintext di file", text.contains(mnemonic12))
        assertFalse("frasa mnemonic tidak boleh muncul polos", text.contains("bottom drive obey"))
        // field mnemonic harus berformat enc:v2 (AES-256-GCM, paritas main.js)
        val arr = Json.parseToJsonElement(text) as JsonArray
        val obj = arr[0] as JsonObject
        val mnemField = obj["mnemonic"].toString().trim('"')
        assertTrue("field mnemonic berprefix enc:v2: $mnemField", mnemField.startsWith("enc:v2:"))
    }

    @Test
    fun `import FULL_ENCRYPTED mendekripsi mnemonic kembali via keystorePassword file`() {
        val w = wallet(7, addr(7), mnemonic12, password = "secret-pw-7")
        val text = WalletIo.export(listOf(w), WalletIo.ExportMode.FULL_ENCRYPTED)

        val (wallets, res) = WalletIo.importFromText(text, emptyList())

        assertEquals(1, res.imported)
        assertEquals(0, res.skipped)
        val got = wallets.first { it.address == addr(7) }
        assertEquals("mnemonic terdekripsi utuh", mnemonic12, got.mnemonic)
        assertEquals("keystorePassword ikut terbaca dari file", "secret-pw-7", got.keystorePassword)
    }

    @Test
    fun `import wallet terenkripsi TANPA keystorePassword di-skip dengan pesan jelas`() {
        val w = wallet(1, addr(1), mnemonic12, password = "pw-x")
        val enc = WalletIo.export(listOf(w), WalletIo.ExportMode.FULL_ENCRYPTED)
        // kasus file hasil edit manual: field keystorePassword dibuang
        val arr = Json.parseToJsonElement(enc) as JsonArray
        val obj = (arr[0] as JsonObject).toMutableMap()
        obj.remove("keystorePassword")
        val stripped = JsonArray(listOf(JsonObject(obj))).toString()

        val (wallets, res) = WalletIo.importFromText(stripped, emptyList())

        assertEquals("tidak ada yang diimpor", 0, res.imported)
        assertEquals(1, res.skipped)
        assertEquals("daftar tidak bertambah", 0, wallets.size)
        assertTrue(
            "pesan menjelaskan password hilang: ${res.errors}",
            res.errors.first().contains("keystorePassword"),
        )
    }

    // ================= 2. PLAINTEXT & CSV roundtrip =================

    @Test
    fun `export PLAINTEXT memuat mnemonic polos dan import roundtrip`() {
        val w = wallet(2, addr(2), mnemonic12)
        val text = WalletIo.export(listOf(w), WalletIo.ExportMode.PLAINTEXT)

        assertTrue("mode plaintext memang polos (per KDoc: khusus migrasi)", text.contains(mnemonic12))

        val (wallets, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(1, res.imported)
        assertEquals(mnemonic12, wallets.first { it.address == addr(2) }.mnemonic)
    }

    @Test
    fun `export CSV berformat header lima kolom dan import roundtrip`() {
        val w = wallet(3, addr(3), mnemonic12)
        val text = WalletIo.export(listOf(w), WalletIo.ExportMode.CSV)

        assertTrue("header CSV sesuai KDoc", text.startsWith("id,address,derivation,mnemonic,createdAt\n"))
        assertTrue("address ikut tertulis", text.contains(addr(3)))

        val (wallets, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(1, res.imported)
        val got = wallets.first { it.address == addr(3) }
        assertEquals(mnemonic12, got.mnemonic)
    }

    // ================= 3. CSV dua kolom (dua urutan) =================

    @Test
    fun `import CSV dua kolom address koma mnemonic`() {
        val text = "${addr(4)},$mnemonic12"
        val (wallets, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(1, res.imported)
        assertEquals(mnemonic12, wallets.first { it.address == addr(4) }.mnemonic)
    }

    @Test
    fun `import CSV dua kolom kebalikan mnemonic koma address tetap dikenali`() {
        val text = "$mnemonic12,${addr(5)}"
        val (wallets, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(1, res.imported)
        assertEquals(addr(5), wallets.first { it.mnemonic == mnemonic12 }.address)
    }

    // ================= 4. dedup terhadap existing =================

    @Test
    fun `import dedup address sama dengan existing - dilewati tanpa error terpisah`() {
        val existing = listOf(wallet(1, addr(1), mnemonic12))
        val text = """[{"id":9,"address":"${addr(1)}","mnemonic":"$mnemonic12b"}]"""

        val (wallets, res) = WalletIo.importFromText(text, existing)

        assertEquals(0, res.imported)
        assertEquals(1, res.skipped)
        assertTrue("duplikat biasa tidak menghasilkan error", res.errors.isEmpty())
        assertEquals("daftar tidak bertambah", 1, wallets.size)
    }

    @Test
    fun `import dedup mnemonic sama walau address beda - dilewati`() {
        val existing = listOf(wallet(1, addr(1), mnemonic12))
        val text = """[{"id":9,"address":"${addr(9)}","mnemonic":"$mnemonic12"}]"""

        val (wallets, res) = WalletIo.importFromText(text, existing)

        assertEquals(0, res.imported)
        assertEquals(1, res.skipped)
        assertEquals(1, wallets.size)
    }

    // ================= 5. validasi =================

    @Test
    fun `import address tidak valid ditolak dengan pesan address`() {
        val text = """[{"id":1,"address":"5short","mnemonic":"$mnemonic12"}]"""
        val (_, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(0, res.imported)
        assertEquals(1, res.skipped)
        assertTrue("pesan menyebut address: ${res.errors}", res.errors.first().contains("address"))
    }

    @Test
    fun `import mnemonic jumlah kata salah ditolak`() {
        val bad = mnemonic12.removeSuffix(" walk") // 11 kata
        val text = """[{"id":1,"address":"${addr(11)}","mnemonic":"$bad"}]"""
        val (_, res) = WalletIo.importFromText(text, emptyList())
        assertEquals(0, res.imported)
        assertTrue("pesan menyebut mnemonic: ${res.errors}", res.errors.first().contains("mnemonic"))
    }

    @Test
    fun `import baris mnemonic polos tanpa address ditolak dengan petunjuk format`() {
        val (_, res) = WalletIo.importFromText(mnemonic12, emptyList())
        assertEquals(0, res.imported)
        assertEquals(1, res.skipped)
        assertTrue(
            "petunjuk format mnemonic,address: ${res.errors}",
            res.errors.first().contains("mnemonic,address"),
        )
    }

    @Test
    fun `import teks kosong error jelas tanpa skip`() {
        val (_, res) = WalletIo.importFromText("   ", emptyList())
        assertEquals(0, res.imported)
        assertEquals(0, res.skipped)
        assertTrue("pesan menyebut kosong: ${res.errors}", res.errors.first().contains("kosong"))
    }

    // ================= 6. alokasi id =================

    @Test
    fun `import id dari file yang bentrok dengan existing dialokasikan ulang`() {
        val existing = listOf(wallet(1, addr(1), mnemonic12))
        val text = """[{"id":1,"address":"${addr(2)}","mnemonic":"$mnemonic12b"}]"""

        val (wallets, res) = WalletIo.importFromText(text, existing)

        assertEquals(1, res.imported)
        val got = wallets.first { it.address == addr(2) }
        assertEquals("id bentrok → sequence berikutnya (max existing 1 → 2)", 2, got.id)
    }

    // ================= 7. nama file export =================

    @Test
    fun `exportFileName mengikuti mode export`() {
        val ts = 1_767_225_600_000L
        val enc = WalletIo.exportFileName(WalletIo.ExportMode.FULL_ENCRYPTED, ts)
        val plain = WalletIo.exportFileName(WalletIo.ExportMode.PLAINTEXT, ts)
        val csv = WalletIo.exportFileName(WalletIo.ExportMode.CSV, ts)
        assertTrue(enc.matches(Regex("wallets-encrypted-\\d{8}-\\d{6}\\.json")))
        assertTrue(plain.matches(Regex("wallets-plain-\\d{8}-\\d{6}\\.json")))
        assertTrue(csv.matches(Regex("wallets-\\d{8}-\\d{6}\\.csv")))
        assertFalse("mode berbeda → nama file berbeda", enc == plain || plain == csv)
    }
}
