package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.fakes.FakeEngineParts
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test AUTORUN STATE-DRIVEN (v1.6.0) — loop orkestrator yang keputusannya
 * kini digerakkan STATE (WorkerPlanner) alih-alih jadwal: wallet tanpa FLOP
 * terus dicoba dengan backoff per address, siklus dengan aksi digenjut
 * reaktif 5s, siklus tanpa aksi menunggu interval penuh, status terminal
 * harian (daily_cap/spend_required) dihormati, dan fase recovery baru
 * memproses tx jurnal perlu perhatian di awal tiap siklus.
 *
 * Harness: [FakeEngineParts] (mockk + waktu virtual runTest). Knob yang
 * dipakai: cfg (copy runtime), wallets, balances, claimOk (var flip),
 * claimStates, recoveryState (needsAttention/busy), recovery (counter).
 *
 * Catatan penyesuaian kontrak (lihat laporan): backoff per-address di
 * implementasi memakai jam dinding (System.currentTimeMillis), bukan
 * waktu virtual — advanceTimeBy TIDAK menggerakkannya. Konsekuensinya:
 *  - "backoff 12s belum lewat → skip" DETERMINISTIK di test (waktu virtual
 *    berjalan ~0 detik dinding) — dibuktikan di test (2);
 *  - "backoff lewat → attempt berikutnya" tidak dapat disimulasikan lewat
 *    waktu virtual, jadi retry-cepat dibuktikan dengan backoff 0 (test 1)
 *    sesuai pola test lama (agentFaucetMinIntervalSec = 0).
 *
 * Marker per siklus: faucetEngine.checkAllBalances (toggle cek saldo
 * default true) — dipanggil tepat sekali tiap siklus.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutorunStateDrivenTest {

    private fun cfg(
        intervalSec: Int = 60,
        faucetMinIntervalSec: Int = 0,
        taskFaucet: Boolean = true,
        taskRefill: Boolean = true,
    ) = AppSettings.Snapshot(
        autorun = true,
        autorunIntervalSec = intervalSec,
        accountMode = "automatic",
        minerWatchEnabled = false,
        agentMinFlop = 0.5,
        agentFaucetMinIntervalSec = faucetMinIntervalSec,
        taskFaucetEnabled = taskFaucet,
        taskRefillEnabled = taskRefill,
        // taskRecoveryEnabled ikut default Snapshot = true
    )

    // ===== (1) faucet gagal lalu sukses - retry reaktif tanpa menunggu interval penuh =====

    @Test
    fun `faucet gagal lalu sukses - retry reaktif tanpa menunggu interval penuh`() = runTest {
        val w = FakeEngineParts.wallet(1)
        // percobaan pertama gagal, setelah itu sukses (knob flip di answers)
        var sukses = false
        val parts = FakeEngineParts(
            cfg(),
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
            claimOk = {
                if (!sukses) {
                    sukses = true
                    false
                } else {
                    true
                }
            },
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        // t=1, siklus #1: fase faucet mencoba (percobaan #1 GAGAL); fase refill
        // langsung mencoba ulang state-driven (backoff 0 via cfg) dan sukses
        // (percobaan #2) → siklus menghasilkan aksi → jeda reaktif 5s.
        advanceTimeBy(1)
        coVerify(atLeast = 1) { parts.faucetEngine.singleClaim(w, any(), any(), any(), any()) }
        coVerify(exactly = 2) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        // clock 5_001: siklus #2 datang setelah 5 detik REAKTIF (interval 60s
        // TIDAK ditunggu penuh) → klaim dipanggil LAGI (percobaan #3, sukses).
        advanceTimeBy(5_000)
        coVerify(exactly = 3) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        // wallet kini "sudah klaim hari ini": status success + lastAt hari ini
        w.faucetStatus = "success"
        w.faucetLastAt = Instant.now().toString()

        // clock 10_001: siklus #3 (reaktif) jalan — TIDAK mengklaim ulang
        // karena sudah sukses hari ini (SKIP_CLAIMED_TODAY).
        advanceTimeBy(5_000)
        coVerify(exactly = 3) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        // siklus #3 tanpa aksi → tunggu interval penuh 60s (siklus #4 due 70_001)
        advanceTimeBy(59_998) // clock 69_999 — siklus #4 belum tiba, jumlah tetap
        coVerify(exactly = 3) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }
        advanceTimeBy(3) // clock 70_002 — siklus #4 jalan, tetap skip (sudah klaim)
        coVerify(exactly = 3) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        engine.stop()
    }

    // ===== (2) backoff 12s default - wallet baru dicoba tidak dihantam ulang =====

    @Test
    fun `backoff default 12 detik - wallet baru dicoba tidak dihantam ulang di siklus berikutnya`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(faucetMinIntervalSec = 12), // default Snapshot — backoff per address aktif
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        // t=1, siklus #1: klaim pertama sukses (percobaan #1) → ada aksi.
        advanceTimeBy(1)
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(w, any(), any(), any(), any()) }
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }

        // clock 5_001: siklus #2 jalan REAKTIF (5s — bukan interval 60s) TAPI
        // backoff per-address 12s belum lewat sejak percobaan #1 → TIDAK ada
        // klaim tambahan. Backoff memakai jam dinding; advanceTimeBy
        // virtual tidak menggerakkannya → skip ini deterministik sepanjang test.
        advanceTimeBy(5_000)
        coVerify(exactly = 2) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        // siklus #2 tanpa aksi → interval penuh; siklus #3 (due 65_001) tetap
        // diblok backoff — singleClaim tidak pernah bertambah.
        advanceTimeBy(60_000)
        coVerify(exactly = 3) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        engine.stop()
    }

    // ===== (3) status terminal harian tidak di-spam klaim =====

    @Test
    fun `status daily_cap terminal - wallet tidak di-spam klaim walau saldo nol`() = runTest {
        val w = FakeEngineParts.wallet(1).apply { faucetStatus = "daily_cap" }
        val parts = FakeEngineParts(
            cfg(intervalSec = 5), // interval pendek → beberapa siklus dalam 30s
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(30_000) // ±6 siklus penuh — semua harus skip terminal

        // SKIP_TERMINAL dicegah lebih dulu daripada CLAIM → klaim tak pernah jalan
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }
        assertTrue(
            "beberapa siklus harus tetap jalan: ${engine.status.value.cycle}",
            engine.status.value.cycle >= 4,
        )
        engine.stop()
    }

    // ===== (4) refill - saldo turun & belum klaim hari ini → klaim =====

    @Test
    fun `refill - saldo turun dan belum klaim hari ini - klaim tepat sekali per siklus`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(),
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        // t=1, siklus #1: fase faucet meng-klaim wallet tanpa FLOP; fase refill
        // TIDAK menghantam ulang wallet yang sama (claimedThisCycle) → total 1.
        advanceTimeBy(1)
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(w, any(), any(), any(), any()) }

        // siklus #2 (reaktif): wallet masih belum klaim hari ini → dicoba lagi.
        advanceTimeBy(5_000)
        coVerify(exactly = 2) { parts.faucetEngine.singleClaim(w, any(), any(), any(), any()) }
        engine.stop()
    }

    @Test
    fun `hanya fase refill aktif - refill sendiri memicu klaim untuk wallet tanpa FLOP`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(taskFaucet = false), // faucet dilepas → refill yang memicu klaim
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1) // siklus #1: fase REFILL memanggil singleClaim
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(w, any(), any(), any(), any()) }
        engine.stop()
    }

    // ===== (5) recovery - needsAttention diproses tiap siklus reaktif =====

    @Test
    fun `recovery - needsAttention diproses tiap siklus, toggle dan busy menghentikannya`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(),
            mutableListOf(w),
            balances = mapOf(w.address to 0.0),
        )
        // hitung pemanggilan retryAllPending (stub terakhir menang di mockk)
        // v1.11: retryAllPending +param onEachEntry — matcher any() kedua
        // menangkap lambda default (instance baru tiap call).
        val recoveryCalls = AtomicInteger(0)
        coEvery { parts.recovery.retryAllPending(any(), any()) } answers {
            recoveryCalls.incrementAndGet()
            0
        }
        // 2 tx jurnal perlu perhatian, engine tidak sibuk → fase recovery jalan
        parts.recoveryState.value = parts.recoveryState.value.copy(needsAttention = 2)
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1) // siklus #1: recovery dipanggil di awal siklus
        coVerify(atLeast = 1) { parts.recovery.retryAllPending(any(), any()) }
        assertEquals(1, recoveryCalls.get())

        advanceTimeBy(5_000) // siklus #2 reaktif (klaim sukses → ada aksi) → recovery LAGI
        assertEquals(2, recoveryCalls.get())

        // toggle tugas Recovery dilepas → siklus tetap jalan, recovery TIDAK
        parts.cfg = parts.cfg.copy(taskRecoveryEnabled = false)
        advanceTimeBy(10_000) // ±2 siklus reaktif berikutnya
        assertEquals("toggle off harus menghentikan recovery", 2, recoveryCalls.get())

        // toggle kembali aktif TAPI engine recovery sibuk → dilewati
        parts.cfg = parts.cfg.copy(taskRecoveryEnabled = true)
        parts.recoveryState.value = parts.recoveryState.value.copy(busy = true)
        advanceTimeBy(10_000)
        assertEquals("busy harus membuat recovery dilewati", 2, recoveryCalls.get())

        // sibuk selesai → siklus reaktif berikutnya memproses recovery lagi
        parts.recoveryState.value = parts.recoveryState.value.copy(busy = false)
        advanceTimeBy(10_000) // ±2 siklus → recovery dipanggil kembali
        assertEquals("recovery lanjut setelah tidak sibuk", 4, recoveryCalls.get())

        engine.stop()
    }

    // ===== (6) tanpa aksi - siklus berikut menunggu interval penuh =====

    @Test
    fun `tanpa aksi - siklus berikutnya menunggu interval penuh`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(),
            mutableListOf(w),
            balances = mapOf(w.address to 99.0), // saldo tinggi → semua fase skip
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1) // siklus #1: saldo cukup + recovery idle → tanpa aksi
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }

        advanceTimeBy(59_998) // t=59_999 — interval 60s belum habis: masih 1 siklus
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }

        advanceTimeBy(2) // t=60_001 → interval habis → siklus #2
        coVerify(exactly = 2) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any(), any(), any()) }
        engine.stop()
    }
}
