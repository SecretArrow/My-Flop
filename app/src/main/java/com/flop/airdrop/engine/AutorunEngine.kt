package com.flop.airdrop.engine

import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * AUTORUN (config #2) — orkestrator otomatis yang mengerjakan SEMUA
 * kemungkinan (faucet, spend miner, refill, voucher) setelah ada wallet,
 * dengan log lengkap ke LogHub.
 *
 * Loop utama (while isActive):
 *  a. Baca snapshot setting; bila !cfg.autorun -> idle 10 detik (log sekali).
 *  b. Wallet eligible via [AccountMode.select]; bila kosong ->
 *     waitingForWallet=true, log "menunggu wallet" tiap ~30 detik.
 *  c. Ada wallet -> jalankan SATU SIKLUS penuh (semua fase).
 *  d. Tunggu cfg.autorunIntervalSec, ulang.
 *
 * Satu siklus (tiap fase dibungkus try/catch, CancellationException
 * diteruskan — satu fase gagal tidak mematikan siklus):
 *  1. Log "AUTORUN siklus #N mulai — M wallet eligible (mode=...)".
 *  2. SALDO  : faucetEngine.checkAllBalances (paralel internal) ->
 *              LogHub.summary total FLOP.
 *  3. FAUCET : per wallet eligible PARALEL (Semaphore agentConcurrency):
 *              cek saldo live agent.liveBalanceFlop; saldo < agentMinFlop
 *              DAN faucet belum sukses hari ini (w.faucetStatus/f.lastAt)
 *              -> faucetEngine.singleClaim. Antar klaim dijaga interval
 *              agentFaucetMinIntervalSec oleh claim gate internal.
 *  4. SPEND  : bila minerWatchEnabled -> minerWatch.refreshOnce() (sweep +
 *              auto-drain sudah bila minerAutoSpend; counter sukses diambil
 *              dari delta status.autoSpendOkCount); bila minerWatchEnabled
 *              false -> jalankan sesi spend langsung: agent.fetchOffers +
 *              filter offerUsable, satu sesi per wallet yang saldonya cukup
 *              (fase sinkron — drain internal sudah rate-limited).
 *  5. REFILL : per wallet eligible PARALEL (Semaphore agentConcurrency)
 *              yang saldo live < agentMinFlop dan belum diklaim sukses di
 *              fase faucet siklus ini -> faucetEngine.singleClaim.
 *  6. VOUCHER: faucetEngine.checkAllVouchers bila jumlah wallet kecil
 *              (murah) -> LogHub.summary.
 *  7. LogHub.summary "AUTORUN siklus #N selesai dalam X.Xs —
 *     faucet:+A spend:+B refill:+C" + update counter di [AutorunState].
 *
 * Mode manual: [AccountMode.select] sudah memfilter — wallet lain TIDAK
 * diproses sama sekali; dicatat dengan log "mode manual — hanya wallet
 * #id <addr>". Tidak ada thread pool baru — seluruh coroutine berjalan di
 * scope yang di-inject.
 */
class AutorunEngine(
    private val app: FlopApp,
    private val settings: AppSettings,
    private val store: JsonStore,
    private val walletManager: WalletManager,
    private val network: FlopNetwork,
    private val faucetEngine: FaucetEngine,
    private val agent: AgentEngine,
    private val minerWatch: MinerWatchEngine,
    private val scope: CoroutineScope,
    /** IP-Guard + rotasi pesawat (nullable utk test lama). */
    private val ipGuard: IpGuard? = null,
    private val airplane: AirplaneModeRotator? = null,
) {

    // ================= Status =================

    private val _status = MutableStateFlow(AutorunState())
    val status: StateFlow<AutorunState> = _status.asStateFlow()

    @Volatile private var runningFlag = false
    @Volatile private var waitingFlag = false
    @Volatile private var loopJob: Job? = null

    private var cycleNo = 0
    private var lastCycleAtMs = 0L
    private var lastSummaryText = ""
    private var walletsEligibleCount = 0

    private val faucetTotal = AtomicInteger(0)
    private val spendTotal = AtomicInteger(0)
    private val refillTotal = AtomicInteger(0)

    /** Anti tumpang-tindih antara siklus loop dan refreshNow manual. */
    private val cycleMutex = Mutex()

    /** Claim gate: jarak minimal antar klaim faucet (agentFaucetMinIntervalSec). */
    private val claimGate = Mutex()
    private val lastClaimMs = AtomicLong(0)

    private companion object {
        const val DISABLED_POLL_MS = 10_000L
        const val NO_WALLET_POLL_MS = 30_000L
        const val VOUCHER_MAX_WALLETS = 10
    }

    // ================= Control =================

    /** Mulai loop orkestrator (idempotent — job aktif -> langsung return). */
    fun start() {
        if (loopJob?.isActive == true) return
        runningFlag = true
        pushState()
        loopJob = scope.launch { runLoop() }
        LogHub.info("AUTORUN start — orkestrator siap")
    }

    /** Hentikan loop: cancel job + reset flag (idempotent). */
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        runningFlag = false
        waitingFlag = false
        pushState()
        LogHub.info("AUTORUN stop — orkestrator dihentikan")
    }

    /**
     * Jalankan SATU siklus sekarang tanpa menunggu jadwal loop. No-op bila
     * autorun dimatikan di setting atau siklus lain sedang berjalan.
     */
    fun refreshNow() {
        scope.launch {
            val cfg = try {
                settings.snapshot()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("AUTORUN refreshNow: gagal baca setting — ${e.message}")
                return@launch
            }
            if (!cfg.autorun) {
                LogHub.warn("AUTORUN refreshNow ditolak — autorun nonaktif di setting")
                return@launch
            }
            if (!cycleMutex.tryLock()) {
                LogHub.info("AUTORUN refreshNow: siklus sedang berjalan — abaikan")
                return@launch
            }
            try {
                val wallets = try {
                    AccountMode.select(cfg, store)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.fail("AUTORUN refreshNow: gagal muat wallet — ${e.message}")
                    emptyList()
                }
                if (wallets.isEmpty()) {
                    LogHub.warn("AUTORUN refreshNow: tidak ada wallet eligible (mode=${cfg.accountMode})")
                } else {
                    runOneCycle(cfg, wallets)
                }
            } finally {
                cycleMutex.unlock()
            }
        }
    }

    // ================= Loop utama =================

    private suspend fun runLoop() {
        var disabledLogged = false
        try {
            while (currentCoroutineContext().isActive) {
                val cfg = try {
                    settings.snapshot()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // setting tak terbaca (mis. DataStore sibuk) — loop tak boleh mati
                    LogHub.fail("AUTORUN: gagal baca setting — ${e.message}")
                    delay(DISABLED_POLL_MS)
                    continue
                }
                if (!cfg.autorun) {
                    if (!disabledLogged) {
                        disabledLogged = true
                        LogHub.info("AUTORUN nonaktif — menunggu diaktifkan")
                    }
                    waitingFlag = false
                    pushState()
                    delay(DISABLED_POLL_MS)
                    continue
                }
                disabledLogged = false

                val wallets = try {
                    AccountMode.select(cfg, store)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.fail("AUTORUN: gagal memuat wallet — ${e.message}")
                    emptyList()
                }

                if (wallets.isEmpty()) {
                    waitingFlag = true
                    pushState()
                    LogHub.info("AUTORUN menunggu wallet — belum ada wallet eligible (mode=${cfg.accountMode})")
                    delay(NO_WALLET_POLL_MS)
                    continue
                }

                waitingFlag = false
                pushState()
                cycleMutex.withLock { runOneCycle(cfg, wallets) }
                delay(cfg.autorunIntervalSec.coerceAtLeast(1) * 1000L)
            }
        } catch (e: CancellationException) {
            LogHub.info("AUTORUN loop dibatalkan")
        } catch (e: Exception) {
            LogHub.fail("AUTORUN loop mati: ${e.message}")
        } finally {
            runningFlag = false
            waitingFlag = false
            pushState()
        }
    }

    // ================= Satu siklus =================

    private suspend fun runOneCycle(cfg: AppSettings.Snapshot, wallets: List<Wallet>) {
        cycleNo += 1
        val n = cycleNo
        val t0 = System.nanoTime()
        LogHub.info("AUTORUN siklus #$n mulai — ${wallets.size} wallet eligible (mode=${cfg.accountMode})")
        if (AccountMode.isManual(cfg)) {
            val w = wallets.first()
            LogHub.info("AUTORUN mode manual — hanya wallet #${w.id} ${short(w.address)}")
        }
        walletsEligibleCount = wallets.size
        pushState()

        val claimStates: Map<String, WalletClaimState> = try {
            store.loadClaimStates()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.warn("AUTORUN: gagal memuat claim state — ${e.message}")
            emptyMap()
        }
        val claimedThisCycle: MutableSet<String> = ConcurrentHashMap.newKeySet()

        // v1.5.2: centang tugas (checkbox di tab Worker) — fase yang tidak
        // dicentang dilewati dengan log ringkas; siklus tetap utuh.
        if (!cfg.taskBalanceCheckEnabled) {
            LogHub.info("AUTORUN fase saldo: dilewati — tugas tidak dicentang")
        } else {
            phaseBalances()
        }
        val faucetOk = if (!cfg.taskFaucetEnabled) {
            LogHub.info("AUTORUN fase faucet: dilewati — tugas tidak dicentang"); 0
        } else {
            phaseFaucet(cfg, wallets, claimStates, claimedThisCycle)
        }
        val spendOk = if (!cfg.taskSpendEnabled) {
            LogHub.info("AUTORUN fase spend: dilewati — tugas tidak dicentang"); 0
        } else {
            phaseSpend(cfg, wallets)
        }
        val refillOk = if (!cfg.taskRefillEnabled) {
            LogHub.info("AUTORUN fase refill: dilewati — tugas tidak dicentang"); 0
        } else {
            phaseRefill(cfg, wallets, claimedThisCycle)
        }
        if (!cfg.taskVoucherEnabled) {
            LogHub.info("AUTORUN fase voucher: dilewati — tugas tidak dicentang")
        } else {
            phaseVouchers(cfg, wallets)
        }

        faucetTotal.addAndGet(faucetOk)
        spendTotal.addAndGet(spendOk)
        refillTotal.addAndGet(refillOk)

        val secs = (System.nanoTime() - t0) / 1e9
        val summary =
            "AUTORUN siklus #$n selesai dalam %.1fs — faucet:+$faucetOk spend:+$spendOk refill:+$refillOk"
                .format(secs)
        LogHub.summary(summary)
        lastSummaryText = summary
        lastCycleAtMs = System.currentTimeMillis()
        pushState()
    }

    // ================= Fase 2: SALDO =================

    private suspend fun phaseBalances() {
        try {
            val balances = faucetEngine.checkAllBalances(onProgress = { _, _ -> })
            val total = balances.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
            LogHub.summary("AUTORUN saldo: ${balances.size} wallet, total %.4f FLOP".format(total))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN fase saldo error: ${e.message}")
        }
    }

    // ================= Fase 3: FAUCET =================

    /** Klaim faucet paralel untuk wallet saldo rendah yang belum sukses hari ini. */
    private suspend fun phaseFaucet(
        cfg: AppSettings.Snapshot,
        wallets: List<Wallet>,
        claimStates: Map<String, WalletClaimState>,
        claimedThisCycle: MutableSet<String>,
    ): Int {
        return try {
            val okCount = AtomicInteger(0)
            coroutineScope {
                val sem = Semaphore(cfg.agentConcurrency.coerceAtLeast(1))
                for (w in wallets) {
                    launch {
                        sem.withPermit {
                            faucetOne(cfg, w, claimStates[w.address], claimedThisCycle, okCount)
                        }
                    }
                }
            }
            LogHub.summary("AUTORUN faucet: +${okCount.get()} klaim sukses")
            okCount.get()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN fase faucet error: ${e.message}")
            0
        }
    }

    private suspend fun faucetOne(
        cfg: AppSettings.Snapshot,
        w: Wallet,
        state: WalletClaimState?,
        claimedThisCycle: MutableSet<String>,
        okCount: AtomicInteger,
    ) {
        try {
            val balance = agent.liveBalanceFlop(w.address)
            if (balance >= cfg.agentMinFlop) {
                LogHub.info(
                    "AUTORUN faucet #${w.id}: saldo %.2f >= min %.2f — skip"
                        .format(balance, cfg.agentMinFlop)
                )
                return
            }
            if (faucetClaimedToday(w, state)) {
                LogHub.info("AUTORUN faucet #${w.id}: sudah sukses hari ini — skip")
                return
            }
            LogHub.info(
                "AUTORUN faucet #${w.id}: saldo %.2f < %.2f — klaim"
                    .format(balance, cfg.agentMinFlop)
            )
            val ok = gatedClaim(cfg, w)
            if (ok) {
                claimedThisCycle.add(w.address)
                okCount.incrementAndGet()
                LogHub.ok("AUTORUN faucet #${w.id} ${short(w.address)}: klaim OK")
            } else {
                LogHub.fail("AUTORUN faucet #${w.id} ${short(w.address)}: klaim gagal")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN faucet #${w.id} error: ${e.message}")
        }
    }

    // ================= Fase 4: SPEND MINER =================

    private suspend fun phaseSpend(cfg: AppSettings.Snapshot, wallets: List<Wallet>): Int {
        return try {
            if (cfg.minerWatchEnabled) {
                LogHub.info(
                    "AUTORUN spend: miner-watch aktif — refreshOnce (sweep + auto-drain bila minerAutoSpend=${cfg.minerAutoSpend})"
                )
                val before = minerWatch.status.value.autoSpendOkCount
                minerWatch.refreshOnce()
                val ok = (minerWatch.status.value.autoSpendOkCount - before).toInt().coerceAtLeast(0)
                LogHub.summary("AUTORUN spend: +$ok sesi (via miner-watch)")
                ok
            } else {
                spendDirect(cfg, wallets)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN fase spend error: ${e.message}")
            0
        }
    }

    /**
     * Jalur spend langsung saat miner-watch dimatikan: satu sesi per wallet
     * eligible bila ada offer usable dan saldo cukup (fase sinkron — sesi
     * dipanggil berurutan, rate-limit drain internal tidak berlaku di sini).
     */
    private suspend fun spendDirect(cfg: AppSettings.Snapshot, wallets: List<Wallet>): Int {
        LogHub.info("AUTORUN spend: miner-watch nonaktif — sesi spend langsung per wallet")
        val offers = agent.fetchOffers(null).filter { agent.offerUsable(it, cfg) }
            .sortedBy { it.minEscrow }
        if (offers.isEmpty()) {
            LogHub.warn("AUTORUN spend: tidak ada offer usable — skip")
            return 0
        }
        var ok = 0
        for (w in wallets) {
            try {
                val balance = agent.liveBalanceFlop(w.address)
                val best = offers.firstOrNull { it.minEscrow <= balance - cfg.agentSpendReserve }
                if (best == null) {
                    LogHub.info(
                        "AUTORUN spend #${w.id}: saldo %.2f tidak cukup untuk offer termurah — skip"
                            .format(balance)
                    )
                    continue
                }
                val spend = agent.computeSpend(balance, best.minEscrow, cfg)
                if (spend == null || spend <= 0.0) {
                    LogHub.info(
                        "AUTORUN spend #${w.id}: spend di bawah ambang (saldo %.2f) — skip"
                            .format(balance)
                    )
                    continue
                }
                val res = agent.runSession(
                    AgentEngine.PlanItem(w, balance, spend, best, "planned"),
                    "autorun spend",
                )
                if (res.ok) {
                    ok++
                    LogHub.ok(
                        "AUTORUN spend #${w.id} ${short(w.address)}: sesi OK (spend %.2f FLOP, miner ${best.miner})"
                            .format(spend)
                    )
                } else {
                    LogHub.warn(
                        "AUTORUN spend #${w.id} ${short(w.address)}: sesi gagal (status=${res.status})"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("AUTORUN spend #${w.id} error: ${e.message}")
            }
        }
        LogHub.summary("AUTORUN spend: $ok/${wallets.size} sesi sukses")
        return ok
    }

    // ================= Fase 5: REFILL =================

    /** Refill paralel untuk wallet yang tetap di bawah ambang setelah spend. */
    private suspend fun phaseRefill(
        cfg: AppSettings.Snapshot,
        wallets: List<Wallet>,
        claimedThisCycle: MutableSet<String>,
    ): Int {
        return try {
            val okCount = AtomicInteger(0)
            coroutineScope {
                val sem = Semaphore(cfg.agentConcurrency.coerceAtLeast(1))
                for (w in wallets) {
                    launch {
                        sem.withPermit {
                            refillOne(cfg, w, claimedThisCycle, okCount)
                        }
                    }
                }
            }
            LogHub.summary("AUTORUN refill: +${okCount.get()} klaim sukses")
            okCount.get()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN fase refill error: ${e.message}")
            0
        }
    }

    private suspend fun refillOne(
        cfg: AppSettings.Snapshot,
        w: Wallet,
        claimedThisCycle: MutableSet<String>,
        okCount: AtomicInteger,
    ) {
        try {
            if (w.address in claimedThisCycle) {
                LogHub.info("AUTORUN refill #${w.id}: baru diklaim fase faucet siklus ini — skip")
                return
            }
            val balance = agent.liveBalanceFlop(w.address)
            if (balance >= cfg.agentMinFlop) {
                LogHub.info(
                    "AUTORUN refill #${w.id}: saldo %.2f >= min %.2f — skip"
                        .format(balance, cfg.agentMinFlop)
                )
                return
            }
            LogHub.info(
                "AUTORUN refill #${w.id}: saldo %.2f < %.2f — klaim ulang"
                    .format(balance, cfg.agentMinFlop)
            )
            val ok = gatedClaim(cfg, w)
            if (ok) {
                okCount.incrementAndGet()
                LogHub.ok("AUTORUN refill #${w.id} ${short(w.address)}: klaim OK")
            } else {
                LogHub.fail("AUTORUN refill #${w.id} ${short(w.address)}: klaim gagal")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN refill #${w.id} error: ${e.message}")
        }
    }

    // ================= Fase 6: VOUCHER =================

    private suspend fun phaseVouchers(cfg: AppSettings.Snapshot, wallets: List<Wallet>) {
        try {
            if (wallets.size > VOUCHER_MAX_WALLETS) {
                LogHub.info(
                    "AUTORUN voucher: skip — ${wallets.size} wallet > $VOUCHER_MAX_WALLETS (cek voucher manual via UI)"
                )
                return
            }
            val vouchers = faucetEngine.checkAllVouchers(onProgress = { _, _ -> })
            LogHub.summary("AUTORUN voucher: ${vouchers.size} wallet, total %.4f FLOP".format(vouchers.values.sum()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("AUTORUN fase voucher error: ${e.message}")
        }
    }

    // ================= Helper =================

    /**
     * Klaim faucet dengan jarak minimal antar mulai klaim
     * (cfg.agentFaucetMinIntervalSec) — gate global untuk fase faucet & refill.
     */
    private suspend fun gatedClaim(cfg: AppSettings.Snapshot, w: Wallet): Boolean {
        val minSec = cfg.agentFaucetMinIntervalSec.coerceAtLeast(0)
        if (minSec > 0) {
            claimGate.withLock {
                val since = System.currentTimeMillis() - lastClaimMs.get()
                val minMs = minSec * 1000L
                if (since in 0 until minMs) delay(minMs - since)
                lastClaimMs.set(System.currentTimeMillis())
            }
        }
        // IP-Guard (1 IP = 1 wallet): bila IP sedang dipakai wallet lain dan
        // rotasi pesawat AKTIF → on/off mode pesawat dulu (IP baru), lalu
        // kerjakan wallet ini; selesai → pemakaian IP dicatat & siklus lanjut.
        // Bila rotasi nonaktif / gagal → wallet di-SKIP dengan peringatan
        // (permintaan: "beri peringatan dan tak usah dikerjakan").
        if (ipGuard != null && cfg.ipGuardEnabled) {
            var allowed = ipGuard.acquire(w.address, "faucet")
            if (!allowed) {
                if (cfg.airplaneEnabled && airplane != null) {
                    LogHub.info("AUTORUN: IP dipakai wallet lain — rotasi mode pesawat untuk #${w.id}")
                    val rot = airplane.rotateOnce("faucet #${w.id} ${short(w.address)}")
                    if (rot.ok) {
                        allowed = ipGuard.acquire(w.address, "faucet")
                    } else {
                        LogHub.warn("AUTORUN: rotasi pesawat gagal (${rot.error}) — #${w.id} di-SKIP")
                    }
                }
                if (!allowed) {
                    LogHub.warn("AUTORUN: #${w.id} ${short(w.address)} di-SKIP — ${ipGuard.state.value.lastBlockedReason ?: "IP dipakai wallet lain"}")
                    return false
                }
            }
            val ok = faucetEngine.singleClaim(w)
            ipGuard.release(w.address, "faucet")
            return ok
        }
        return faucetEngine.singleClaim(w)
    }

    /** True bila wallet / claim state menandakan faucet sukses pada hari ini. */
    private fun faucetClaimedToday(w: Wallet, state: WalletClaimState?): Boolean {
        val today = LocalDate.now().toString()
        if (w.faucetStatus == "success" && isoToDate(w.faucetLastAt) == today) return true
        return state?.success == true && isoToDate(state.lastAt) == today
    }

    /** Parse ISO instant -> tanggal lokal; null bila format tidak dikenal. */
    private fun isoToDate(iso: String?): String? = iso?.let {
        try {
            Instant.parse(it).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        } catch (e: Exception) {
            null
        }
    }

    private fun short(a: String): String =
        if (a.length > 12) "${a.take(6)}…${a.takeLast(4)}" else a

    private fun pushState() {
        _status.value = AutorunState(
            running = runningFlag,
            cycle = cycleNo,
            lastCycleAt = lastCycleAtMs,
            lastSummary = lastSummaryText,
            walletsEligible = walletsEligibleCount,
            actionsDone = AutorunState.ActionsDone(
                faucetOk = faucetTotal.get(),
                spendOk = spendTotal.get(),
                refillOk = refillTotal.get(),
            ),
            waitingForWallet = waitingFlag,
        )
    }
}
