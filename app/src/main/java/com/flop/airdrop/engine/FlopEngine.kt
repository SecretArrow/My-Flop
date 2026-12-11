package com.flop.airdrop.engine

import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Composition root manual (DI tanpa Hilt): satu instance engine dibagikan ke
 * Activity & Service via FlopApp. balanceFlow: ringkasan saldo untuk dashboard.
 */
class FlopEngine(
    private val app: FlopApp,
    val settings: AppSettings,
    val store: JsonStore,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    data class BalanceSummary(
        val walletCount: Int = 0,
        val totalFlop: Double = 0.0,
        val updatedAt: Long = 0,
    )

    private val _balanceFlow = MutableStateFlow(BalanceSummary())
    val balanceFlow: StateFlow<BalanceSummary> = _balanceFlow.asStateFlow()

    init {
        // refresh ringkasan saldo saat start + tiap kali balances.json berubah
        scope.launch {
            refreshBalanceSummary()
            kotlinx.coroutines.delay(5000)
        }
    }

    fun refreshBalanceSummary() {
        scope.launch {
            val b = store.loadBalances()
            val total = b.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
            _balanceFlow.value = BalanceSummary(b.size, total, System.currentTimeMillis())
        }
    }

    val network: FlopNetwork = FlopNetwork(
        settingsRpcUrl = { kotlinx.coroutines.runBlocking { settings.snapshot().rpcUrl } },
        connectTimeoutSec = 15,
        callTimeoutSec = 60,
    )

    val faucetClient = FaucetClient(network) {
        kotlinx.coroutines.runBlocking { settings.snapshot().faucetUrl }
    }

    val walletManager = WalletManager(store, settings)

    // IP-Guard: 1 IP = 1 wallet (fitur on/off di Settings; skip wallet lain + peringatan).
    val ipGuard = IpGuard(app, settings, network)

    // Rotasi IP via on/off Mode Pesawat (adb_root | accessibility | manual).
    val airplane = AirplaneModeRotator(app, settings, network, ipGuard, scope)

    val faucet = FaucetEngine(app, settings, store, walletManager, network, faucetClient, scope, ipGuard = ipGuard)
    val agent = AgentEngine(app, settings, store, walletManager, network, faucet)
    val minerWatch = MinerWatchEngine(app, settings, store, network, agent)

    init {
        // Notifikasi ketika wallet di-SKIP karena IP dipakai wallet lain
        // (permintaan user: "beri peringatan dan tak usah dikerjakan").
        ipGuard.onBlocked = { address, reason ->
            try {
                val nm = app.getSystemService(android.content.Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
                val n = com.flop.airdrop.service.Notifications.statusNotification(
                    app, "IP-Guard: wallet dilewati",
                    (reason ?: "IP sedang dipakai wallet lain") + " — tugas $address di-SKIP",
                )
                nm.notify(3005, n)
            } catch (_: Exception) {}
        }
    }

    // Fitur "Belanja FLOP": transfer native (transfer_keep_alive) via RPC.
    val transfer = TransferEngine(settings, store, network)

    // Facade tombol manual (faucet / belanja / refill / refresh saldo).
    val manualOps = ManualOps(
        settings = settings,
        store = store,
        faucet = faucet,
        agent = agent,
        transfer = transfer,
        scope = scope,
    ).apply {
        // inject pair provider dari walletManager (hindari circular ctor)
        pairProvider = { w -> walletManager.pairOf(w) }
    }

    // Katalog model AI (fetch/search/free-filter) untuk Settings & AI screen.
    val aiModelCatalog = com.flop.airdrop.ai.AiModelCatalog(settings, network)

    fun refreshBalancesAfterJob() = refreshBalanceSummary()
}
