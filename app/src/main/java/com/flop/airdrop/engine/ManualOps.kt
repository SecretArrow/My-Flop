package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.crypto.KeyPairFlop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * ManualOps — facade satu pintu untuk TOMBOL MANUAL di UI:
 *  - requestFaucet()  : klaim faucet (1 wallet atau semua eligible)
 *  - spendFlop()      : "belanja FLOP" — transfer native ke alamat tujuan (TransferEngine)
 *  - refill()         : refill faucet (1 wallet atau semua eligible)
 *  - refreshBalances(): cek saldo live semua wallet
 *
 * Semua operasi berjalan di scope engine (bukan UI), publish state ke
 * [state] agar UI reaktif; concurrency-guard via mutex (satu opsi manual
 * pada satu waktu) supaya double-tap tidak menggandakan tx.
 *
 * Log penuh via LogHub; hasil juga dipantau FlopWorkerService untuk
 * notifikasi background (notifyManualResult).
 */
class ManualOps(
    private val settings: AppSettings,
    private val store: JsonStore,
    private val faucet: FaucetEngine,
    private val agent: AgentEngine,
    private val transfer: TransferEngine,
    private val scope: kotlinx.coroutines.CoroutineScope,
    /** v1.4: belanja lewat RecoveryEngine (jurnal + retry + verifikasi). */
    private val recovery: RecoveryEngine? = null,
) {

    /** Hasil satu operasi manual untuk UI & notifikasi. */
    data class OpResult(
        val kind: String,        // faucet | spend | refill | balances
        val ok: Boolean,
        val message: String,
        val detail: String = "",
        val txHash: String? = null,
        val atMs: Long = System.currentTimeMillis(),
    )

    /** Status manual ops untuk UI (busy + hasil terakhir). */
    data class ManualState(
        val busyKind: String? = null,
        val busyAddress: String? = null,
        val last: OpResult? = null,
        val history: List<OpResult> = emptyList(),
    )

    private val _state = MutableStateFlow(ManualState())
    val state: StateFlow<ManualState> = _state.asStateFlow()

    private val mutex = Mutex()

    /** Dipakai untuk sign transfer (di-inject FlopEngine; hindari circular ctor). */
    var pairProvider: (Wallet) -> KeyPairFlop = {
        throw IllegalStateException("pairProvider belum di-inject")
    }

    private suspend fun <T> runOp(kind: String, address: String?, block: suspend () -> T): T {
        mutex.withLock {
            _state.value = _state.value.copy(busyKind = kind, busyAddress = address)
            try {
                return block()
            } finally {
                _state.value = _state.value.copy(busyKind = null, busyAddress = null)
            }
        }
    }

    private fun publish(r: OpResult): OpResult {
        LogHub.log(
            if (r.ok) LogHub.Tag.OK else LogHub.Tag.FAIL,
            "manual ${r.kind}: ${r.message}",
        )
        _state.value = _state.value.copy(
            last = r,
            history = (_state.value.history + r).takeLast(50),
        )
        return r
    }

    // ============ FAUCET (tombol "Request Faucet") ============

    /**
     * Klaim faucet manual. Address null → semua wallet eligible (automatic)
     * atau wallet aktif (manual mode).
     */
    suspend fun requestFaucet(address: String? = null): OpResult = runOp("faucet", address) {
        val cfg = settings.snapshot()
        val all = store.loadWallets()
        val targets: List<Wallet> = if (address != null) {
            val w = all.find { it.address == address }
            if (w == null) {
                return@runOp publish(OpResult("faucet", false, "wallet tidak ditemukan"))
            }
            listOf(w)
        } else {
            val eligible = AccountMode.select(cfg, store)
            if (eligible.isEmpty()) {
                return@runOp publish(OpResult("faucet", false, "tidak ada wallet eligible"))
            }
            eligible
        }
        var ok = 0
        for (w in targets) {
            if (faucet.singleClaim(w)) ok++
        }
        store.saveWallets(all)
        publish(OpResult(
            "faucet", ok > 0,
            if (ok == targets.size) "Faucet OK: $ok/${targets.size} wallet" else "Faucet selesai: $ok/${targets.size} sukses",
            detail = targets.joinToString("\n") { "#${it.id}: ${it.faucetStatus ?: "-"}" },
            txHash = targets.firstOrNull { it.faucetTxHash != null }?.faucetTxHash,
        ))
    }

    // ============ SPEND / BELANJA (tombol "Belanja FLOP") ============

    /**
     * Belanja FLOP — transfer native. Address null → wallet aktif (manual)
     * atau wallet eligible pertama dengan saldo cukup (automatic).
     */
    suspend fun spendFlop(
        address: String? = null,
        destAddress: String,
        amountFlop: Double,
    ): OpResult = runOp("spend", address) {
        val cfg = settings.snapshot()
        val all = store.loadWallets()
        val wallet: Wallet = if (address != null) {
            val w = all.find { it.address == address }
            if (w == null) {
                return@runOp publish(OpResult("spend", false, "wallet tidak ditemukan"))
            }
            w
        } else {
            val eligible = AccountMode.select(cfg, store)
            val found = eligible.firstOrNull { transfer.liveBalanceFlop(it.address) > amountFlop + 0.01 }
                ?: return@runOp publish(OpResult(
                    "spend", false, "tidak ada wallet dengan saldo cukup (butuh > $amountFlop FLOP)"))
            found
        }
        // v1.4: belanja manual via recovery — jurnal + retry transient +
        // verifikasi on-chain; hasil entry membawa status akhir.
        if (recovery != null) {
            val r = recovery.spendWithRecovery(wallet.id, wallet.address, destAddress, amountFlop)
            return@runOp publish(OpResult(
                "spend", r.ok,
                if (r.ok) {
                    "Spend %.6f FLOP → %s… (status %s)".format(
                        amountFlop, destAddress.take(8), r.entry.status)
                } else {
                    "Spend gagal: ${r.message} (status ${r.entry.status})"
                },
                txHash = r.entry.txHash,
            ))
        }
        val res = transfer.spend(wallet, destAddress, amountFlop, pairProvider)
        publish(OpResult(
            "spend", res.ok,
            if (res.ok) {
                "Spend %.6f FLOP → %s… (saldo %.4f → %.4f)".format(
                    res.spentFlop, destAddress.take(8), res.balanceBefore, res.balanceAfter)
            } else "Spend gagal: ${res.error ?: "?"}",
            txHash = res.txHash,
        ))
    }

    // ============ REFILL (tombol "Refill") ============

    /**
     * Refill manual — klaim faucet ulang tanpa cek saldo (mirror menu 6.2).
     * Address null → semua wallet eligible serial (jeda agentFaucetMinIntervalSec).
     */
    suspend fun refill(address: String? = null): OpResult = runOp("refill", address) {
        val cfg = settings.snapshot()
        val all = store.loadWallets()
        if (address != null) {
            val w = all.find { it.address == address }
            if (w == null) {
                return@runOp publish(OpResult("refill", false, "wallet tidak ditemukan"))
            }
            val done = faucet.singleClaim(w)
            publish(OpResult(
                "refill", done,
                if (done) "Refill wallet #${w.id} OK" else "Refill wallet #${w.id} gagal (lihat Logs)",
                txHash = w.faucetTxHash,
            ))
        } else {
            val okCount = agent.refillAll { _, _, _, _ -> }
            val total = AccountMode.select(cfg, store).size
            publish(OpResult("refill", okCount > 0, "Refill selesai: $okCount/$total wallet sukses"))
        }
    }

    // ============ BALANCES (tombol "Refresh Saldo") ============

    suspend fun refreshBalances(): OpResult = runOp("balances", null) {
        val result = faucet.checkAllBalances { _, _ -> }
        val total = result.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        publish(OpResult("balances", true, "Saldo di-refresh: %.4f FLOP total".format(total)))
    }
}
