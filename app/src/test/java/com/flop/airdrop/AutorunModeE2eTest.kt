package com.flop.airdrop

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AutorunEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.MinerWatchEngine
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2E mode AUTORUN — versi deterministik & cepat (tanpa loop-forever).
 *
 * Loop `runLoop()` yang tak berujung (by design: worker latar belakang) membuat
 * test virtual-time tidak pernah idle; perilaku per-siklusnya sudah diuji penuh
 * oleh [AutorunEngineTest]. Kelas ini menguji SIKLUS TUNGGAL via
 * [AutorunEngine.refreshNow] — jalur kode yang sama dengan satu siklus loop —
 * dengan kontrak nyata:
 * - refreshNow() menjalankan satu siklus: saldo -> faucet -> spend -> refill -> voucher.
 * - Mode automatic memproses semua wallet; manual hanya wallet aktif.
 * - Faucet sukses hari ini tidak diklaim ulang.
 * - Fase spend memanggil minerWatch.refreshOnce (bila minerWatchEnabled).
 */
class AutorunModeE2eTest {

    private val addr1 = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val addr2 = "5D34dL5prEUaGNQtPPZ3yN5Y6BnkfXunKXXz6fo7ZJbLwRRH"

    private fun wallet(id: Int, address: String): Wallet = Wallet(
        id = id,
        mnemonic = null,
        derivation = null,
        address = address,
        createdAt = "2026-12-11T00:00:00Z",
    )

    /** Mode & wallet aktif dibaca ulang tiap snapshot() dipanggil. */
    private var accountMode = AccountMode.AUTOMATIC
    private var activeWallet = ""

    /** Live balance per address — default rendah agar fase faucet/refill jalan. */
    private val liveBalances = mutableMapOf(addr1 to 0.0, addr2 to 0.0)

    /** Alamat wallet tiap kali singleClaim dipanggil (pencatat deterministik). */
    private val claimed = mutableListOf<String>()

    private var refreshCalls = 0
    private var balancesCalls = 0
    private var vouchersCalls = 0

    private val wallets = listOf(wallet(1, addr1), wallet(2, addr2))

    private fun settingsMock(): AppSettings = mockk<AppSettings>(relaxed = true).also {
        coEvery { it.snapshot() } answers {
            AppSettings.Snapshot(
                autorun = true,
                autorunIntervalSec = 60,
                accountMode = if (accountMode == AccountMode.AUTOMATIC) "automatic" else "manual",
                activeWalletAddress = activeWallet,
                agentMinFlop = 4.5,        // saldo live 0.0 < 4.5 -> klaim jalan
                agentFaucetMinIntervalSec = 0,
                agentConcurrency = 4,
                minerWatchEnabled = true,
            )
        }
    }

    private fun storeMock() = mockk<com.flop.airdrop.data.JsonStore>(relaxed = true).also {
        coEvery { it.loadWallets() } answers { wallets.toMutableList() }
    }

    private fun faucetMock(): FaucetEngine = mockk<FaucetEngine>(relaxed = true).also {
        // v1.11.1: 5-arg matcher — refill fase memanggil singleClaim(refill=true).
        coEvery { it.singleClaim(any(), any(), any(), any(), any()) } answers {
            val w = firstArg<Wallet>()
            claimed.add(w.address)
            true
        }
        coEvery { it.checkAllBalances(any(), any(), any()) } answers { balancesCalls++; emptyMap() }
        coEvery { it.checkAllVouchers(any(), any(), any()) } answers { vouchersCalls++; emptyMap() }
    }

    private fun agentMock(): AgentEngine = mockk<AgentEngine>(relaxed = true).also {
        coEvery { it.fetchOffers(any()) } returns emptyList()
        coEvery { it.liveBalanceFlop(any()) } answers { liveBalances[firstArg()] ?: 0.0 }
    }

    private fun minerWatchMock(): MinerWatchEngine = mockk<MinerWatchEngine>(relaxed = true).also {
        // StateFlow.status WAJIB stub eksplisit: relaxed mock menghasilkan Object
        // yang tidak bisa di-cast ke WatchStatus saat fase spend membacanya.
        io.mockk.every { it.status } returns kotlinx.coroutines.flow.MutableStateFlow(
            MinerWatchEngine.WatchStatus(
                running = false, miners = emptyList(), freeCount = 0,
                lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
                lastAutoSpendAt = null, lastAutoSpendInfo = null,
            ),
        )
        coEvery { it.refreshOnce() } answers { refreshCalls++; Unit }
    }

    private fun newEngine(scope: CoroutineScope, faucet: FaucetEngine): AutorunEngine {
        val app = mockk<FlopApp>(relaxed = true)
        val walletManager = mockk<WalletManager>(relaxed = true)
        val network = mockk<FlopNetwork>(relaxed = true)
        return AutorunEngine(
            app, settingsMock(), storeMock(), walletManager, network,
            faucet, agentMock(), minerWatchMock(), scope,
        )
    }

    private fun engineFor(scope: CoroutineScope): AutorunEngine =
        newEngine(scope, faucetMock())

    // ================= (1) siklus automatic =================

    @Test
    fun `siklus automatic memproses kedua wallet`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        accountMode = AccountMode.AUTOMATIC
        activeWallet = ""
        val engine = engineFor(scope)

        engine.refreshNow()
        advanceUntilIdle()

        assertTrue(
            "siklus automatic menyentuh addr1 dan addr2; tercatat: $claimed",
            claimed.contains(addr1) && claimed.contains(addr2),
        )
        assertTrue("refreshOnce terpanggil di fase spend", refreshCalls >= 1)
        assertTrue("checkAllBalances terpanggil", balancesCalls >= 1)
        assertTrue("checkAllVouchers terpanggil", vouchersCalls >= 1)
        scope.cancel()
    }

    // ================= (2) siklus manual =================

    @Test
    fun `siklus manual hanya wallet aktif`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        accountMode = AccountMode.MANUAL
        activeWallet = addr2
        val engine = engineFor(scope)

        engine.refreshNow()
        advanceUntilIdle()

        assertEquals("siklus manual hanya klaim wallet aktif: $claimed", listOf(addr2), claimed)
        scope.cancel()
    }

    // ================= (3) manual tanpa wallet aktif =================

    @Test
    fun `siklus manual tanpa wallet aktif tidak mengklaim`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        accountMode = AccountMode.MANUAL
        activeWallet = ""
        val engine = engineFor(scope)

        engine.refreshNow()
        advanceUntilIdle()

        assertTrue("tidak ada klaim bila wallet aktif kosong: $claimed", claimed.isEmpty())
        scope.cancel()
    }

    // ================= (4) faucet sukses hari ini tidak diklaim ulang =================

    @Test
    fun `faucet sukses hari ini tidak diklaim ulang`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        // addr1 sudah sukses hari ini; addr2 belum
        wallets[0].faucetStatus = "success"
        // tanggal DINAMIS: klaim sukses "hari ini" — test tidak boleh lapuk seiring tanggal
        wallets[0].faucetLastAt = java.time.Instant.now().toString()
        accountMode = AccountMode.AUTOMATIC
        activeWallet = ""
        val engine = engineFor(scope)

        engine.refreshNow()
        advanceUntilIdle()

        // Fase FAUCET harus skip addr1 (sudah sukses hari ini); addr2 diklaim.
        // Catatan: fase REFILL boleh mengklaim ulang addr1 (by design — saldo rendah),
        // jadi verifikasi lewat log fase faucet, bukan daftar claimed total.
        val faucetSkipAddr1 = com.flop.airdrop.engine.LogHub.logs.value.any {
            it.message.contains("faucet #1") && it.message.contains("sudah sukses hari ini")
        }
        val faucetClaimAddr2 = com.flop.airdrop.engine.LogHub.logs.value.any {
            it.message.contains("faucet #2") && it.message.contains("klaim")
        }
        assertTrue("fase faucet skip addr1 (sudah sukses hari ini)", faucetSkipAddr1)
        assertTrue("fase faucet tetap klaim addr2", faucetClaimAddr2)
        wallets[0].faucetStatus = null
        wallets[0].faucetLastAt = null
        scope.cancel()
    }

    // ================= (5) refreshNow saat waiting = aman =================

    @Test
    fun `refreshNow tanpa wallet eligible aman`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        accountMode = AccountMode.MANUAL
        activeWallet = "5Missing"
        val engine = engineFor(scope)

        engine.refreshNow()
        advanceUntilIdle()

        assertTrue("tidak crash & tanpa klaim: $claimed", claimed.isEmpty())
        scope.cancel()
    }
}
