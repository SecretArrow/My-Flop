package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.crypto.KeyPairFlop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * ManualOps — facade satu pintu untuk TOMBOL MANUAL di UI:
 *  - requestFaucet()  : klaim faucet (1 wallet atau semua eligible)
 *  - spendFlop()      : "kirim/transfer FLOP" — transfer native ke alamat tujuan (TransferEngine); BUKAN belanja miner (v1.17.5)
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
    /** v1.10: koordinator proxy (null = test lama; jalur manual direct). */
    val coordinator: com.flop.airdrop.network.ProxyCoordinator? = null,
    private val walletIndexOf: (Wallet) -> Int = { it.id - 1 },
    /** v1.17: rotator mode pesawat (null = test lama tanpa rotasi). */
    private val airplane: AirplaneModeRotator? = null,
) {

    /**
     * v1.10: proxy SPEND utk wallet (path manual spend). Null-safe:
     * unavailable → null di sini; spend nyata tetap gagal jujur via
     * specOrNull di call-site transaksi (lihat spendFlop).
     */
    private suspend fun spendProxyFor(w: Wallet): com.flop.airdrop.network.ProxySpec? =
        try {
            if (coordinator == null) null
            else coordinator.specOrNull(
                com.flop.airdrop.network.ProxyActivity.SPEND, walletIndexOf(w))
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            null
        }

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

    /** v1.5: stop kooperatif — flag diperiksa semua operasi manual di titik aman. */
    private val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Minta stop operasi manual yang sedang berjalan (faucet/refill semua
     * wallet, cek saldo, belanja/recovery). Operasi berhenti di titik aman
     * berikutnya (antar wallet / antar attempt); hasil parsial tetap
     * dipublikasikan. Flag otomatis di-clear saat operasi baru mulai.
     */
    fun requestStop() {
        stopFlag.set(true)
        recovery?.requestStop()
        LogHub.warn("manual: STOP diminta user — operasi berjalan dihentikan di titik aman")
    }

    /** True bila stop sedang diminta (untuk UI: tombol Stop tampil saat busy). */
    fun isStopRequested(): Boolean = stopFlag.get()

    /** Dipakai untuk sign transfer (di-inject FlopEngine; hindari circular ctor). */
    var pairProvider: (Wallet) -> KeyPairFlop = {
        throw IllegalStateException("pairProvider belum di-inject")
    }

    private suspend fun <T> runOp(kind: String, address: String?, block: suspend () -> T): T {
        mutex.withLock {
            // clear stop sisa operasi sebelumnya, lalu jalankan
            stopFlag.set(false)
            _state.value = _state.value.copy(busyKind = kind, busyAddress = address)
            try {
                return block()
            } finally {
                _state.value = _state.value.copy(busyKind = null, busyAddress = null)
                // stop selesai diproses — clear flag supaya toggle Stop tidak "menempel".
                stopFlag.set(false)
            }
        }
    }

    /**
     * v1.14.2 (crash fix): eksekusi op manual dengan jaring-kestamatan —
     * exception apa pun dari engine (proxy unavailable, RPC, wallet korup,
     * decode alamat) diubah OpResult gagal + log, BUKAN exception ke
     * scope.launch UI (Dispatchers.Main) yang mematikan app. Cancellation
     * tetap diteruskan (stop/pause kooperatif).
     */
    private suspend fun runOpGuarded(
        kind: String,
        address: String?,
        block: suspend () -> OpResult,
    ): OpResult {
        val r = try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            publish(OpResult(kind, false, "$kind gagal: ${e.message ?: e.javaClass.simpleName}"))
        }
        return r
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

    // ============ v1.11: pintu publik untuk ManualTaskOrchestrator ============

    /**
     * v1.11: jalankan blok di bawah mutex manual (busyKind + clear stopFlag)
     * — delegasi publik [runOp] supaya ManualTaskOrchestrator (4 tombol
     * Task Manual) memakai GATE YANG SAMA dengan tombol manual lama (satu
     * sumber kebenaran "operasi manual sedang berjalan").
     */
    suspend fun <T> runUnderMutex(kind: String, address: String?, block: suspend () -> T): T =
        runOp(kind, address, block)

    /**
     * v1.11: publish hasil dari luar (delegasi publik [publish]) — dipakai
     * orchestrator supaya `state.last` + notifikasi service (yang memantau
     * history ini) tidak berubah perilakunya.
     */
    fun publishResult(r: OpResult): OpResult = publish(r)

    /**
     * v1.11: recovery via mutex manual (busyKind "recovery") — sebelumnya
     * FlopApp/FlopWorkerService/RecoveryPane memanggil
     * recovery.retryAllPending(5) langsung, BYPASS mutex sehingga bisa
     * menyusup di sela operasi manual lain. [onEachEntry] dipanggil per
     * entri dengan (id, status) untuk progress pane.
     */
    suspend fun runRecovery(
        onEachEntry: suspend (Long, String) -> Unit = { _, _ -> },
    ): OpResult = runOpGuarded("recovery", null) {
        runOp("recovery", null) {
            val ok = recovery?.retryAllPending(5, onEachEntry) ?: 0
            publish(OpResult(
                "recovery", ok > 0,
                when {
                    stopFlag.get() -> "Recovery dihentikan: $ok entri diproses"
                    ok > 0 -> "Recovery: $ok entri dipulihkan"
                    else -> "Recovery: tidak ada entri yang layak diproses"
                },
            ))
        }
    }

    // ============ FAUCET (tombol "Request Faucet") ============

    /**
     * v1.17: rotasi IP proaktif untuk satu wallet (mirror runSerial v1.16.1
     * di ManualTaskOrchestrator) — dipanggil SEBELUM singleClaim saat mode
     * pesawat aktif. Return rotasi (null = rotator tidak ada / pesawat OFF).
     */
    private suspend fun rotateForWallet(cfg: AppSettings.Snapshot, reason: String):
        AirplaneModeRotator.Rotation? {
        if (!cfg.airplaneEnabled) return null
        val rotator = airplane ?: return null
        return rotator.rotateOnce(reason)
    }

    /**
     * Klaim faucet manual. Address null → semua wallet eligible (automatic)
     * atau wallet aktif (manual mode).
     */
    suspend fun requestFaucet(address: String? = null): OpResult = runOpGuarded("faucet", address) {
        runOp("faucet", address) {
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
        var stopped = false
        // v1.17: rotasi proaktif per wallet saat mode pesawat aktif (mirror
        // runSerial v1.16.1 — rotasi SETIAP wallet termasuk pertama).
        // Gagal → wallet di-skip + warn; 2 gagal berturut-turut → stop loop.
        var consecutiveRotFail = 0
        var rotStopped = false
        var rotLastError: String? = null
        for (w in targets) {
            if (stopFlag.get()) { stopped = true; break }
            val rot = rotateForWallet(cfg, "faucet wallet#${w.id}")
            if (rot != null && !rot.ok) {
                consecutiveRotFail++
                rotLastError = rot.error
                LogHub.warn(
                    "manual faucet: rotasi IP wallet #${w.id} gagal — wallet di-skip (${rot.error ?: "?"})")
                if (consecutiveRotFail >= 2) {
                    rotStopped = true
                    LogHub.fail("manual faucet: 2 rotasi gagal berturut — stop loop")
                    break
                }
                continue
            }
            if (rot != null) consecutiveRotFail = 0
            if (faucet.singleClaim(w, shouldStop = { stopFlag.get() })) ok++
        }
        store.saveWallets(all)
        publish(OpResult(
            "faucet", ok > 0,
            when {
                rotStopped -> "Faucet dihentikan: rotasi IP gagal 2× berturut-turut " +
                    "(${rotLastError ?: "?"}) — cek metode rotasi di Settings (mode pesawat)"
                stopped -> "Faucet dihentikan: $ok/${targets.size} wallet diproses"
                ok == targets.size -> "Faucet OK: $ok/${targets.size} wallet"
                else -> "Faucet selesai: $ok/${targets.size} sukses"
            },
            detail = targets.joinToString("\n") { "#${it.id}: ${it.faucetStatus ?: "-"}" },
            txHash = targets.firstOrNull { it.faucetTxHash != null }?.faucetTxHash,
        ))
        }
    }

    // ============ SPEND / KIRIM (tombol "Kirim / Transfer FLOP"; v1.17.5
    // sebelumnya keliru berlabel "Belanja FLOP") ============

    /**
     * Belanja FLOP — transfer native. Address null → wallet aktif (manual)
     * atau wallet eligible pertama dengan saldo cukup (automatic).
     */
    suspend fun spendFlop(
        address: String? = null,
        destAddress: String,
        amountFlop: Double,
    ): OpResult = runOpGuarded("spend", address) {
        runOp("spend", address) {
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
            val found = eligible.firstOrNull {
                transfer.liveBalanceFlop(it.address, spendProxyFor(it)) > amountFlop + 0.01
            }
                ?: return@runOp publish(OpResult(
                    "spend", false, "tidak ada wallet dengan saldo cukup (butuh > $amountFlop FLOP)"))
            found
        }
        // v1.10: belanja manual via recovery — jurnal + retry transient +
        // verifikasi on-chain; hasil entry membawa status akhir.
        // (recovery path me-resolve proxy RECOVERY sendiri di dalam engine.)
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
        // v1.10: tanpa recovery → spend langsung dengan proxy SPEND wallet ini.
        val spendProxy = spendProxyFor(wallet)
        val res = try {
            transfer.spend(wallet, destAddress, amountFlop, spendProxy, pairProvider)
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            return@runOp publish(OpResult("spend", false, "Spend gagal: ${e.message}"))
        }
        publish(OpResult(
            "spend", res.ok,
            if (res.ok) {
                if (res.verified) {
                    "Spend %.6f FLOP → %s… (saldo %.4f → %.4f)".format(
                        res.spentFlop, destAddress.take(8), res.balanceBefore, res.balanceAfter)
                } else {
                    // v1.11.1 (audit 02 P2): submit sukses tapi poll verifikasi
                    // internal belum melihat perubahan on-chain — jangan klaim
                    // "X→Y" seolah tx mendarat (Y = saldo sebelum, menyesatkan).
                    "Spend %.6f FLOP → %s… terkirim (tx %s) — konfirmasi on-chain belum terlihat".format(
                        res.spentFlop, destAddress.take(8), res.txHash?.take(10) ?: "?")
                }
            } else "Spend gagal: ${res.error ?: "?"}",
            txHash = res.txHash,
        ))
        }
    }

    // ============ REFILL (tombol "Refill") ============

    /**
     * Refill manual — klaim faucet ulang tanpa cek saldo (mirror menu 6.2).
     * Address null → semua wallet eligible serial (jeda agentFaucetMinIntervalSec).
     *
     * v1.17: mode pesawat aktif → loop sendiri (bukan agent.refillAll) supaya
     * rotasi IP per wallet jalan DAN klaim tetap serial; OFF → jalur lama.
     */
    suspend fun refill(address: String? = null): OpResult = runOpGuarded("refill", address) {
        runOp("refill", address) {
        val cfg = settings.snapshot()
        val all = store.loadWallets()
        if (address != null) {
            val w = all.find { it.address == address }
            if (w == null) {
                return@runOp publish(OpResult("refill", false, "wallet tidak ditemukan"))
            }
            val done = faucet.singleClaim(w, shouldStop = { stopFlag.get() }, refill = true)
            publish(OpResult(
                "refill", done,
                if (done) "Refill wallet #${w.id} OK" else "Refill wallet #${w.id} gagal (lihat Logs)",
                txHash = w.faucetTxHash,
            ))
        } else if (cfg.airplaneEnabled && airplane != null) {
            // v1.17: jalur refill-all serial dengan rotasi per wallet —
            // klaim serial + jeda min interval (mirror requestFaucet).
            val targets = AccountMode.select(cfg, store)
            var okCount = 0
            var consecutiveRotFail = 0
            var rotStopped = false
            var rotLastError: String? = null
            for ((i, w) in targets.withIndex()) {
                if (stopFlag.get()) break
                val rot = rotateForWallet(cfg, "refill wallet#${w.id}")
                if (rot != null && !rot.ok) {
                    consecutiveRotFail++
                    rotLastError = rot.error
                    LogHub.warn(
                        "manual refill: rotasi IP wallet #${w.id} gagal — wallet di-skip (${rot.error ?: "?"})")
                    if (consecutiveRotFail >= 2) {
                        rotStopped = true
                        LogHub.fail("manual refill: 2 rotasi gagal berturut — stop loop")
                        break
                    }
                    continue
                }
                if (rot != null) consecutiveRotFail = 0
                if (faucet.singleClaim(w, shouldStop = { stopFlag.get() }, refill = true)) okCount++
                if (i < targets.size - 1 && cfg.agentFaucetMinIntervalSec > 0) {
                    delay(cfg.agentFaucetMinIntervalSec * 1000L)
                }
            }
            store.saveWallets(all)
            val stopped = stopFlag.get() || rotStopped
            publish(OpResult(
                "refill", okCount > 0,
                when {
                    rotStopped -> "Refill dihentikan: rotasi IP gagal 2× berturut-turut " +
                        "(${rotLastError ?: "?"}) — cek metode rotasi di Settings (mode pesawat)"
                    stopped -> "Refill dihentikan: $okCount/${targets.size} wallet diproses"
                    else -> "Refill selesai: $okCount/${targets.size} wallet sukses"
                },
            ))
        } else {
            val okCount = agent.refillAll({ _, _, _, _ -> }, shouldStop = { stopFlag.get() })
            val total = AccountMode.select(cfg, store).size
            val stopped = stopFlag.get()
            publish(OpResult(
                "refill", okCount > 0,
                when {
                    stopped -> "Refill dihentikan: $okCount/$total wallet diproses"
                    else -> "Refill selesai: $okCount/$total wallet sukses"
                },
            ))
        }
        }
    }

    // ============ BALANCES (tombol "Refresh Saldo") ============

    /**
     * v1.14.3 (inkremental): onProgress opsional diteruskan ke FaucetEngine —
     * (done,total) per wallet selesai + entry hasil wallet tsb (entry null =
     * event progres saja). Default no-op = perilaku lama persis (pemanggil
     * WorkerScreen/Dashboard/AI tak berubah); publish OpResult akhir sama.
     */
    suspend fun refreshBalances(
        onProgress: suspend (done: Int, total: Int, entry: Pair<String, com.flop.airdrop.data.BalanceEntry>?) -> Unit = { _, _, _ -> },
    ): OpResult = runOpGuarded("balances", null) {
        runOp("balances", null) {
            var pd = 0
            var pt = 0
            val result = faucet.checkAllBalances(
                { d, t -> pd = d; pt = t },
                shouldStop = { stopFlag.get() },
                onEntry = { addr, e -> onProgress(pd, pt, addr to e) },
            )
            val total = result.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
            val stopped = stopFlag.get()
            publish(OpResult(
                "balances", true,
                if (stopped) "Cek saldo dihentikan: %.4f FLOP (parsial)".format(total)
                else "Saldo di-refresh: %.4f FLOP total".format(total),
            ))
        }
    }
}
