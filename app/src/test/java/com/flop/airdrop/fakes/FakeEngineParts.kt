package com.flop.airdrop.fakes

import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AutorunEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.MinerWatchEngine
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Instant

/**
 * Harness fake untuk test JVM [AutorunEngine] — engine memakai kelas
 * konkret, jadi seluruh kolaborator di-mock dengan mockk (tidak perlu
 * Robolectric / MockWebServer). Stub di-set pada variabel mock lokal
 * (bukan inside `apply`) supaya referensi tidak ambigu.
 *
 * Knob yang bisa diubah antar advance (setting "berubah" saat runtime):
 * - [cfg]: setting aktif yang dikembalikan settings.snapshot().
 * - [wallets]: daftar wallet yang dikembalikan store.loadWallets().
 * - [balances]: saldo live per address (agent.liveBalanceFlop).
 * - [claimOk]: hasil faucetEngine.singleClaim per wallet (default true).
 * - [claimStates]: state klaim per address (store.loadClaimStates, v1.6.0).
 * - [recoveryState]: state RecoveryEngine (fase recovery v1.6.0; default
 *   idle — needsAttention=0, busy=false — supaya siklus lama tak tersentuh).
 *
 * Seluruh coroutine berjalan di scope yang di-inject test (TestScope
 * dari runTest — waktu virtual, delay di-advance via advanceTimeBy).
 */
class FakeEngineParts(
    initialCfg: AppSettings.Snapshot,
    initialWallets: MutableList<Wallet>,
    val balances: Map<String, Double> = emptyMap(),
    val claimOk: (Wallet) -> Boolean = { true },
) {

    /** Setting aktif — assign ulang untuk mensimulasikan perubahan setting. */
    var cfg: AppSettings.Snapshot = initialCfg

    /** Wallet yang "tersimpan" di store — assign ulang saat test berjalan. */
    var wallets: MutableList<Wallet> = initialWallets

    val app: FlopApp = mockk(relaxed = true)

    private val settingsMock = mockk<AppSettings>()
    val settings: AppSettings = settingsMock

    private val storeMock = mockk<JsonStore>()
    val store: JsonStore = storeMock

    private val faucetMock = mockk<FaucetEngine>()
    val faucetEngine: FaucetEngine = faucetMock

    private val agentMock = mockk<AgentEngine>()
    val agent: AgentEngine = agentMock

    private val minerWatchMock = mockk<MinerWatchEngine>()
    val minerWatch: MinerWatchEngine = minerWatchMock

    /** Status miner-watch yang bisa dimutasi test (untuk delta autoSpendOkCount). */
    val minerWatchStatus = MutableStateFlow(
        MinerWatchEngine.WatchStatus(
            running = false,
            miners = emptyList(),
            freeCount = 0,
            lastSweepAt = 0,
            autoSpendCount = 0,
            autoSpendOkCount = 0,
            lastAutoSpendAt = null,
            lastAutoSpendInfo = null,
            lastDrainInfo = null,
        )
    )

    /** v1.6.0: state klaim per address — assign/mutasi untuk mensimulasikan store. */
    var claimStates: MutableMap<String, WalletClaimState> = mutableMapOf()

    /**
     * v1.6.0: state RecoveryEngine (fase recovery AUTORUN). Default idle
     * (needsAttention=0, busy=false) supaya test lama tidak terpengaruh;
     * assign ulang / set value untuk mengaktifkan retryAllPending.
     */
    val recoveryState = MutableStateFlow(RecoveryEngine.RecoveryUiState())

    /** v1.6.0: mock RecoveryEngine — relaxed, retryAllPending default 0 sukses. */
    val recovery: RecoveryEngine = mockk(relaxed = true)

    init {
        coEvery { settingsMock.snapshot() } answers { cfg }

        coEvery { storeMock.loadWallets() } answers { wallets.toMutableList() }
        // v1.6.0: claim state per address — knob test (bukan map kosong statis).
        coEvery { storeMock.loadClaimStates() } answers { claimStates }

        coEvery { faucetMock.checkAllBalances(any(), any(), any()) } answers {
            wallets.associate { w ->
                w.address to BalanceEntry(
                    w.address,
                    "0x${balances[w.address].toString()}",
                    balances[w.address]?.toString(),
                )
            }
        }
        // v1.11.1: 5-arg matcher — refill fase kini memanggil singleClaim(refill=true);
        // matcher 3-arg lama hanya cocok utk refill=false dan relaxed-throw utk true.
        coEvery { faucetMock.singleClaim(any(), any(), any(), any(), any()) } answers { claimOk(firstArg<Wallet>()) }
        coEvery { faucetMock.checkAllVouchers(any(), any(), any()) } answers { emptyMap<String, Double>() }

        coEvery { agentMock.liveBalanceFlop(any()) } answers {
            balances[firstArg<String>()] ?: 0.0
        }
        coEvery { agentMock.fetchOffers(any()) } returns emptyList()
        // Jalur spend langsung (miner-watch off) — test bisa menimpa stub ini
        // (stub terakhir menang di mockk) bila ingin mensimulasikan sesi sukses.
        every { agentMock.offerUsable(any(), any()) } returns true
        every { agentMock.computeSpend(any(), any(), any()) } returns 2.0
        coEvery { agentMock.runSession(any(), any()) } returns
            AgentEngine.SessionResult(false, "no_offer", null, "tidak ada offer")

        every { minerWatchMock.status } returns minerWatchStatus
        coEvery { minerWatchMock.refreshOnce() } returns Unit

        // v1.6.0: fase recovery AUTORUN — state via knob, retry default 0 sukses
        // (relaxed mock juga mengizinkan, tapi stub eksplisit agar deterministik).
        // v1.11: retryAllPending +param onEachEntry → matcher kedua any().
        every { recovery.state } returns recoveryState
        coEvery { recovery.retryAllPending(any(), any()) } answers { 0 }
    }

    /** Bangun engine sungguhan dengan seluruh kolaborator mock. */
    fun build(scope: CoroutineScope): AutorunEngine = AutorunEngine(
        app = app,
        settings = settings,
        store = store,
        walletManager = mockk(relaxed = true),
        network = mockk(relaxed = true),
        faucetEngine = faucetEngine,
        agent = agent,
        minerWatch = minerWatch,
        scope = scope,
        // v1.6.0: param terakhir konstruktor — fase recovery AUTORUN.
        recovery = recovery,
    )

    companion object {
        /** Wallet dummy (engine test tidak derive key — mock tidak butuh mnemonic). */
        fun wallet(id: Int, address: String = "5Test${1000 + id}fakeAddressX"): Wallet = Wallet(
            id = id,
            address = address,
            createdAt = Instant.now().toString(),
        )
    }
}
