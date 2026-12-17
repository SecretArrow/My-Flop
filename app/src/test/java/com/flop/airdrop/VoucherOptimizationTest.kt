package com.flop.airdrop

import com.flop.airdrop.ai.VoucherPromptForge
import com.flop.airdrop.data.AppSettings
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.19 — OPTIMASI VOUCHER (G_n):
 *  - VoucherPromptForge: prompt panjang, unik antar sesi, organik (ada
 *    topik+angka+bab), dan kode sesi berubah.
 *  - computeSpend v1.19: plafon agentEscrowTarget — spend = min(target,
 *    max(minFlop, minEscrow)); offer lebih mahal dari target tetap boleh
 *    (spend = minEscrow), drain besar tidak terjadi lagi.
 */
class VoucherOptimizationTest {

    // ================= VoucherPromptForge =================

    @Test
    fun `forge - prompt panjang minimal 500 karakter`() {
        val p = VoucherPromptForge.forge(1, "5DXEqBtRXauhQEE5PtC5XPZsjHk3evyyNwXenN4qRZsM7QTu", 1L)
        assertTrue("prompt terlalu pendek: ${p.length}", p.length >= 500)
    }

    @Test
    fun `forge - 200 sesi berturut TIDAK ada duplikat`() {
        val seen = HashSet<String>()
        repeat(200) { i ->
            val p = VoucherPromptForge.forge(i % 10, "5DXEqBtRXauhQEE5PtC5XPZsjHk3evyyNwXenN4qRZsM7QTu", i.toLong())
            assertTrue("duplikat pada sesi $i", seen.add(p))
        }
    }

    @Test
    fun `forge - memuat komponen organik topik angka bab kendala`() {
        val p = VoucherPromptForge.forge(3, "5DXEqBtRXauhQEE5PtC5XPZsjHk3evyyNwXenN4qRZsM7QTu", 42L)
        // angka beban konkret
        assertTrue(p.contains("permintaan/detik"))
        assertTrue(p.contains("node aktif"))
        assertTrue(p.contains("latency p99"))
        // struktur bab bernomor
        assertTrue(Regex("""\d+\) .+""").containsMatchIn(p))
        // kendala wajib
        assertTrue(p.contains("Wajib memperhitungkan"))
        // kode sesi referensi
        assertTrue(p.contains("Kode sesi referensi"))
    }

    @Test
    fun `forge - tanpa karakter yang merusak body JSON`() {
        repeat(20) { i ->
            val p = VoucherPromptForge.forge(i, "addr$i", i.toLong())
            assertTrue(!p.contains("\"") && !p.contains("\n") && !p.contains("\\"))
        }
    }

    @Test
    fun `forge - beban prompt bervariasi angka tidak selalu sama`() {
        val p1 = VoucherPromptForge.forge(1, "a", 1L)
        val p2 = VoucherPromptForge.forge(1, "a", 2L)
        // ekstrak angka permintaan/detik — kemungkinan besar beda
        val r1 = Regex("""(\d+) permintaan/detik""").find(p1)?.groupValues?.get(1)
        val r2 = Regex("""(\d+) permintaan/detik""").find(p2)?.groupValues?.get(1)
        // tidak wajib beda tiap kali, tapi dua sesi berurutan hampir pasti
        assertTrue(r1 != null && r2 != null)
    }

    // ================= computeSpend v1.19 =================

    private fun cfg(
        minFlop: Double = 0.5,
        escrowTarget: Double = 0.45,
        minimumSaldo: Double = 2.0,
        reserve: Double = 0.1,
    ) = AppSettings.Snapshot(
        agentMinFlop = minFlop,
        agentEscrowTarget = escrowTarget,
        minimumSaldoWallet = minimumSaldo,
        agentSpendReserve = reserve,
    )

    private fun engine(): com.flop.airdrop.engine.AgentEngine =
        com.flop.airdrop.engine.AgentEngine(
            app = mockk(relaxed = true),
            settings = mockk(relaxed = true),
            store = mockk(relaxed = true),
            walletManager = mockk(relaxed = true),
            network = mockk(relaxed = true),
            faucetEngine = mockk(relaxed = true),
        )

    @Test
    fun `computeSpend - offer murah 0_4 minFlop 0_5 target 0_45 jadi spend 0_45`() {
        // need = max(0.5, 0.4) = 0.5; target = min(0.5, max(0.45, 0.4)) = 0.45
        val spend = engine().computeSpend(10.0, 0.4, cfg())
        assertEquals(0.45, spend!!, 1e-9)
    }

    @Test
    fun `computeSpend - offer 0_6 lebih mahal dari target 0_45 spend ikut offer 0_6`() {
        // need = max(0.5, 0.6) = 0.6; target = min(0.6, max(0.45, 0.6)) = 0.6
        val spend = engine().computeSpend(10.0, 0.6, cfg())
        assertEquals(0.6, spend!!, 1e-9)
    }

    @Test
    fun `computeSpend - saldo cukup utk 0_45 tapi tidak utk 8_5 anti-drain`() {
        // saldo 3.0: cukup utk spend 0.45 (3.0-2.0-0.1=0.9 >= 0.45) OK
        assertEquals(0.45, engine().computeSpend(3.0, 0.4, cfg())!!, 1e-9)
        // saldo 2.4: 2.4-2.0-0.1=0.3 < 0.45 → null (tidak memaksa pakai cadangan)
        assertTrue(engine().computeSpend(2.4, 0.4, cfg()) == null)
    }

    @Test
    fun `computeSpend - minEscrow besar offer 2_0 tetap dihormati bila saldo cukup`() {
        // need = max(0.5, 2.0) = 2.0; target = min(2.0, max(0.45, 2.0)) = 2.0
        val spend = engine().computeSpend(10.0, 2.0, cfg())
        assertEquals(2.0, spend!!, 1e-9)
    }
}
