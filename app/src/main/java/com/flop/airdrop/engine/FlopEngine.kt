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
    val faucet = FaucetEngine(app, settings, store, walletManager, network, faucetClient, scope)
    val agent = AgentEngine(app, settings, store, walletManager, network, faucet)
    val minerWatch = MinerWatchEngine(app, settings, store, network, agent)

    fun refreshBalancesAfterJob() = refreshBalanceSummary()
}
