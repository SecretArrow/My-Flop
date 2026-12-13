package com.flop.airdrop

import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.ParticipantProfile
import com.flop.airdrop.data.ParticipantStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit test ParticipantEngine pure-logic + ParticipantStore (v1.4.0).
 * Engine menyimpan referensi settings/engine Android-bound → di-mock
 * relaxed (pola mockk test v1.3.0); fungsi yang dites (computeScore /
 * computeTier / checkEligibility / parseAmountFromBody) tidak menyentuhnya.
 * ParticipantStore diuji persistensi nyata via mock JsonStore yang
 * mengarahkan `dir` ke TemporaryFolder.
 */
class ParticipantTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newStore(dir: File): JsonStore = mockk<JsonStore>().also {
        every { it.dir } returns dir
        io.mockk.coEvery { it.load<Map<String, ParticipantProfile>>(any(), any(), any()) } answers {
            val f = firstArg<File>()
            if (!f.exists()) thirdArg()
            else JsonStoreFileIo.read(f, secondArg(), thirdArg())
        }
        io.mockk.coEvery { it.save<Map<String, ParticipantProfile>>(any(), any(), any()) } answers {
            JsonStoreFileIo.write(firstArg<File>(), secondArg(), thirdArg<Map<String, ParticipantProfile>>())
        }
    }

    private fun newEngine(dir: File): com.flop.airdrop.engine.ParticipantEngine =
        com.flop.airdrop.engine.ParticipantEngine(
            store = ParticipantStore(newStore(dir)),
            settings = mockk(relaxed = true),
            engine = mockk(relaxed = true),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
        )

    // ---------- Pure logic ----------

    @Test
    fun skor_claim30Spend30Sesi20Recency20() {
        val e = newEngine(tmp.newFolder())
        val now = System.currentTimeMillis()
        // 10 klaim + 10 spend + 10 sesi + aktif barusan = 30+30+20+20 = 100
        val p = ParticipantProfile(
            walletId = 1,
            address = "a".repeat(48),
            firstSeenMs = now - 86_400_000L,
            faucetClaims = 10, spendOk = 10, sessionsBought = 10,
            lastActiveMs = now - 1000L,
        )
        assertEquals(100, e.computeScore(p, now))
        // tanpa aktivitas apapun = 0
        val kosong = ParticipantProfile(2, "b".repeat(48), now)
        assertEquals(0, e.computeScore(kosong, now))
        // 1 klaim + 1 spend + 0 sesi + aktif 3 hari lalu = 3+3+0+10 = 16
        val sedikit = ParticipantProfile(
            3, "c".repeat(48), now,
            faucetClaims = 1, spendOk = 1,
            lastActiveMs = now - 3 * 86_400_000L,
        )
        assertEquals(16, e.computeScore(sedikit, now))
    }

    @Test
    fun tier_pembukaAktifVeteranInti() {
        val e = newEngine(tmp.newFolder())
        assertEquals("Pemula", e.computeTier(0))
        assertEquals("Pemula", e.computeTier(24))
        assertEquals("Aktif", e.computeTier(25))
        assertEquals("Aktif", e.computeTier(59))
        assertEquals("Veteran", e.computeTier(60))
        assertEquals("Veteran", e.computeTier(84))
        assertEquals("Inti", e.computeTier(85))
        assertEquals("Inti", e.computeTier(100))
    }

    @Test
    fun eligibility_alasanLengkap() {
        val e = newEngine(tmp.newFolder())
        val now = System.currentTimeMillis()
        // alamat pendek + saldo kurang + belum klaim → 3 alasan, tidak eligible
        val p = ParticipantProfile(1, "pendek", now)
        val (ok, reasons) = e.checkEligibility(p, balanceFlop = 0.001, minBalanceFlop = 0.05)
        assertTrue(!ok)
        assertEquals(3, reasons.size)
        // alamat valid + saldo cukup + pernah klaim → eligible tanpa alasan
        val baik = ParticipantProfile(
            2, "f".repeat(48), now,
            faucetClaims = 2, lastActiveMs = now,
        )
        val (ok2, reasons2) = e.checkEligibility(baik, balanceFlop = 1.0, minBalanceFlop = 0.05)
        assertTrue(ok2)
        assertTrue(reasons2.isEmpty())
    }

    @Test
    fun parseAmountFromBody_amountKlaim() {
        assertEquals(0.75, com.flop.airdrop.engine.ParticipantEngine.parseAmountFromBody("""{"amount":0.75,"txHash":"0x1"}"""), 1e-9)
        assertEquals(0.0, com.flop.airdrop.engine.ParticipantEngine.parseAmountFromBody("""{"txHash":"0x1"}"""), 1e-9)
        assertEquals(0.0, com.flop.airdrop.engine.ParticipantEngine.parseAmountFromBody(""), 1e-9)
        assertEquals(0.0, com.flop.airdrop.engine.ParticipantEngine.parseAmountFromBody("rusak"), 1e-9)
    }

    // ---------- ParticipantStore mutators & persist ----------

    @Test
    fun store_applyClaimSpendSession_danPersistMuatUlang() = runBlocking {
        val dir = tmp.newFolder()
        val store = ParticipantStore(newStore(dir))
        store.load()
        store.applyClaim("addr-1", 1, ok = true, amountFlop = 0.5)
        store.applyClaim("addr-1", 1, ok = false, amountFlop = 0.0)
        store.applySpend("addr-1", 1, ok = true, amountFlop = 0.2)
        store.applySession("addr-1", 1)

        val p = store.profileOf("addr-1")!!
        assertEquals(1, p.faucetClaims)
        assertEquals(1, p.faucetFails)
        assertEquals(1, p.spendOk)
        assertEquals(1, p.sessionsBought)
        assertEquals(0.5, p.totalFlopClaimed, 1e-9)
        assertEquals(0.2, p.totalFlopSpent, 1e-9)

        // restart: instance baru membaca file yang sama
        val store2 = ParticipantStore(newStore(dir))
        store2.load()
        val p2 = store2.profileOf("addr-1")!!
        assertEquals(1, p2.faucetClaims)
        assertEquals(1, p2.sessionsBought)
        assertEquals(0.5, p2.totalFlopClaimed, 1e-9)
    }
}
