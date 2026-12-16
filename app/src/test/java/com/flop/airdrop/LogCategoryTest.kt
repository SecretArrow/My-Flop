package com.flop.airdrop

import com.flop.airdrop.engine.LogHub
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Test v1.5.3: filter kategori tugas di tab Logs — [LogHub.categoryOf]
 * memetakan pesan log nyata (string persis dari engine) ke kategori:
 * REQ FAUCET / BELANJA FLOP / RECOVERY / REFILL / SETUP / OTHER.
 * Urutan presedensi ikut diuji (refill sebelum faucet, TX sebelum belanja).
 */
class LogCategoryTest {

    // ================= REQ FAUCET =================

    @Test
    fun `pesan klaim faucet per wallet masuk FAUCET`() {
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("AUTORUN faucet #3 5Test1…abcd: klaim OK"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("AUTORUN faucet #3 5Test1…abcd: klaim gagal"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("#7 5Abc…def0 klaim dihentikan user (attempt 2/3)"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("#7 5Abc…def0 daily_cap"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("cek voucher dihentikan (stop) pada 4/10"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("AUTORUN saldo: 10 wallet, total 3.2500 FLOP"))
        assertEquals(LogHub.LogCategory.FAUCET, LogHub.categoryOf("AUTORUN siklus #2 mulai — 10 wallet eligible (mode=automatic)"))
    }

    // ================= BELANJA FLOP =================

    @Test
    fun `pesan sesi spend dan drain masuk BELANJA`() {
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("sesi #2 5Xyz…9988 miner=flop-node-1 spend=0.50 runId=r1"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("AUTORUN spend: 2/10 sesi sukses"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("auto-spend ok: 1 sesi selesai"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("drain selesai: tidak ada offer usable untuk miner kosong"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("AUTORUN spend: tidak ada offer usable — skip"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("belanja FLOP: sesi OK (tx abc123)"))
        // v1.17.3: label baru "belanja beruntun" (pengganti drain) + label lama
        // tetap dienali (log histori) — keduanya kategori BELANJA.
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("belanja beruntun: ronde 1, 3 wallet eligible, 2 miner kosong"))
        assertEquals(LogHub.LogCategory.BELANJA, LogHub.categoryOf("belanja beruntun selesai: 5 sesi (5 ok) dalam 2 ronde"))
    }

    // ================= RECOVERY =================

    @Test
    fun `pesan verifikasi tx dan pemulihan masuk RECOVERY`() {
        assertEquals(LogHub.LogCategory.RECOVERY, LogHub.categoryOf("TX #12: CONFIRMED tx=abc1…def9"))
        assertEquals(LogHub.LogCategory.RECOVERY, LogHub.categoryOf("TX #12: FAILED — timeout"))
        assertEquals(LogHub.LogCategory.RECOVERY, LogHub.categoryOf("recovery: retry 3 entri jurnal"))
        assertEquals(LogHub.LogCategory.RECOVERY, LogHub.categoryOf("auto-recovery loop: koneksi gagal"))
    }

    // ================= REFILL =================

    @Test
    fun `pesan refill masuk REFILL bukan FAUCET (presedensi)`() {
        assertEquals(LogHub.LogCategory.REFILL, LogHub.categoryOf("AUTORUN refill #4 5Qq…7777: klaim OK"))
        assertEquals(LogHub.LogCategory.REFILL, LogHub.categoryOf("AUTORUN refill #4: saldo 1.20 < 4.50 — klaim ulang"))
        assertEquals(LogHub.LogCategory.REFILL, LogHub.categoryOf("refill-all: 8/10 klaim sukses"))
        assertEquals(LogHub.LogCategory.REFILL, LogHub.categoryOf("starter #2: refill otomatis"))
        assertEquals(LogHub.LogCategory.REFILL, LogHub.categoryOf("#4 5Qq…7777 refill ok tx=ab12…cd34"))
    }

    // ================= SETUP =================

    @Test
    fun `pesan bootstrap dan wallet siap masuk SETUP`() {
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("wallet siap: 10 total"))
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("DID #2: did dibuat"))
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("run_state di-reset ke cursor 0"))
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("AUTORUN start — orkestrator siap"))
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("worker START: cursor=0 total=10 concurrency=5 proxy=0 loop=true"))
        assertEquals(LogHub.LogCategory.SETUP, LogHub.categoryOf("proxy dimuat: 3 hidup"))
    }

    // ================= OTHER =================

    @Test
    fun `log di luar tugas masuk OTHER`() {
        assertEquals(LogHub.LogCategory.OTHER, LogHub.categoryOf("watchdog: tanpa kemajuan 16 menit — status RUNNING"))
        assertEquals(LogHub.LogCategory.OTHER, LogHub.categoryOf("airplane[3]: IP 1.2.3.4 → 5.6.7.8 ✓"))
        assertEquals(LogHub.LogCategory.OTHER, LogHub.categoryOf("AI: percakapan dibersihkan"))
        assertEquals(LogHub.LogCategory.OTHER, LogHub.categoryOf("pause diminta (efektif setelah wallet saat ini selesai)"))
    }

    // ================= filter berlapis di UI =================

    @Test
    fun `LogEntry category konsisten dengan categoryOf`() {
        val e = LogHub.LogEntry(0L, LogHub.Tag.OK, "AUTORUN faucet #1 a…b: klaim OK")
        assertEquals(LogHub.LogCategory.FAUCET, e.category)
        val e2 = LogHub.LogEntry(0L, LogHub.Tag.INFO, "wallet siap: 5 total")
        assertEquals(LogHub.LogCategory.SETUP, e2.category)
    }
}
