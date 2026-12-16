package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AirplaneModeRotator
import com.flop.airdrop.engine.AutorunEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.MinerWatchEngine
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit test v1.17 — AutorunEngine.gatedClaim: rotasi proaktif per-wallet
 * jalan kapanpun airplaneEnabled + rotator ada (dulu hanya bila
 * !IpGuard.guardActive(cfg) — kombinasi ipGuardEnabled +
 * airplaneOnlyForGuard + airplaneEnabled membuat guardActive selalu true
 * sehingga rotasi proaktif MATI, hanya jalan saat guard reject).
 *
 * Diverifikasi lewat satu siklus refreshNow (jalur kode sama dengan loop)
 * dengan ipGuard + airplane di-inject (pattern AutorunModeE2eTest).
 */
class AutorunProactiveRotationTest {

    private val addr1 = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val addr2 = "5D34dL5prEUaGNQtPPZ3yN5Y6BnkfXunKXXz6fo7ZJbLwRRH"
    private val wallets = listOf(
        Wallet(id = 1, address = addr1, createdAt = "2026-12-11T00:00:00Z"),
        Wallet(id = 2, address = addr2, createdAt = "2026-12-11T00:00:00Z"),
    )

    /** Fake rotator (pola ManualTaskOrchestratorTest.FakeRotator). */
    private class FakeRotator(var ok: Boolean = true, var error: String? = null) {
        val calls = AtomicInteger(0)
        val state = MutableStateFlow(AirplaneModeRotator.RotatorState())
        fun asMock(): AirplaneModeRotator = mockk {
            coEvery { rotateOnce(any()) } coAnswers {
                calls.incrementAndGet()
                AirplaneModeRotator.Rotation(
                    seq = calls.get(), reason = firstArg(), startedAtMs = 0,
                    finishedAtMs = 1, ipBefore = "1.1.1.1", ipAfter = "2.2.2.2",
                    ok = ok, methodUsed = "manual", error = if (ok) null else error,
                )
            }
            every { state } returns this@FakeRotator.state
        }
    }

    /** Fake guard: acquire selalu boleh (IP bebas) — catat pemakaian. */
    private class FakeGuard {
        var allow = true
        fun asMock(): IpGuard = mockk {
            coEvery { acquire(any(), any()) } answers { allow }
            coEvery { release(any(), any()) } returns Unit
            every { state } returns MutableStateFlow(IpGuard.GuardState())
            coEvery { onIpRotated() } returns Unit
        }
    }

    private fun settingsMock(
        ipGuardEnabled: Boolean,
        airplaneEnabled: Boolean,
        onlyForGuard: Boolean = true,
    ): AppSettings = mockk<AppSettings>().also {
        coEvery { it.snapshot() } returns AppSettings.Snapshot(
            autorun = true,
            accountMode = "automatic",
            agentMinFlop = 4.5,          // saldo 0.0 → fase faucet jalan
            agentFaucetMinIntervalSec = 0,
            agentConcurrency = 4,
            ipGuardEnabled = ipGuardEnabled,
            airplaneEnabled = airplaneEnabled,
            airplaneOnlyForGuard = onlyForGuard,
        )
    }

    private fun storeMock() = mockk<com.flop.airdrop.data.JsonStore>().also {
        coEvery { it.loadWallets() } answers { wallets.toMutableList() }
        coEvery { it.loadClaimStates() } returns mutableMapOf()
    }

    private val claimed = mutableListOf<String>()

    private fun faucetMock(): FaucetEngine = mockk<FaucetEngine>(relaxed = true).also {
        coEvery { it.singleClaim(any(), any(), any(), any(), any()) } answers {
            claimed.add(firstArg<Wallet>().address)
            true
        }
        coEvery { it.checkAllBalances(any(), any(), any()) } returns emptyMap()
        coEvery { it.checkAllVouchers(any(), any(), any()) } returns emptyMap()
    }

    private fun agentMock(): AgentEngine = mockk<AgentEngine>(relaxed = true).also {
        coEvery { it.fetchOffers(any()) } returns emptyList()
        coEvery { it.liveBalanceFlop(any()) } returns 0.0
    }

    private fun minerWatchMock(): MinerWatchEngine = mockk<MinerWatchEngine>(relaxed = true).also {
        every { it.status } returns MutableStateFlow(
            MinerWatchEngine.WatchStatus(
                running = false, miners = emptyList(), freeCount = 0,
                lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
                lastAutoSpendAt = null, lastAutoSpendInfo = null,
            ),
        )
        coEvery { it.refreshOnce() } returns Unit
    }

    private fun newEngine(
        scope: CoroutineScope,
        settings: AppSettings,
        rotator: AirplaneModeRotator?,
        guard: IpGuard?,
        faucet: FaucetEngine,
    ): AutorunEngine = AutorunEngine(
        app = mockk(relaxed = true),
        settings = settings,
        store = storeMock(),
        walletManager = mockk<WalletManager>(relaxed = true),
        network = mockk<FlopNetwork>(relaxed = true),
        faucetEngine = faucet,
        agent = agentMock(),
        minerWatch = minerWatchMock(),
        scope = scope,
        ipGuard = guard,
        airplane = rotator,
    )

    /**
     * KASUS REGRESI v1.17: ipGuardEnabled + airplaneOnlyForGuard +
     * airplaneEnabled → IpGuard.guardActive(cfg) = TRUE. Sebelum v1.17 syarat
     * !guardActive membunuh rotasi proaktif; kini rotasi jalan per wallet.
     */
    @Test
    fun `rotasi proaktif jalan walau guardActive true (kombinasi onlyForGuard)`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val settings = settingsMock(ipGuardEnabled = true, airplaneEnabled = true)
        val rot = FakeRotator()
        val engine = newEngine(scope, settings, rot.asMock(), FakeGuard().asMock(), faucetMock())

        engine.refreshNow()
        advanceUntilIdle()

        // guardActive = ipGuardEnabled && !onlyForGuard... namun kombinasi ini
        // dulunya mematikan rotasi proaktif — kini rotasi per wallet jalan
        // (faucet fase minimal 2 wallet, refill bisa lebih).
        assertTrue(
            "rotasi proaktif harus jalan (guardActive kombinasi onlyForGuard): ${rot.calls.get()}",
            rot.calls.get() >= 2,
        )
        assertTrue("klaim tetap jalan: $claimed", claimed.isNotEmpty())
        scope.cancel()
    }

    /** Guard NONAKTIF + pesawat aktif → rotasi proaktif (perilaku v1.16.1 tetap). */
    @Test
    fun `rotasi proaktif guard nonaktif tetap jalan`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val settings = settingsMock(ipGuardEnabled = false, airplaneEnabled = true)
        val rot = FakeRotator()
        val engine = newEngine(scope, settings, rot.asMock(), FakeGuard().asMock(), faucetMock())

        engine.refreshNow()
        advanceUntilIdle()

        assertTrue("rotasi >= jumlah wallet: ${rot.calls.get()}", rot.calls.get() >= 2)
        scope.cancel()
    }

    /** Pesawat nonaktif → tidak ada rotasi sama sekali (tidak boros kuota). */
    @Test
    fun `airplane OFF tidak ada rotasi`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val settings = settingsMock(ipGuardEnabled = true, airplaneEnabled = false)
        val rot = FakeRotator()
        val engine = newEngine(scope, settings, rot.asMock(), FakeGuard().asMock(), faucetMock())

        engine.refreshNow()
        advanceUntilIdle()

        assertEquals(0, rot.calls.get())
        assertTrue(claimed.isNotEmpty())
        scope.cancel()
    }

    /**
     * Rotasi proaktif gagal → klaim TETAP dicoba (log warn, bukan skip) —
     * rotasi gagal bukan alasan membatalkan klaim (guard tetap memutuskan).
     */
    @Test
    fun `rotasi proaktif gagal - klaim tetap dicoba`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val settings = settingsMock(ipGuardEnabled = true, airplaneEnabled = true)
        val rot = FakeRotator(ok = false, error = "IP tidak berubah")
        val engine = newEngine(scope, settings, rot.asMock(), FakeGuard().asMock(), faucetMock())

        engine.refreshNow()
        advanceUntilIdle()

        assertTrue(claimed.isNotEmpty())
        assertTrue(rot.calls.get() >= 2)
        scope.cancel()
    }

    /** Guard reject + rotasi sukses → rotasi kedua di reject path (kebutuhan guard). */
    @Test
    fun `guard reject - rotasi di reject path memberi IP baru lalu klaim`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val settings = settingsMock(ipGuardEnabled = true, airplaneEnabled = true)
        val rot = FakeRotator()
        val guard = FakeGuard()
        // acquire pertama ditolak (IP dipakai wallet lain), retry setelah rotasi boleh
        var deniedOnce = false
        val guardMock = mockk<IpGuard> {
            coEvery { acquire(any(), any()) } coAnswers {
                if (!deniedOnce) { deniedOnce = true; false } else true
            }
            coEvery { release(any(), any()) } returns Unit
            every { state } returns MutableStateFlow(IpGuard.GuardState())
            coEvery { onIpRotated() } returns Unit
        }
        val engine = newEngine(scope, settings, rot.asMock(), guardMock, faucetMock())

        engine.refreshNow()
        advanceUntilIdle()

        // proaktif (per wallet) + reject-path retry terjadi — total > proaktif saja
        assertTrue("rotasi reject-path ikut jalan: ${rot.calls.get()}", rot.calls.get() >= 3)
        assertTrue(claimed.isNotEmpty())
        scope.cancel()
    }
}
