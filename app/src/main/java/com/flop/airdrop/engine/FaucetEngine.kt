package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.RunState
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyActivity.FAUCET as ProxyActivityFAUCET
import com.flop.airdrop.network.ProxyActivity.REFILL as ProxyActivityREFILL
import com.flop.airdrop.network.ProxyParser
import com.flop.airdrop.network.ProxySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Faucet worker engine — port faucetWorker/runBatch/processWallet (spec 02 §7–8).
 *
 * Batch windowing BATCH_SIZE + CONCURRENCY worker paralel, checkpoint run_state.json
 * per wallet, pause/resume/stop interruptible, nonce kanonik epoch-ms, retry backoff
 * dengan rotasi proxy, loop opsional. Scope di-inject (service memiliki lifecycle).
 */
class FaucetEngine(
    private val app: android.content.Context,
    private val settings: AppSettings,
    private val store: JsonStore,
    private val walletManager: WalletManager,
    private val network: FlopNetwork,
    private val faucetClient: FaucetClient,
    private val scope: CoroutineScope,
    /** IP-Guard opsional — di-inject FlopEngine (nullable untuk test lama). */
    val ipGuard: IpGuard? = null,
    /** v1.9: lease koordinasi network — di-inject FlopEngine (null=test lama). */
    private val lease: NetworkLease? = null,
    /** v1.10: koordinator proxy per-aktivitas (null = test lama, pool lama). */
    val coordinator: com.flop.airdrop.network.ProxyCoordinator? = null,
    /** v1.10: index wallet dalam daftar wallet lengkap — dipakai resolve
     *  WALLET_INDEX & preview. Di-set FlopEngine (id wallet = index stabil). */
    private val walletIndexOf: (com.flop.airdrop.data.Wallet) -> Int = { it.id - 1 },
) {
    enum class Status { IDLE, RUNNING, PAUSED, STOPPING, STOPPED }

    data class BatchSummary(
        val batch: Int,
        val ok: Int, val busy: Int, val cooldown: Int, val pending: Int,
        val net: Int, val fail: Int, val sign: Int,
        val seconds: Double,
        val wallets: Int,
    )

    /** Event untuk notifikasi (service mengubah menjadi system notification). */
    sealed class Event {
        data class WalletDone(val walletId: Int, val address: String, val outcome: String, val txHash: String?) : Event()
        data class BatchDone(val summary: BatchSummary) : Event()
        data class StatusChanged(val status: Status) : Event()
        data class Progress(val processed: Int, val total: Int, val cursor: Int, val cycle: Int) : Event()
        data class Critical(val message: String) : Event()
    }

    data class Progress(val processed: Int, val total: Int, val cursor: Int, val cycle: Int)

    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    private val eventsChannel = Channel<Event>(Channel.BUFFERED)
    val events: Channel<Event> get() = eventsChannel

    @Volatile private var pauseRequested = false
    @Volatile private var stopRequested = false
    @Volatile private var workerJob: Job? = null

    private val claimMutex = Mutex()
    private val lastClaimMs = AtomicLong(0)

    /**
     * Hook hasil klaim (v1.4 participant tracking): dipanggil di setiap titik
     * hasil klaim (worker OK / fail-exhausted, singleClaim OK / fail).
     * Null default — diisi FlopEngine saat wiring ParticipantEngine;
     * call-site memakai notifyClaimOutcome (guard runCatching) supaya
     * tracking tidak pernah mengganggu jalur klaim utama.
     */
    @Volatile var onClaimOutcome: (suspend (walletId: Int, address: String, ok: Boolean, body: String) -> Unit)? = null

    private suspend fun notifyClaimOutcome(walletId: Int, address: String, ok: Boolean, body: String) {
        val cb = onClaimOutcome ?: return
        try {
            cb(walletId, address, ok, body)
        } catch (_: Exception) {
        }
    }

    /**
     * v1.17.2: cek saldo live SATU wallet setelah klaim sukses lalu merge ke
     * balances.json (entry baru menimpa, wallet lain dipertahankan — pola
     * merge checkAllBalances). Gagal total → entry error ditulis juga supaya
     * UI menampilkan status jujur; jangan lempar exception ke jalur klaim.
     */
    private suspend fun refreshWalletBalanceAfterClaim(address: String) {
        try {
            val res = network.freeBalance(address)
            val raw = res.result?.let { network.decodeFreeBalance(it) }
            val entry = com.flop.airdrop.data.BalanceEntry(
                address,
                res.result,
                raw?.let { network.formatUnits(it) },
                // cek gagal → error informatif, bukan null senyap
                if (raw == null) (res.error ?: "cek saldo pasca-klaim gagal") else null,
            )
            store.saveBalances(store.loadBalances() + (address to entry))
            if (raw != null) {
                LogHub.ok("saldo ${short(address)} = ${entry.flop} FLOP (pasca-klaim)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best-effort: gagal cek tidak boleh mengganggu jalur klaim
            LogHub.net("cek saldo pasca-klaim ${short(address)} gagal: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Proxy pool round-robin LEGACY (pre-v1.10) — masih dipakai sebagai
     * fallback bila ProxyCoordinator tidak di-inject (unit test lama).
     * v1.10: jalur utama = coordinator.resolve(FAUCET/REFILL, walletIdx).
     */
    inner class ProxyPool(lines: List<String>) {
        private val proxies = ProxyParser.parseFile(lines)
        private val bad = java.util.Collections.synchronizedSet(HashSet<String>())
        private val idx = AtomicInteger(0)

        val size: Int get() = proxies.count { it.raw !in bad }
        val isEmpty: Boolean get() = proxies.isEmpty()

        fun next(): ProxySpec? {
            if (proxies.isEmpty()) return null
            var tries = 0
            while (tries < proxies.size) {
                val p = proxies[Math.floorMod(idx.getAndIncrement(), proxies.size)]
                if (p.raw !in bad) return p
                tries++
            }
            return null
        }

        fun markBad(p: ProxySpec?) {
            if (p != null) bad.add(p.raw)
        }
    }

    @Volatile private var proxyPool: ProxyPool? = null

    /**
     * v1.10: resolusi proxy untuk FAUCET/REFILL lewat coordinator.
     * Null-safe (test lama tanpa coordinator) → fallback pool lama.
     * Memakai walletIdx: index wallet dalam daftar wallet LENGKAP
     * (bukan index batch) supaya WALLET_INDEX stabil antar-restart.
     */
    private suspend fun resolveProxy(
        activity: com.flop.airdrop.network.ProxyActivity,
        walletIdx: Int,
        legacyPool: Boolean,
    ): ProxySpec? {
        val coord = coordinator ?: return if (legacyPool) {
            if (settings.snapshot().useProxy) proxyPool?.next() else null
        } else null
        return try {
            coord.specOrNull(activity, walletIdx)
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            // proxy aktif tapi tak tersedia: gagal jujur, TIDAK direct diam-diam.
            throw e
        }
    }

    /**
     * v1.14.2 (crash fix): hasil resolve proxy untuk jalur KLAIM. Beda dengan
     * [resolveProxy] (yang melempar ProxyUnavailableException): di sini
     * Unavailable diubah gagal jujur per-wallet (unavailable=true + log),
     * supaya exception tidak menjalar sampai scope.launch UI dan mematikan
     * app saat tombol "Request Faucet"/"Refill" ditekan dengan toggle proxy
     * aktif tapi list proxy kosong (default useProxy=true).
     * Direct (proxy OFF) tetap spec=null, unavailable=false.
     */
    private class ClaimProxy(val spec: ProxySpec?, val unavailable: Boolean)

    private suspend fun resolveProxyForClaim(
        activity: com.flop.airdrop.network.ProxyActivity,
        walletIdx: Int,
        w: Wallet,
    ): ClaimProxy {
        val coord = coordinator
            ?: return ClaimProxy(
                if (settings.snapshot().useProxy) proxyPool?.next() else null, false)
        return try {
            ClaimProxy(coord.specOrNull(activity, walletIdx), false)
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            LogHub.fail("#${w.id} ${short(w.address)} klaim dibatalkan — ${e.message}")
            ClaimProxy(null, true)
        }
    }

    /** Laporkan kegagalan proxy ke router (blacklist TTL per aktivitas). */
    private fun reportProxyFailure(activity: com.flop.airdrop.network.ProxyActivity, p: ProxySpec?) {
        val coord = coordinator ?: return
        if (p != null) coord.router.markFailed(activity, p)
        if (coord != null) coord.reload(activity) // refresh cache list
    }

    fun reloadProxies() {
        proxyPool = ProxyPool(store.loadProxyLines())
        LogHub.info("proxy dimuat: ${proxyPool?.size ?: 0} hidup")
    }

    val activeProxyCount: Int get() = proxyPool?.size ?: 0

    // ================= Control =================

    fun start() {
        // v1.5.1: PAUSED tidak lagi memblokir start — resume() dari status
        // PAUSED melanjutkan dari checkpoint (workerJob lama sudah mati).
        if (_status.value == Status.RUNNING || _status.value == Status.STOPPING) return
        if (workerJob?.isActive == true) return
        // v1.11.1 (audit 02 P2): assignment workerJob SEBELUM launch body jalan —
        // dua start() beruntun (double-tap) sama-sama lolos cek isActive job LAMA
        // (inactive) dan melahirkan DUA runLoop. Dengan assignment di sini (bukan
        // di dalam startSuspend), start() kedua melihat job BARU aktif → return.
        workerJob = scope.launch { startSuspend() }
    }

    private suspend fun startSuspend() {
        val cfg = settings.snapshot()
        val rs = store.loadRunState()
        var wallets = AccountMode.select(cfg, store)
        // v1.5.1: tanpa wallet eligible pun worker TETAP hidup — loop akan
        // menunggu pilihan user (checkbox "Pilih Sendiri") dan mulai bekerja
        // begitu ada wallet; Critical hanya sebagai info, bukan mati diam-diam.
        if (rs.status == "completed") {
            rs.status = "stopped"; rs.cursor = 0; rs.processed = 0
        }
        if (wallets.isNotEmpty() && rs.cursor >= wallets.size) rs.cursor = 0
        if (wallets.isEmpty()) {
            LogHub.busy("worker START: belum ada wallet eligible (mode=${cfg.accountMode}) — menunggu pilihan wallet, cek ulang tiap 30s")
            eventsChannel.trySend(Event.Critical("Belum ada wallet eligible (mode ${cfg.accountMode}) — worker siaga & mengikuti pilihan wallet Anda."))
        }
        rs.total = wallets.size
        rs.startedAt = Instant.now().toString()
        rs.status = "running"
        rs.interrupted = false
        persist(rs)

        reloadProxies()
        pauseRequested = false
        stopRequested = false
        _status.value = Status.RUNNING
        eventsChannel.trySend(Event.StatusChanged(Status.RUNNING))
        LogHub.info("worker START: cursor=${rs.cursor} total=${wallets.size} concurrency=${cfg.concurrency} proxy=${proxyPool?.size ?: 0} loop=${cfg.loop}")

        // v1.11.1: tanpa launch kedua — startSuspend berjalan DI DALAM workerJob
        // yang sudah di-assign start() (race double-start ditutup).
        runLoop(cfg, rs, wallets)
    }

    fun pause() {
        if (_status.value != Status.RUNNING) return
        pauseRequested = true
        LogHub.info("pause diminta (efektif setelah wallet saat ini selesai)")
    }

    fun resume() {
        if (_status.value != Status.PAUSED) return
        start()
    }

    fun stop() {
        if (_status.value != Status.RUNNING && _status.value != Status.PAUSED) return
        stopRequested = true
        _status.value = Status.STOPPING
        workerJob?.cancel()
        LogHub.info("stop diminta — checkpoint tersimpan")
    }

    /**
     * v1.11.1 (audit 02 P1): reset ditolak saat worker hidup — run_state.json
     * adalah checkpoint worker; menimpanya saat worker berjalan membuat
     * persist berikutnya menulis ulang state lama (window crash = kemajuan
     * hilang). Simpan juga kini di scope engine (bukan runBlocking di thread
     * UI — resetState dipanggil dari click Compose Main).
     */
    fun resetState() {
        if (_status.value == Status.RUNNING || _status.value == Status.STOPPING) {
            LogHub.warn("reset run_state ditolak — worker sedang berjalan (stop dulu)")
            return
        }
        val rs = RunState()
        scope.launch {
            store.saveRunState(rs)
            _progress.value = null
            LogHub.info("run_state di-reset ke cursor 0")
        }
    }

    private fun persist(rs: RunState) {
        rs.updatedAt = Instant.now().toString()
        // v1.14.2 (worker-error fix): IO disk gagal (storage penuh / fs aneh)
        // tidak boleh meledak jadi "worker error (percobaan ke-N)" berulang —
        // checkpoint terbaik-effort; runState di-memori tetap dipakai.
        try {
            kotlinx.coroutines.runBlocking { store.saveRunState(rs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.warn("run_state persist gagal: ${e.message}")
        }
    }

    // ================= Worker =================

    private suspend fun runLoop(cfg: AppSettings.Snapshot, rsInitial: RunState, walletsInitial: List<Wallet>) {
        val rs = rsInitial
        var wallets = walletsInitial
        var consecutiveCrashes = 0
        // true bila worker baru bangun dari siaga "menunggu wallet" — siklus
        // berikutnya langsung dikerjakan tanpa menunggu interval loop.
        var wokeFromAwait = wallets.isEmpty()
        try {
            while (!stopRequested && !pauseRequested) {
                try {
                    runSweep(cfg, rs, wallets)
                    consecutiveCrashes = 0 // sweep selesai sehat — reset backoff
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // v1.5.1: error tak terduga TIDAK lagi mematikan worker —
                    // catat, tunggu backoff naik, lalu lanjut sweep berikutnya.
                    consecutiveCrashes++
                    val backoffMs = minOf(15_000L * (1L shl minOf(consecutiveCrashes - 1, 4)), 240_000L)
                    LogHub.fail("worker error (percobaan ke-$consecutiveCrashes): ${e.message} — lanjut dalam ${backoffMs / 1000}s")
                    eventsChannel.trySend(Event.Critical("Worker error: ${e.message} — otomatis dilanjutkan dalam ${backoffMs / 1000}s"))
                    waitWithControl(backoffMs)
                    if (stopRequested || pauseRequested) break
                }
                if (stopRequested || pauseRequested) break

                // v1.5.1: BACA ULANG setting di batas siklus — pilihan wallet
                // user (checkbox "Pilih Sendiri" / manual / automatic) yang
                // diubah saat worker jalan langsung dipakai siklus berikutnya.
                val cfgNow = runCatching { settings.snapshot() }.getOrDefault(cfg)

                // v1.5.1: sebelum istirahat/berhenti, AMBIL ULANG daftar
                // wallet sesuai mode akun — worker yang menghabiskan daftar
                // lama tidak mati diam-diam dan mengikuti pilihan terbaru.
                if (rs.cursor >= wallets.size) {
                    val fresh = runCatching { AccountMode.select(cfgNow, store) }.getOrDefault(emptyList())
                    if (fresh.isNotEmpty()) {
                        val startNow = wokeFromAwait || fresh.map { it.address } != wallets.map { it.address }
                        wallets = fresh
                        rs.total = wallets.size
                        rs.cursor = 0
                        rs.processed = 0
                        rs.cycle += 1
                        rs.status = "running"
                        persist(rs)
                        _progress.value = Progress(rs.processed, rs.total, rs.cursor, rs.cycle)
                        eventsChannel.trySend(Event.Progress(rs.processed, rs.total, rs.cursor, rs.cycle))
                        LogHub.info("worker: siklus ${rs.cycle} — ${wallets.size} wallet eligible (mode=${cfgNow.accountMode})")
                        wokeFromAwait = false
                        if (startNow) continue // wallet baru siap — kerjakan langsung
                    } else if (!cfgNow.loop) {
                        break // mode sekali-jalan tanpa loop: selesai wajar
                    } else {
                        // tidak ada wallet eligible sama sekali: TETAP HIDUP,
                        // cek ulang tiap 30s sampai user memilih wallet.
                        wokeFromAwait = true
                        rs.total = 0
                        rs.processed = 0
                        persist(rs)
                        _progress.value = Progress(0, 0, rs.cursor, rs.cycle)
                        eventsChannel.trySend(Event.Progress(0, 0, rs.cursor, rs.cycle))
                        LogHub.busy("worker: belum ada wallet eligible (mode=${cfgNow.accountMode}) — cek ulang dalam 30s")
                        waitWithControl(30_000L)
                        continue
                    }
                }
                if (!cfgNow.loop) break
                LogHub.info("loop: tunggu ${cfgNow.loopIntervalSec}s sebelum putaran berikutnya")
                waitWithControl(cfgNow.loopIntervalSec * 1000L)
            }
        } catch (e: CancellationException) {
            LogHub.warn("worker dibatalkan (checkpoint aman)")
        } finally {
            withContext(NonCancellable) {
                val finalStatus = when {
                    stopRequested -> "stopped"
                    pauseRequested -> "paused"
                    else -> "completed"
                }
                rs.status = finalStatus
                persist(rs)
                _status.value = if (pauseRequested) Status.PAUSED else Status.STOPPED
                eventsChannel.trySend(
                    Event.StatusChanged(if (pauseRequested) Status.PAUSED else Status.STOPPED)
                )
                LogHub.summary("worker selesai: status=$finalStatus processed=${rs.processed}/${rs.total}")
            }
        }
    }

    private suspend fun runSweep(cfg: AppSettings.Snapshot, rs: RunState, wallets: List<Wallet>) {
        val states = store.loadClaimStates()
        var processedSinceSave = 0
        val round = AtomicInteger(0)

        while (rs.cursor < wallets.size && !stopRequested && !pauseRequested) {
            val from = rs.cursor
            val to = minOf(from + cfg.batchSize, wallets.size)
            val window = wallets.subList(from, to)
            val batchNo = round.incrementAndGet()
            val t0 = System.nanoTime()
            val counters = BatchCounters()

            val queue = Channel<Int>(Channel.UNLIMITED)
            window.forEachIndexed { i, _ -> queue.trySend(i) }
            queue.close()

            coroutineScope {
                val workers = List(cfg.concurrency) {
                    launch {
                        for (i in queue) {
                            if (stopRequested || pauseRequested) break
                            val w = window[i]
                            try {
                                processWallet(w, cfg, states, counters)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                counters.net.incrementAndGet()
                                LogHub.fail("#${w.id} ${short(w.address)} error=${e.message}")
                            }
                            rs.cursor = rs.cursor + 1
                            rs.processed = rs.processed + 1
                            rs.lastAddress = w.address
                            persist(rs)
                            _progress.value = Progress(rs.processed, rs.total, rs.cursor, rs.cycle)
                            eventsChannel.trySend(Event.Progress(rs.processed, rs.total, rs.cursor, rs.cycle))
                            processedSinceSave++
                            if (cfg.walletSaveEvery > 0 && processedSinceSave >= cfg.walletSaveEvery) {
                                processedSinceSave = 0
                                store.saveWallets(wallets)
                            }
                        }
                    }
                }
                workers.forEach { it.join() }
            }

            val secs = (System.nanoTime() - t0) / 1e9
            val summary = BatchSummary(
                batchNo, counters.ok.get(), counters.busy.get(), counters.cooldown.get(),
                counters.pending.get(), counters.net.get(), counters.fail.get(), counters.sign.get(),
                secs, window.size,
            )
            LogHub.summary(
                "batch $batchNo: ok=${summary.ok} pending=${summary.pending} busy=${summary.busy} " +
                    "cooldown=${summary.cooldown} net=${summary.net} fail=${summary.fail} sign=${summary.sign} " +
                    "(%.1fs, ${summary.wallets} wallet)".format(secs)
            )
            eventsChannel.trySend(Event.BatchDone(summary))
            store.saveWallets(wallets)
            store.saveClaimStates(states)
            rs.batch = batchNo
            persist(rs)
        }
        // v1.5.1: naiknya cycle + reset cursor kini ditangani runLoop (yang
        // juga me-refetch daftar wallet terpilih) — tidak lagi di sini.
    }

    private class BatchCounters {
        val ok = AtomicInteger(); val busy = AtomicInteger(); val cooldown = AtomicInteger()
        val pending = AtomicInteger(); val net = AtomicInteger(); val fail = AtomicInteger()
        val sign = AtomicInteger()
    }

    /** Satu wallet: rounds klaim + attempt retry (port processWallet). */
    private suspend fun processWallet(
        w: Wallet,
        cfg: AppSettings.Snapshot,
        states: MutableMap<String, WalletClaimState>,
        counters: BatchCounters,
    ) {
        try {
            processWalletInner(w, cfg, states, counters)
        } finally {
            // IP-Guard: lepas reservasi IP wallet ini setelah tugas selesai,
            // sehingga rotasi/wallet lain bisa memakai IP selanjutnya.
            ipGuard?.release(w.address, "faucet")
        }
    }

    private suspend fun processWalletInner(
        w: Wallet,
        cfg: AppSettings.Snapshot,
        states: MutableMap<String, WalletClaimState>,
        counters: BatchCounters,
    ) {
        // IP-Guard (1 IP = 1 wallet): bila IP eksternal saat ini sedang
        // dipakai wallet lain → SKIP wallet ini dengan peringatan (permintaan
        // user: "jangan dikerjakan untuk wallet B"). Rotasi pesawat yang
        // melepas IP dipicu terpisah oleh AirplaneModeRotator (Autorun).
        if (ipGuard != null) {
            val allowed = ipGuard.acquire(w.address, "faucet")
            if (!allowed) {
                LogHub.warn("#${w.id} ${short(w.address)} SKIP faucet — ${ipGuard.state.value.lastBlockedReason ?: "IP dipakai wallet lain"}")
                w.faucetStatus = "ip_blocked"
                w.faucetReason = "ip_guard: IP dipakai wallet lain"
                counters.fail.incrementAndGet()
                try {
                    ipGuard.onBlocked?.invoke(w.address, ipGuard.state.value.lastBlockedReason)
                } catch (_: Exception) {}
                return
            }
        }
        val st = states.getOrPut(w.address) { WalletClaimState() }
        // v1.11.1 (audit 02 P2): wallet yang sudah sukses klaim HARI INI tidak
        // diklaim ulang oleh worker (klaim faucet idempotent harian — request
        // berlebih hanya memakai proxy + antrean server). Mirror AutorunEngine
        // faucetClaimedToday.
        if (st.success && st.lastAt != null && st.lastAt!!.startsWith(todayIso())) {
            LogHub.info("#${w.id} ${short(w.address)} sudah sukses klaim hari ini — skip")
            return
        }
        // v1.10: proxy FAUCET via coordinator (mode wallet_index/sequential,
        // toggle per-aktivitas). Fallback pool lama bila coordinator null.
        // v1.14.2: Unavailable → gagal jujur wallet ini (worker tetap hidup),
        // bukan exception yang meledak di loop worker per wallet.
        val initial = resolveProxyForClaim(ProxyActivityFAUCET, walletIndexOf(w), w)
        if (initial.unavailable) {
            counters.fail.incrementAndGet()
            return
        }
        var proxy = initial.spec
        var rounds = 0
        var attemptsTotal = 0
        val maxRounds = if (cfg.faucetMaxRounds <= 0) 1 else cfg.faucetMaxRounds
        val maxAttempts = if (cfg.maxRetryAttempts <= 0) 10 else cfg.maxRetryAttempts

        while (rounds < maxRounds) {
            if (stopRequested || pauseRequested) break
            rounds++
            st.requests = rounds
            var attempt = 0

            while (true) {
                attempt++
                attemptsTotal++
                if (cfg.requestDelaySec > 0) {
                    claimMutex.withLock {
                        val since = System.currentTimeMillis() - lastClaimMs.get()
                        val minMs = (cfg.requestDelaySec * 1000).toLong()
                        if (since < minMs) delay(minMs - since)
                        lastClaimMs.set(System.currentTimeMillis())
                    }
                }

                val nonce = faucetClient.canonicalNonce(System.currentTimeMillis())
                val chainInfo = network.faucetChain(cfg.faucetUrl, cfg.faucetCacheSec.toLong(), proxy = proxy)
                val genesis = chainInfo?.get("genesisHash")?.toString()?.trim('"') ?: cfg.genesisHash
                // v1.17.1 (paritas SDK faucet.js 0.17.1): faucet dengan
                // asyncClaims=true menerima body "async":true → 202 + receipt.
                val asyncClaims = chainInfo?.get("asyncClaims")?.toString()?.trim('"') == "true"
                val sig = try {
                    faucetClient.signClaimPayload(walletManager.pairOf(w), genesis, w.address, nonce)
                } catch (e: Exception) {
                    LogHub.fail("#${w.id} ${short(w.address)} sign error=${e.message}")
                    counters.sign.incrementAndGet()
                    return
                }

                val result = faucetClient.claim(w.address, nonce, sig, w.userAgent, proxy, cfg.requestTimeoutSec.toLong(), asyncClaims)
                val outcome = faucetClient.classifyOutcome(result)
                logAttempt(w, result, outcome, attempt)

                when (outcome) {
                    "OK" -> {
                        counters.ok.incrementAndGet()
                        st.success = true; st.failed = false; st.pending = false
                        st.txHash = result.txHash; st.http = 200; st.reason = null
                        st.attempts = attemptsTotal; st.lastAt = Instant.now().toString()
                        w.faucetStatus = "success"; w.faucetTxHash = result.txHash
                        w.faucetHttp = 200; w.faucetReason = null
                        w.faucetAttempts = attemptsTotal; w.faucetRequests = rounds
                        w.faucetLastAt = st.lastAt
                        eventsChannel.trySend(Event.WalletDone(w.id, w.address, "OK", result.txHash))
                        notifyClaimOutcome(w.id, w.address, ok = true, body = result.body)
                        // v1.17.2 FIX: sama seperti singleClaim — saldo wallet ini
                        // langsung di-merge ke balances.json setelah klaim OK agar
                        // UI (poller mtime FlopEngine) segera menampilkan hasil
                        // klaim, bukan menunggu checkAllBalances siklus berikut.
                        refreshWalletBalanceAfterClaim(w.address)
                        return
                    }
                    "BUSY", "COOLDOWN", "PENDING", "RETRY", "NET" -> {
                        when (outcome) {
                            "BUSY" -> counters.busy.incrementAndGet()
                            "COOLDOWN" -> counters.cooldown.incrementAndGet()
                            "PENDING" -> counters.pending.incrementAndGet()
                            else -> counters.net.incrementAndGet()
                        }
                        if (outcome == "NET") {
                            reportProxyFailure(ProxyActivityFAUCET, proxy)
                            if (coordinator == null) proxyPool?.markBad(proxy)
                            // v1.11.1 (audit 02 P1): re-resolve proxy HANYA setelah
                            // kegagalan NET (proxy dicurigai). BUSY/COOLDOWN/PENDING
                            // adalah penolakan server, bukan kesalahan proxy —
                            // memutar proxy tidak membantu tapi menghabiskan cursor
                            // SEQUENTIAL dan membuat pola egress mudah dideteksi.
                            // v1.14.2: re-resolve aman — Unavailable mengembalikan
                            // null + log (klaim attempt berikut direct jujur TIDAK
                            // terjadi: null di sini hanya dari proxy OFF).
                            proxy = resolveProxyForClaim(ProxyActivityFAUCET, walletIndexOf(w), w).spec
                        }
                        // v1.7.1: delay retry generik kini memakai auto_retry_delay_sec
                        // (kunci v1.3.0 yang sebelumnya tidak pernah dibaca engine);
                        // retry_backoff_sec tetap berlaku utk backoff eksponensial NET.
                        val retrySec = result.retryAfterSec?.coerceAtMost(90L)
                            ?: when (outcome) {
                                "BUSY" -> 5L; "COOLDOWN" -> 60L; "PENDING" -> 60L
                                "NET" -> (cfg.retryBackoffSec.toLong().coerceAtLeast(1L)) * attempt
                                else -> cfg.autoRetryDelaySec.toLong().coerceAtLeast(1L)
                            }
                        if (!cfg.autoRetryUntilSuccess || attempt >= maxAttempts) {
                            st.pending = true; st.http = result.httpCode; st.reason = result.refusal
                            st.attempts = attemptsTotal; st.lastAt = Instant.now().toString()
                            w.faucetStatus = "pending"; w.faucetHttp = result.httpCode
                            w.faucetReason = result.refusal; w.faucetAttempts = attemptsTotal
                            w.faucetRequests = rounds
                            return
                        }
                        waitWithControl(retrySec * 1000)
                        // v1.17.1 (paritas SDK faucet.js 202-loop): klaim 202 dengan
                        // receipt — JANGAN kirim klaim baru (nonce baru = klaim ganda);
                        // poll {CLAIM_PATH}/status dengan Bearer receipt sampai final.
                        if (outcome == "PENDING" && result.httpCode == 202 && result.receipt != null) {
                            var receipt = result.receipt!!
                            var polls = 0
                            while (polls < 10 && !stopRequested && !pauseRequested) {
                                polls++
                                val poll = faucetClient.pollAsyncClaim(receipt, w.userAgent, proxy, cfg.requestTimeoutSec.toLong())
                                    ?: break
                                val pollOutcome = faucetClient.classifyOutcome(poll)
                                logAttempt(w, poll, pollOutcome, attempt + polls)
                                if (pollOutcome == "OK") {
                                    counters.ok.incrementAndGet()
                                    st.success = true; st.failed = false; st.pending = false
                                    st.txHash = poll.txHash; st.http = 200; st.reason = null
                                    st.attempts = attemptsTotal + polls; st.lastAt = Instant.now().toString()
                                    w.faucetStatus = "success"; w.faucetTxHash = poll.txHash
                                    w.faucetHttp = 200; w.faucetReason = null
                                    w.faucetLastAt = st.lastAt
                                    eventsChannel.trySend(Event.WalletDone(w.id, w.address, "OK", poll.txHash))
                                    notifyClaimOutcome(w.id, w.address, ok = true, body = poll.body)
                                    // v1.17.2: klaim async final-OK juga merge saldo langsung
                                    refreshWalletBalanceAfterClaim(w.address)
                                    return
                                }
                                if (poll.httpCode == 202 || (poll.httpCode == 503 && poll.reason == "faucet_busy")) {
                                    // masih pending — tunggu sesuai retryAfter (default 3s, cap 30s)
                                    waitWithControl((poll.retryAfterSec ?: 3L).coerceAtMost(30L) * 1000)
                                    continue
                                }
                                // gagal final di status route — keluar loop, round retry normal
                                break
                            }
                        }
                    }
                    "SIGN" -> {
                        counters.sign.incrementAndGet()
                        // v1.12.1 (audit 03 P0): refresh genesis harus ikut egress
                        // proxy FAUCET wallet ini — tanpa param proxy request GET
                        // /chain keluar DIRECT dari IP perangkat padahal toggle
                        // proxy FAUCET aktif (IP asli bocor + hasil menimpa cache
                        // global sehingga klaim proxy berikutnya memakai genesis
                        // hasil fetch direct).
                        network.faucetChain(cfg.faucetUrl, 0, force = true, proxy = proxy)
                        st.lastSignatureError = result.body.take(500)
                        if (attempt >= maxAttempts) {
                            st.failed = true; st.http = 401; st.reason = "signature_invalid"
                            st.attempts = attemptsTotal
                            w.faucetStatus = "failed"; w.faucetHttp = 401
                            w.faucetReason = "signature_invalid"; w.faucetAttempts = attemptsTotal
                            return
                        }
                        waitWithControl(2000)
                    }
                    "SPEND_REQUIRED" -> {
                        // Aturan live testnet: refill butuh spend compute-channel
                        // miner yang difinalisasi (>= 0.425 FLOP), transfer biasa
                        // tidak dihitung — edukasi user, jangan retry buta.
                        st.failed = true; st.http = 403; st.reason = "agent_spend_missing"
                        st.attempts = attemptsTotal; st.lastAt = Instant.now().toString()
                        w.faucetStatus = "spend_required"; w.faucetHttp = 403
                        w.faucetReason = "agent_spend_missing"; w.faucetAttempts = attemptsTotal
                        w.faucetRequests = rounds
                        LogHub.busy("#${w.id} ${short(w.address)} spend_required — jalankan sesi agent/belanja di miner dulu (compute-channel), lalu refill")
                        return
                    }
                    "DAILY_CAP" -> {
                        st.http = 402; st.reason = "agent_daily_cap"
                        st.lastAt = Instant.now().toString()
                        w.faucetStatus = "daily_cap"; w.faucetHttp = 402
                        w.faucetReason = "agent_daily_cap"
                        LogHub.busy("#${w.id} ${short(w.address)} daily_cap")
                        return
                    }
                    else -> {
                        counters.fail.incrementAndGet()
                        st.failed = true; st.http = result.httpCode; st.reason = result.refusal ?: "fail"
                        st.attempts = attemptsTotal; st.lastAt = Instant.now().toString()
                        w.faucetStatus = "failed"; w.faucetHttp = result.httpCode
                        w.faucetReason = result.refusal; w.faucetAttempts = attemptsTotal
                        w.faucetRequests = rounds
                        notifyClaimOutcome(w.id, w.address, ok = false, body = result.body)
                        return
                    }
                }
            }
        }
    }

    private fun logAttempt(w: Wallet, r: FaucetClient.ClaimResult, outcome: String, attempt: Int) {
        val msg = buildString {
            append("#${w.id} ${short(w.address)} status=${r.httpCode}")
            r.refusal?.let { append(" refusal=$it") }
            r.reason?.let { append(" reason=${it.take(80)}") }
            r.retryAfterSec?.let { append(" retry=${it}s") }
            r.txHash?.let { append(" tx=${short(it)}") }
            append(" attempt=$attempt outcome=$outcome")
        }
        when (outcome) {
            "OK" -> LogHub.ok(msg)
            "FAIL", "SIGN" -> LogHub.fail(msg)
            "NET" -> LogHub.net(msg)
            "BUSY", "RETRY", "COOLDOWN", "PENDING" -> LogHub.busy(msg)
            else -> LogHub.info(msg)
        }
    }

    /** Sleep interruptible (port waitWithControl) — v1.5.1: juga responsive pause. */
    private suspend fun waitWithControl(ms: Long) {
        var remaining = ms
        while (remaining > 0 && !stopRequested && !pauseRequested) {
            val step = minOf(200L, remaining)
            delay(step)
            remaining -= step
        }
    }

    fun short(a: String): String = if (a.length > 12) "${a.take(6)}…${a.takeLast(4)}" else a

    /** Tanggal lokal ISO (yyyy-MM-dd) — dipakai skip klaim hari-yang-sama. */
    private fun todayIso(): String = java.time.LocalDate.now().toString()

    /**
     * Satu klaim faucet langsung untuk satu wallet (refill / starter) —
     * port claimAgentFaucet: attempt + retry transient singkat.
     * [shouldStop] (v1.5): poll kooperatif — return false di titik aman
     * (sebelum attempt baru / saat menunggu retry) bila user minta stop.
     */
    suspend fun singleClaim(
        w: Wallet,
        maxAttempts: Int = 3,
        shouldStop: (() -> Boolean)? = null,
        /** v1.10: true = jalur REFILL (starter/refill manual) — resolve proxy
         *  aktivitas REFILL; false = faucet manual/autorun (aktivitas FAUCET). */
        refill: Boolean = false,
        /** v1.11: true = LEWATI IpGuard.acquire internal (pemanggil mengelola
         *  guard sendiri — acquire/release manual, atau bypass penuh saat
         *  klaim paralel via proxy karena egress tiap wallet berbeda).
         *  Default false = perilaku lama (guard internal). */
        guardBypass: Boolean = false,
    ): Boolean {
        if (shouldStop?.invoke() == true) {
            LogHub.info("#${w.id} ${short(w.address)} klaim dibatalkan sebelum mulai (stop)")
            return false
        }
        val cfg = settings.snapshot()
        // IP-Guard untuk klaim tunggal (manual/autorun): gate "guard aktif?"
        // (ipGuardEnabled + airplaneOnlyForGuard) dihitung DI DALAM IpGuard.
        // acquire → IP dipakai wallet lain → peringatan + skip (rotasi
        // pesawat ditangani pemanggil/Autorun).
        // v1.11: guardBypass=true → orchestrator yang mengelola guard
        // (serial: acquire/release manual; paralel proxy: bypass penuh).
        if (ipGuard != null && !guardBypass) {
            val allowed = ipGuard.acquire(w.address, "faucet")
            if (!allowed) {
                LogHub.warn("#${w.id} ${short(w.address)} klaim diblokir IP-Guard — ${ipGuard.state.value.lastBlockedReason ?: "IP dipakai wallet lain"}")
                return false
            }
        }
        // v1.10: singleClaim dipakai faucet manual + REFILL (starter/autorun).
        // Refill path dikenali lewat param [refill]: resolve REFILL kalau true.
        // v1.14.2: ProxyUnavailable (toggle proxy aktif + list kosong/semua
        // terblokir) → gagal jujur wallet ini (false), bukan exception yang
        // menjalar ke scope.launch UI dan mematikan app.
        val act0 = if (refill) ProxyActivityREFILL else ProxyActivityFAUCET
        val initial = resolveProxyForClaim(act0, walletIndexOf(w), w)
        if (initial.unavailable) return false
        var proxy = initial.spec
        var attempt = 0
        while (attempt < maxAttempts) {
            if (shouldStop?.invoke() == true) {
                LogHub.info("#${w.id} ${short(w.address)} klaim dihentikan user (attempt $attempt/$maxAttempts)")
                return false
            }
            attempt++
            val act = if (refill) ProxyActivityREFILL else ProxyActivityFAUCET
            // v1.9: bagian atom klaim (genesis fetch + sign + POST) dibungkus
            // lease — rotasi pesawat menunggu attempt ini selesai; wait
            // BUSY/retry di luar lease supaya tidak menahan rotasi lama.
            val atom = lease.withNetworkOrDirect("faucet-claim#${w.id}") {
                val nonce = faucetClient.canonicalNonce(System.currentTimeMillis())
                val genesis = network.faucetChain(cfg.faucetUrl, cfg.faucetCacheSec.toLong(), proxy = proxy)
                    ?.get("genesisHash")?.toString()?.trim('"') ?: cfg.genesisHash
                val sig = try {
                    faucetClient.signClaimPayload(walletManager.pairOf(w), genesis, w.address, nonce)
                } catch (e: Exception) {
                    LogHub.fail("#${w.id} ${short(w.address)} sign error=${e.message}")
                    null
                } ?: return@withNetworkOrDirect null
                val res = faucetClient.claim(w.address, nonce, sig, w.userAgent, proxy, cfg.requestTimeoutSec.toLong())
                faucetClient.classifyOutcome(res) to res
            } ?: return false
            val outcome = atom.first
            val result = atom.second
            when {
                outcome == "OK" -> {
                    LogHub.ok("#${w.id} ${short(w.address)} refill ok tx=${result.txHash?.let { short(it) }}")
                    w.faucetStatus = "success"; w.faucetTxHash = result.txHash
                    notifyClaimOutcome(w.id, w.address, ok = true, body = result.body)
                    // v1.17.2 FIX: klaim sukses kini LANGSUNG cek saldo live dan
                    // merge ke balances.json — sebelumnya satu-satunya penulis
                    // balances.json adalah checkAllBalances yang jalan SEBELUM
                    // fase faucet, sehingga hasil klaim baru terlihat siklus
                    // berikutnya (atau tidak pernah bila autorun off → "saldo
                    // tidak pernah terlihat"). Single wallet: RPC murah.
                    refreshWalletBalanceAfterClaim(w.address)
                    return true
                }
                outcome == "NET" -> {
                    if (coordinator == null) proxyPool?.markBad(proxy)
                    reportProxyFailure(act, proxy)
                    // v1.14.2: re-resolve aman (Unavailable → null + log, klaim
                    // berikutnya tetap digate proxy-OFF vs gagal di awal).
                    proxy = resolveProxyForClaim(act, walletIndexOf(w), w).spec
                    waitInterruptible(1000, shouldStop)
                }
                outcome in setOf("BUSY", "COOLDOWN", "PENDING", "RETRY") -> {
                    val waitSec = result.retryAfterSec?.coerceAtMost(60L) ?: 5L
                    LogHub.busy("#${w.id} ${short(w.address)} refusal=${result.refusal} retry ${waitSec}s")
                    waitInterruptible(waitSec * 1000, shouldStop)
                }
                else -> {
                    LogHub.fail("#${w.id} ${short(w.address)} $outcome ${result.refusal ?: ""}")
                    notifyClaimOutcome(w.id, w.address, ok = false, body = result.body)
                    return false
                }
            }
        }
        return false
    }

    /** Delay singkat yang bisa diinterupsi shouldStop (v1.5 — dipakai singleClaim). */
    private suspend fun waitInterruptible(ms: Long, shouldStop: (() -> Boolean)?) {
        var remaining = ms
        while (remaining > 0 && shouldStop?.invoke() != true) {
            val step = minOf(250L, remaining)
            delay(step)
            remaining -= step
        }
    }

    // ================= Cek saldo & voucher =================

    suspend fun checkAllBalances(
        onProgress: suspend (Int, Int) -> Unit,
        shouldStop: (() -> Boolean)? = null,
        // v1.14.3 (inkremental UI): dipanggil begitu SATU wallet selesai
        // (sukses maupun error) — dipakai "Cek Cepat" WalletsScreen untuk
        // memperbarui tampilan satu per satu. Null = perilaku lama.
        onEntry: (suspend (address: String, entry: com.flop.airdrop.data.BalanceEntry) -> Unit)? = null,
    ): Map<String, com.flop.airdrop.data.BalanceEntry> {
        val cfg = settings.snapshot()
        val wallets = AccountMode.select(cfg, store)
        val out = HashMap<String, com.flop.airdrop.data.BalanceEntry>()
        val mutex = Mutex()
        var done = 0
        // v1.14.3 (inkremental): counter wallet-selesai per WALLET (atomik —
        // beberapa wallet dalam batch berjalan paralel).
        val doneCount = AtomicInteger(0)
        for (batch in wallets.chunked(cfg.balanceBatchSize)) {
            if (shouldStop?.invoke() == true) {
                LogHub.info("cek saldo dihentikan (stop) pada ${done}/${wallets.size}")
                break
            }
            coroutineScope {
                val sem = Semaphore(cfg.balanceConcurrency.coerceAtMost(8))
                val jobs = batch.map { w ->
                    launch {
                        sem.withPermit {
                            var attempt = 0
                            var entry = com.flop.airdrop.data.BalanceEntry(w.address)
                            // v1.14.2 (crash fix): alamat wallet korup (checksum
                            // SS58 salah hasil import longgar) membuat
                            // systemAccountKey → Ss58Codec.decode melempar
                            // IllegalArgumentException; tanpa catch di sini
                            // exception menjalar ke tombol "Refresh Saldo" dan
                            // mematikan app. Catat sebagai error saldo wallet
                            // tersebut, lanjut wallet lain.
                            try {
                                while (attempt <= cfg.balanceRetryAttempts) {
                                    // v1.17: cek saldo dipanggil LANGSUNG tanpa lease —
                                    // withNetwork MENUNGGU saat rotasi pesawat memasang
                                    // hold, tombol "Cek Saldo" harus tetap responsif.
                                    val res = network.freeBalance(w.address)
                                    if (res.result != null) {
                                        val raw = network.decodeFreeBalance(res.result)
                                        entry = com.flop.airdrop.data.BalanceEntry(
                                            w.address, res.result,
                                            raw?.let { network.formatUnits(it) }
                                        )
                                        break
                                    } else {
                                        // v1.17.2: pesan error jelas saat result null —
                                        // "cek gagal: ..." bukan null kosong yang
                                        // menampilkan chip "—" tanpa penjelasan.
                                        val err = res.error
                                            ?: "cek gagal: RPC tidak mengembalikan data"
                                        entry = com.flop.airdrop.data.BalanceEntry(w.address, null, null, err)
                                        attempt++
                                        if (attempt <= cfg.balanceRetryAttempts) delay(500L * attempt)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                entry = com.flop.airdrop.data.BalanceEntry(
                                    w.address, null, null, e.message ?: e.javaClass.simpleName)
                            }
                            mutex.withLock {
                                out[w.address] = entry
                                // v1.14.3 (inkremental): onProgress kini dipanggil
                                // tiap satu wallet selesai (dulu per batch), lalu
                                // onEntry membawa hasil wallet tsb (sukses/error).
                                onProgress(doneCount.incrementAndGet(), wallets.size)
                                onEntry?.invoke(w.address, entry)
                            }
                        }
                    }
                }
                jobs.forEach { it.join() }
            }
            done += batch.size
            // v1.14.3: simpan PARTIAL per batch (hemat IO) — balances.json
            // tetap konsisten walau dihentikan tengah jalan; entry error pun
            // tersimpan. Ringkasan FlopEngine tidak disentuh di sini (bentrok
            // subagent lain) — UI membaca hasil langsung dari callback, dan
            // refresh summary digabung koordinator.
            // v1.17 (merge-persist): wallets = AccountMode.select(cfg, store)
            // SUBSET daftar wallet (mis. mode "aktif saja") — save penuh dengan
            // `out` menimpa balances.json dan MENGHAPUS entry wallet tak
            // terpilih. Merge: entri lama wallet lain dipertahankan, entri baru
            // menimpa entri lama alamat sama (hasil cek lebih segar).
            store.saveBalances(store.loadBalances() + out)
        }
        store.saveBalances(store.loadBalances() + out)
        val total = out.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        LogHub.summary("saldo: ${out.size} wallet, total %.4f FLOP".format(total))
        return out
    }

    suspend fun checkAllVouchers(
        onProgress: suspend (Int, Int) -> Unit,
        shouldStop: (() -> Boolean)? = null,
        // v1.14.3 (inkremental UI): hasil per wallet begitu selesai (null =
        // wallet tsb gagal semua retry). Null callback = perilaku lama.
        onEntry: (suspend (address: String, voucher: Double?) -> Unit)? = null,
    ): Map<String, Double> {
        val cfg = settings.snapshot()
        val wallets = AccountMode.select(cfg, store)
        // v1.11.1 (audit 03 P1): voucherConcurrency / voucherRetryAttempts kini
        // benar-benar dibaca engine (sebelumnya dead settings — cek voucher
        // serial tanpa retry). Paralel dibatasi Semaphore(voucherConcurrency),
        // tiap wallet diulang sampai voucherRetryAttempts.
        val results = java.util.Collections.synchronizedMap(LinkedHashMap<String, Double>())
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val sem = Semaphore(cfg.voucherConcurrency.coerceAtLeast(1))
        coroutineScope {
            for (w in wallets) {
                if (shouldStop?.invoke() == true) {
                    LogHub.info("cek voucher dihentikan (stop) pada ${done.get()}/${wallets.size}")
                    break
                }
                launch {
                    sem.withPermit {
                        var attempt = 0
                        val maxAttempts = cfg.voucherRetryAttempts.coerceAtLeast(1)
                        while (attempt < maxAttempts) {
                            if (shouldStop?.invoke() == true) return@withPermit
                            attempt++
                            // v1.17: cek voucher dipanggil LANGSUNG tanpa lease —
                            // withNetwork MENUNGGU saat rotasi pesawat memasang
                            // hold, tombol "Cek Voucher" harus tetap responsif.
                            val res = try {
                                network.fetchVoucherSummary(w.address)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                null
                            }
                            if (res != null && res.code == 200 && res.body.isNotEmpty()) {
                                try {
                                    val obj = kotlinx.serialization.json.Json.parseToJsonElement(res.body)
                                        as? kotlinx.serialization.json.JsonObject
                                    val summary = obj?.get("summary") as? kotlinx.serialization.json.JsonObject
                                    val v = summary?.get("agentVouchers")?.toString()?.trim('"')?.toDoubleOrNull()
                                        ?: summary?.get("freeFlop")?.toString()?.trim('"')?.toDoubleOrNull()
                                    if (v != null) {
                                        results[w.address] = v
                                        break
                                    }
                                } catch (e: Exception) { }
                            }
                            if (attempt < maxAttempts) delay(500L * attempt)
                        }
                        val n = done.incrementAndGet()
                        onProgress(n, wallets.size)
                        // v1.14.3 (inkremental): laporkan hasil wallet ini
                        // (value atau null) sebelum rate-limit delay.
                        onEntry?.invoke(w.address, results[w.address])
                        delay((cfg.voucherMinIntervalSec * 1000).toLong())
                    }
                }
            }
        }
        val total = results.values.sum()
        LogHub.summary("voucher: ${results.size} wallet, total %.4f FLOP".format(total))
        // v1.17 (persist): hasil cek voucher tidak pernah tersimpan — nilai
        // voucher hilang tiap restart app, StatCard/Dashboard selalu "—".
        // Merge-persist pola AgentEngine.voucherFlop: entry lama wallet lain
        // dipertahankan; field lama alamat sama dipreserve via .copy.
        try {
            val merged = store.loadVouchers().toMutableMap()
            val now = java.time.Instant.now().toString()
            for ((address, value) in results) {
                merged[address] = com.flop.airdrop.data.VoucherWalletEntry(
                    voucherFlop = value,
                    checkedAt = now,
                    lastGoodAt = now,
                ).let { fresh ->
                    merged[address]?.let { old ->
                        fresh.copy(
                            id = old.id,
                            lastError = old.lastError,
                            streams = old.streams,
                            head = old.head,
                        )
                    } ?: fresh
                }
            }
            store.saveVouchers(merged)
        } catch (_: Exception) {
            // best-effort persist — kegagalan disk/parse tidak boleh
            // mengubah hasil return pemanggil.
        }
        return results
    }
}
