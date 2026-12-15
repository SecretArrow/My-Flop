package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.fakes.FakeEngineParts
import io.mockk.coVerify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test AUTORUN (config #2) — loop orkestrator dengan kolaborator mock
 * (mockk, lihat FakeEngineParts) dan waktu virtual runTest. Loop
 * while(isActive) tidak pernah idle-penuh: tiap cabang loop selalu
 * berakhir di delay() dengan durasi pasti, sehingga advanceTimeBy
 * yang tepat menjalankan siklus berikutnya.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutorunEngineTest {

    private fun cfg(
        autorun: Boolean = true,
        intervalSec: Int = 60,
        mode: String = "automatic",
        activeAddress: String = "",
        minerWatch: Boolean = true,
    ) = AppSettings.Snapshot(
        autorun = autorun,
        autorunIntervalSec = intervalSec,
        accountMode = mode,
        activeWalletAddress = activeAddress,
        minerWatchEnabled = minerWatch,
        agentMinFlop = 4.5,
        agentFaucetMinIntervalSec = 0,
    )

    // ================= (1) wallet kosong -> tidak memproses =================

    @Test
    fun `wallet kosong - tidak ada aksi, waitingForWallet true`() = runTest {
        val parts = FakeEngineParts(cfg(), mutableListOf())
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(95_000) // 3x poll menunggu wallet (30s) — siklus tidak pernah jalan

        val st = engine.status.value
        assertTrue(st.running)
        assertTrue(st.waitingForWallet)
        assertEquals(0, st.cycle)
        coVerify(exactly = 0) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.checkAllVouchers(any(), any(), any()) }

        engine.stop()
        assertFalse(engine.status.value.running)
    }

    // ================= (2) ada wallet -> faucet + spend diproses =================

    @Test
    fun `ada wallet - faucet klaim dan spend via miner-watch refreshOnce`() = runTest {
        val w1 = FakeEngineParts.wallet(1)
        val w2 = FakeEngineParts.wallet(2)
        val parts = FakeEngineParts(
            cfg(minerWatch = true),
            mutableListOf(w1, w2),
            balances = mapOf(w1.address to 0.5, w2.address to 9.9),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1) // siklus #1 (semua stub instan, tanpa delay internal)

        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        // w1 saldo 0.5 < min 4.5 -> klaim faucet; w2 saldo 9.9 -> skip
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(w1, any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(w2, any(), any()) }
        // minerWatch aktif -> fase spend lewat refreshOnce
        coVerify(atLeast = 1) { parts.minerWatch.refreshOnce() }
        // 2 wallet <= 10 -> voucher tetap dicek
        coVerify(exactly = 1) { parts.faucetEngine.checkAllVouchers(any(), any(), any()) }

        val st = engine.status.value
        assertEquals(1, st.cycle)
        assertEquals(2, st.walletsEligible)
        assertTrue(st.lastSummary.contains("faucet:+1"))
        assertFalse(st.waitingForWallet)
        engine.stop()
    }

    // ================= (3) mode manual -> hanya wallet terpilih =================

    @Test
    fun `mode manual - singleClaim hanya wallet aktif`() = runTest {
        val wActive = FakeEngineParts.wallet(1)
        val wOther = FakeEngineParts.wallet(2)
        val parts = FakeEngineParts(
            cfg(mode = "manual", activeAddress = wActive.address),
            mutableListOf(wActive, wOther),
            balances = mapOf(wActive.address to 0.1, wOther.address to 0.2),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1)

        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 1) { parts.faucetEngine.singleClaim(wActive, any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(wOther, any(), any()) }
        assertEquals(1, engine.status.value.walletsEligible)
        engine.stop()
    }

    // ================= (3b) manual, wallet terpilih tidak ada =================

    @Test
    fun `mode manual - wallet terpilih hilang jadi waiting, tanpa aksi`() = runTest {
        val parts = FakeEngineParts(
            cfg(mode = "manual", activeAddress = "5Missing"),
            mutableListOf(FakeEngineParts.wallet(1), FakeEngineParts.wallet(2)),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(65_000) // 2x poll menunggu wallet

        assertTrue(engine.status.value.waitingForWallet)
        coVerify(exactly = 0) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any()) }
        engine.stop()
    }

    // ================= (4) stop() menghentikan loop =================

    @Test
    fun `stop menghentikan loop - tidak ada siklus setelah stop`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(intervalSec = 5),
            mutableListOf(w),
            balances = mapOf(w.address to 9.9),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(1) // siklus #1
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }

        engine.stop()
        advanceTimeBy(60_000) // jauh melewati interval — loop sudah mati
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) } // tidak ada siklus #2
        assertFalse(engine.status.value.running)

        engine.start() // start ulang setelah stop: siklus berikutnya jalan lagi
        advanceTimeBy(1)
        coVerify(exactly = 2) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        engine.stop()
    }

    // ================= (5) autorun off -> idle, tidak ada aksi =================

    @Test
    fun `autorun off - loop idle 10 detik tanpa memproses`() = runTest {
        val parts = FakeEngineParts(cfg(autorun = false), mutableListOf(FakeEngineParts.wallet(1)))
        val engine = parts.build(backgroundScope)

        engine.start()
        advanceTimeBy(35_000) // 3x poll disabled (10s)

        assertTrue(engine.status.value.running)
        assertFalse(engine.status.value.waitingForWallet)
        coVerify(exactly = 0) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        coVerify(exactly = 0) { parts.faucetEngine.singleClaim(any(), any(), any()) }
        engine.stop()
    }

    // ================= (6) siklus berulang + start idempotent =================

    @Test
    fun `interval berulang - siklus kedua jalan, start ganda tidak dobel`() = runTest {
        val w = FakeEngineParts.wallet(1)
        val parts = FakeEngineParts(
            cfg(intervalSec = 10),
            mutableListOf(w),
            balances = mapOf(w.address to 9.9),
        )
        val engine = parts.build(backgroundScope)

        engine.start()
        engine.start() // idempotent — job aktif, langsung return
        advanceTimeBy(1) // siklus #1
        coVerify(exactly = 1) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }

        advanceTimeBy(10_000) // interval habis -> siklus #2
        coVerify(exactly = 2) { parts.faucetEngine.checkAllBalances(any(), any(), any()) }
        assertEquals(2, engine.status.value.cycle)

        engine.stop()
    }
}
