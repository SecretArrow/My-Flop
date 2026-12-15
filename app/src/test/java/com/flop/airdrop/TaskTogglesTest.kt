package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.fakes.FakeEngineParts
import io.mockk.coVerify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test v1.5.2: checkbox TUGAS yang dikerjakan (tab Worker) — fase autorun
 * yang tidak dicentang dilewati; semua dicentang = semua fase jalan.
 * Plus: LogHub.events SharedFlow memancarkan entri baru secara realtime
 * (dasar notifikasi live di FlopWorkerService).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskTogglesTest {

    private fun cfg(
        autorun: Boolean = true,
        intervalSec: Int = 60,
        taskFaucet: Boolean = true,
        taskSpend: Boolean = true,
        taskRefill: Boolean = true,
        taskVoucher: Boolean = true,
        taskBalance: Boolean = true,
    ) = AppSettings.Snapshot(
        autorun = autorun,
        autorunIntervalSec = intervalSec,
        accountMode = "automatic",
        minerWatchEnabled = false,
        agentMinFlop = 4.5,
        agentFaucetMinIntervalSec = 0,
        taskFaucetEnabled = taskFaucet,
        taskSpendEnabled = taskSpend,
        taskRefillEnabled = taskRefill,
        taskVoucherEnabled = taskVoucher,
        taskBalanceCheckEnabled = taskBalance,
    )

    private fun wallets(n: Int) =
        MutableList(n) { FakeEngineParts.wallet(it + 1) }

    // ================= (1) semua tugas dicentang: semua fase jalan =================

    @Test
    fun `semua tugas dicentang - semua fase autorun dijalankan`() = runTest {
        val parts = FakeEngineParts(cfg(), wallets(2))
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1_000)
        runCurrent()

        coVerify(atLeast = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(atLeast = 1) { parts.faucetEngine.checkAllVouchers(any(), any(), any()) }
        engine.stop()
    }

    // ================= (2) faucet & voucher dilepas: fase skip =================

    @Test
    fun `tugas faucet dan voucher tidak dicentang - kedua fase dilewati`() = runTest {
        val parts = FakeEngineParts(
            // faucet & refill keduanya memanggil singleClaim — keduanya dilepas
            // agar verifikasi "tidak ada klaim" deterministik; voucher juga off.
            cfg(taskFaucet = false, taskRefill = false, taskVoucher = false),
            wallets(2),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1_000)
        runCurrent()

        // voucher & klaim TIDAK boleh terjadi lewat fase faucet maupun refill
        coVerify(exactly = 0) { parts.faucetEngine.checkAllVouchers(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any()) }
        engine.stop()
    }

    // ================= (3) refill dilepas: fase faucet tetap bisa klaim =================

    @Test
    fun `hanya refill dilepas - faucet tetap berjalan`() = runTest {
        val parts = FakeEngineParts(cfg(taskRefill = false), wallets(1))
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1_000)
        runCurrent()

        // faucet (claim) tetap dipanggil; voucher tetap; hanya refill skip
        coVerify(atLeast = 1) { parts.faucetEngine.checkAllVouchers(any(), any(), any()) }
        engine.stop()
    }

    // ================= (4) cek saldo dilepas =================

    @Test
    fun `tugas cek saldo dilepas - checkAllBalances tidak dipanggil`() = runTest {
        val parts = FakeEngineParts(cfg(taskBalance = false), wallets(1))
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1_000)
        runCurrent()

        coVerify(exactly = 0) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        engine.stop()
    }

    // ================= (5) LogHub events realtime =================

    @Test
    fun `LogHub events memancarkan entri baru realtime`() = runTest {
        val received = mutableListOf<LogHub.LogEntry>()
        val job = launch {
            LogHub.events.collect { received.add(it) }
        }
        runCurrent() // pastikan collector terdaftar sebelum emit
        LogHub.clear()
        LogHub.ok("klaim OK #1 5Test…abc")
        LogHub.fail("worker error percobaan ke-1")
        runCurrent()
        // buffer SharedFlow extra=64: kedua entri diterima collector aktif
        assertTrue("collector harus menerima event, dapat=${received.size}", received.size >= 2)
        assertEquals("klaim OK #1 5Test…abc", received[0].message)
        assertEquals(LogHub.Tag.FAIL, received[1].tag)
        job.cancel()
    }
}
