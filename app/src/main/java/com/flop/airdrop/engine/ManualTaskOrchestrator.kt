package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyCoordinator
import com.flop.airdrop.network.ProxyUnavailableException
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * MANUAL TASK ORCHESTRATOR (v1.11) — engine 4 tombol "Task Manual" di tab
 * Worker (Request Faucet / Buy-Belanja / Recovery / Refill).
 *
 * Mengapa kelas baru (bukan memperbesar ManualOps): aturan eksekusi baru
 * (paralel via proxy / serial + rotasi IP pesawat / serial direct) adalah
 * orkestrasi LINTAS-operasi yang butuh state progress sendiri, sementara
 * ManualOps adalah facade 1-pintu per-operasi (mutex global + OpResult).
 * Gate-nya tetap SATU: semua task berjalan di bawah mutex [ManualOps]
 * (busyKind faucet|agent_session|recovery|refill) sehingga tidak balapan
 * dengan tombol manual lama maupun refresh saldo.
 *
 * Mode eksekusi ([executionMode], murni — diuji unit):
 *  - PROXY_PARALLEL  : proxy aktivitas aktif → klaim paralel (Semaphore
 *    agentConcurrency), IpGuard di-bypass (egress per wallet via
 *    WALLET_INDEX — guard "1 IP perangkat = 1 wallet" tidak relevan).
 *  - AIRPLANE_SERIAL : proxy mati + rotasi pesawat aktif → serial; rotasi
 *    PROAKTIF sebelum wallet ke-2 dst (mirror AutorunEngine.gatedClaim);
 *    IpGuard dikelola PEMANGGIL (acquire → claim(guardBypass) → release).
 *  - DIRECT_SERIAL   : proxy & pesawat mati → serial satu IP + peringatan
 *    eksplisit sekali di awal (jalur lama: guard internal singleClaim).
 *
 * Kebijakan penting (desain task-manual §2):
 *  - Proxy aktif tapi list kosong/terblokir (Unavailable) → GAGAL JUJUR
 *    seketika (pre-check sekali di awal), TIDAK direct diam-diam.
 *  - Rotasi gagal → wallet di-SKIPPED; 2 gagal berturut-turut → task
 *    dihentikan (sinyal sistemik) dengan pesan jelas.
 *  - Kuota rotasi/jam kurang → kerjakan sisaKuota+1 wallet lalu berhenti
 *    jujur (quotaExhausted=true) — TIDAK ada antre tidur; user tekan
 *    tombol lagi nanti (progres aman karena per-wallet).
 *  - Autorun berjalan → task ditolak ("hentikan autorun dulu"); sebaliknya
 *    AutorunEngine skip siklusnya bila manual busy (mutex ManualOps).
 *
 * Hasil akhir tetap dipublikasikan lewat [ManualOps.publishResult]
 * (OpResult) supaya area hasil UI + notifikasi service tidak berubah.
 */
class ManualTaskOrchestrator(
    private val settings: AppSettings,
    private val store: JsonStore,
    private val faucet: FaucetEngine,
    private val agent: AgentEngine,
    private val recovery: RecoveryEngine,
    private val manualOps: ManualOps,
    private val ipGuard: IpGuard?,
    private val airplane: AirplaneModeRotator?,
    private val coordinator: ProxyCoordinator?,
    /** v1.11: late-inject — FlopApp set setelah AutorunEngine dibangun
     *  (cek gate "autorun berjalan" di awal tiap task). */
    @Volatile var autorun: AutorunEngine? = null,
    /** Index wallet dalam daftar lengkap (stabil) — dipakai pre-check proxy. */
    val walletIndexOf: (Wallet) -> Int = { it.id - 1 },
) {

    enum class TaskKind { FAUCET, SPEND, AGENT_SESSION, RECOVERY, REFILL }

    enum class ExecMode { PROXY_PARALLEL, AIRPLANE_SERIAL, DIRECT_SERIAL }

    enum class WalletTaskStatus { PENDING, RUNNING, OK, FAIL, SKIPPED, STOPPED }

    /** Status satu wallet dalam task (untuk panel progres per-wallet UI). */
    data class WalletProgress(
        val walletId: Int,
        val address: String,
        val status: WalletTaskStatus,
        val message: String? = null,
        val txHash: String? = null,
    )

    /** Cermin AirplaneModeRotator.RotatorState (subset untuk UI rotasi). */
    data class RotationInfo(
        val phase: String,
        val waitingManual: Boolean = false,
        val instruction: String? = null,
        val error: String? = null,
        val ipBefore: String? = null,
        val ipAfter: String? = null,
    )

    /** Snapshot progres task — null = idle; publish tiap perubahan maknawi. */
    data class TaskProgress(
        val kind: TaskKind,
        val running: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val currentIndex: Int = 0,
        val currentAddress: String? = null,
        val statusLine: String = "",
        val mode: ExecMode? = null,
        val parallelCount: Int = 1,
        val rotation: RotationInfo? = null,
        val perWallet: List<WalletProgress> = emptyList(),
        val stopRequested: Boolean = false,
        val quotaExhausted: Boolean = false,
        val warning: String? = null,
    )

    /** Hasil akhir task (untuk caller programmatic / AI registry). */
    data class TaskResult(
        val kind: TaskKind,
        val mode: ExecMode,
        val okCount: Int,
        val total: Int,
        val stopped: Boolean = false,
        val quotaExhausted: Boolean = false,
        val message: String,
    )

    /** Konteks claim per wallet — mode + stop terpadu (shouldStop caller OR
     *  stopFlag orchestrator OR stopFlag ManualOps) + snapshot setting. */
    private inner class ClaimCtx(
        val cfg: AppSettings.Snapshot,
        val mode: ExecMode,
    ) {
        val stopAll: () -> Boolean = {
            stopFlag.get() || manualOps.isStopRequested()
        }
    }

    private val _progress = MutableStateFlow<TaskProgress?>(null)
    val progress: StateFlow<TaskProgress?> = _progress.asStateFlow()

    /** Stop kooperatif orchestrator (tombol Stop UI) — di-clear saat task baru mulai. */
    private val stopFlag = AtomicBoolean(false)

    /**
     * Minta stop task yang sedang berjalan — berhenti di titik aman berikutnya
     * (antar wallet / antar entri); hasil parsial tetap dipublikasikan.
     */
    fun requestStop() {
        stopFlag.set(true)
        LogHub.warn("task-manual: STOP diminta user — task berhenti di titik aman berikutnya")
    }

    // ================= Mode eksekusi =================

    /**
     * Aturan inti mode eksekusi (murni — diuji unit 8 kombinasi):
     * v1.17: pesawat aktif → AIRPLANE_SERIAL (DI ATAS proxy — rotasi IP
     * per wallet lebih andal daripada proxy paralel; keduanya aktif →
     * proxy paralel dilewati + warn sekali); else proxy aktivitas aktif →
     * PROXY_PARALLEL; else DIRECT_SERIAL.
     */
    fun executionMode(cfg: AppSettings.Snapshot, activity: ProxyActivity): ExecMode {
        if (cfg.airplaneEnabled && airplane != null) return ExecMode.AIRPLANE_SERIAL
        if (coordinator != null && coordinator.activityEnabled(cfg, activity)) {
            return ExecMode.PROXY_PARALLEL
        }
        return ExecMode.DIRECT_SERIAL
    }

    // ================= Publish progress =================

    /** Publish progress (null-safe; guard mutasi dari thread paralel). */
    private val publishMutex = Mutex()

    private suspend fun publish(transform: (TaskProgress?) -> TaskProgress?) {
        publishMutex.withLock {
            // transform null = tidak ada perubahan (progress belum dibuat /
            // no-op saat idle) — pertahankan nilai lama; StateFlow menduplikasi
            // nilai sama sehingga tidak ada emit palsu.
            _progress.value = transform(_progress.value) ?: _progress.value
        }
    }

    private suspend fun setRotation(r: RotationInfo?) {
        publish { it?.copy(rotation = r) }
    }

    /** Push status satu wallet ke perWallet + bump done counter. */
    private suspend fun pushWallet(
        wp: WalletProgress,
        done: Int,
        index: Int,
        statusLine: String,
    ) {
        publish { p ->
            (p ?: return@publish p).copy(
                done = done,
                currentIndex = index,
                currentAddress = wp.address,
                statusLine = statusLine,
                perWallet = p.perWallet
                    .filterNot { it.walletId == wp.walletId } + wp,
            )
        }
    }

    // ================= Gate & pre-check =================

    /**
     * Gate awal SEMUA task:
     *  1. autorun berjalan → tolak (satu orkestrator pada satu waktu),
     *  2. pre-check proxy SEKALI (resolve wallet index 0) supaya list
     *     kosong / semua terblokir gagal JUJUR seketika — bukan direct
     *     diam-diam, bukan setelah spawn N coroutine.
     * Return null = lolos; non-null = TaskResult penolakan.
     */
    private suspend fun beginTask(
        kind: TaskKind,
        activity: ProxyActivity,
        total: Int,
    ): TaskResult? {
        if (autorun?.status?.value?.running == true) {
            val msg = "Task Manual ditolak — hentikan autorun dulu (tab Worker)"
            LogHub.warn("task-manual $kind: $msg")
            manualOps.publishResult(
                ManualOps.OpResult(kindLabel(kind), ok = false, message = msg))
            return TaskResult(kind, ExecMode.DIRECT_SERIAL, 0, total, message = msg)
        }
        val cfg = settings.snapshot()
        // v1.17: pesawat aktif menang atas proxy — skip pre-check
        // coordinator.resolve() (jalur AIRPLANE_SERIAL tidak memakai proxy;
        // resolve di sini hanya menunda start task + bisa gagal palsu saat
        // proxy bermasalah padahal task tidak butuh proxy).
        if (cfg.airplaneEnabled && airplane != null) {
            if (coordinator != null && coordinator.activityEnabled(cfg, activity)) {
                LogHub.warn(
                    "task-manual $kind: mode pesawat aktif — proxy paralel dilewati untuk task ini")
            }
            return null
        }
        if (coordinator != null && coordinator.activityEnabled(cfg, activity)) {
            try {
                coordinator.resolve(activity, 0)
            } catch (e: ProxyUnavailableException) {
                val msg = "${e.message} — matikan toggle proxy aktivitas ini di Settings Proxy untuk beralih ke jalur serial"
                LogHub.fail("task-manual $kind: $msg")
                manualOps.publishResult(
                    ManualOps.OpResult(kindLabel(kind), ok = false, message = msg))
                return TaskResult(kind, ExecMode.PROXY_PARALLEL, 0, total, message = msg)
            } catch (e: CancellationException) {
                throw e
            }
        }
        return null
    }

    /** busyKind ManualOps per task (desain §6). */
    private fun kindLabel(kind: TaskKind): String = when (kind) {
        TaskKind.FAUCET -> "faucet"
        TaskKind.AGENT_SESSION -> "agent_session"
        TaskKind.RECOVERY -> "recovery"
        TaskKind.REFILL -> "refill"
        TaskKind.SPEND -> "spend"
    }

    /** Label aktivitas proxy per task (konsisten FaucetEngine/AgentEngine). */
    private fun activityFor(kind: TaskKind): ProxyActivity = when (kind) {
        TaskKind.FAUCET -> ProxyActivity.FAUCET
        TaskKind.REFILL -> ProxyActivity.REFILL
        TaskKind.AGENT_SESSION, TaskKind.SPEND -> ProxyActivity.SPEND
        TaskKind.RECOVERY -> ProxyActivity.RECOVERY
    }

    /** Pesan ringkas TaskResult dari counter (dipakai jalur serial & paralel). */
    private fun resultMessage(
        label: String, okCount: Int, total: Int,
        stopped: Boolean, quotaExhausted: Boolean, skipped: Int,
    ): String = when {
        quotaExhausted -> "$label kuota rotasi/jam habis — jalankan lagi nanti untuk sisa wallet ($okCount/$total sukses)"
        stopped -> "$label dihentikan: $okCount/$total wallet diproses"
        skipped > 0 -> "$label selesai: $okCount/$total sukses, $skipped di-skip"
        okCount == total -> "$label OK: $okCount/$total wallet"
        else -> "$label selesai: $okCount/$total sukses"
    }

    // ================= Jalur SERIAL (airplane / direct) =================

    /**
     * Jalur serial untuk faucet/refill/buy (AIRPLANE_SERIAL atau
     * DIRECT_SERIAL):
     *  - AIRPLANE: rotasi PROAKTIF sebelum wallet ke-2 dst (wallet #1 dipakai
     *    apa adanya — IP mungkin masih segar; mirror pola gatedClaim). Rotasi
     *    gagal → wallet SKIPPED + counter gagalBerturut; 2 berturut-turut →
     *    hentikan task (sinyal sistemik). IpGuard dikelola di sini:
     *    acquire → claim(guardBypass=true) → release di finally.
     *  - DIRECT: tanpa rotasi; claim memakai guard internal singleClaim
     *    (guardBypass=false — perilaku lama: IP sama → wallet ke-2 skip).
     *
     * [claim] return Pair(ok, txHash?).
     */
    private suspend fun runSerial(
        kind: TaskKind,
        mode: ExecMode,
        wallets: List<Wallet>,
        onEach: suspend (WalletProgress) -> Unit,
        ctx: ClaimCtx,
        claim: suspend (Wallet) -> Pair<Boolean, String?>,
    ): TaskResult {
        val label = taskIndoLabel(kind)
        // Kuota rotasi/jam (hanya mode AIRPLANE): v1.16.1 rotasi untuk SEMUA
        // wallet (termasuk pertama) → needRotations = N. Sisa kuota <
        // kebutuhan → kerjakan sisaKuota wallet lalu berhenti jujur
        // (PAUSED_QUOTA; tanpa antre).
        var effective = wallets
        var quotaExhausted = false
        if (mode == ExecMode.AIRPLANE_SERIAL && wallets.isNotEmpty()) {
            val need = wallets.size
            val remaining = remainingRotationQuota(ctx.cfg)
            if (remaining != null && remaining < need) {
                effective = wallets.take(remaining.coerceAtLeast(0))
                quotaExhausted = true
                LogHub.busy(
                    "task-manual $kind: kuota rotasi $remaining/$need — kerjakan ${effective.size} wallet dulu, sisanya nanti"
                )
            }
        }
        var ok = 0
        var skipped = 0
        var consecutiveRotFail = 0
        var stopped = false
        for ((i, w) in effective.withIndex()) {
            if (ctx.stopAll()) {
                stopped = true
                publish { p -> p?.copy(stopRequested = true) }
                break
            }
            publish { p ->
                p?.copy(
                    currentIndex = i + 1,
                    currentAddress = w.address,
                    statusLine = "$label wallet #${w.id}…",
                    perWallet = p.perWallet.filterNot { it.walletId == w.id } +
                        WalletProgress(w.id, w.address, WalletTaskStatus.RUNNING),
                )
            }
            // Rotasi PROAKTIF SETIAP wallet (v1.16.1): pesawat ON→tahan→OFF
            // dulu supaya IP baru, LALU tugas wallet dikerjakan — termasuk
            // wallet pertama (dulu hanya wallet ke-2 dst).
            if (mode == ExecMode.AIRPLANE_SERIAL) {
                publish { p -> p?.copy(statusLine = "menunggu IP baru…", rotation = null) }
                val rot = airplane!!.rotateOnce("$label wallet#${w.id}")
                setRotation(rot.toInfo())
                if (!rot.ok) {
                    consecutiveRotFail++
                    skipped++
                    val wp = WalletProgress(
                        w.id, w.address, WalletTaskStatus.SKIPPED,
                        "rotasi gagal: ${rot.error ?: "?"}", txHash = null,
                    )
                    pushWallet(wp, ok + skipped, i + 1, "rotasi gagal — lanjut wallet berikutnya")
                    onEach(wp)
                    if (consecutiveRotFail >= 2) {
                        val msg = "$label dihentikan: rotasi IP gagal 2× berturut-turut " +
                            "(${rot.error ?: "?"}) — cek metode rotasi di Settings (mode pesawat)"
                        LogHub.fail("task-manual $kind: 2 rotasi gagal berturut — stop task")
                        val tr = TaskResult(
                            kind, mode, ok, effective.size,
                            stopped = false, quotaExhausted = false,
                            message = msg + " ($ok/${effective.size} sukses)",
                        )
                        publishFinal(kind, mode, tr, ctx)
                        return tr
                    }
                    continue
                }
                consecutiveRotFail = 0
                // IP baru → reset cache guard (mirror rotator.onIpRotated;
                // rotator sudah memanggilnya — guard mapping bersih).
            }
            // IpGuard serial: dikelola PEMANGGIL (bypass guard internal).
            if (mode == ExecMode.AIRPLANE_SERIAL && ipGuard != null) {
                val allowed = ipGuard.acquire(w.address, kindLabel(kind))
                if (!allowed) {
                    skipped++
                    val reason = ipGuard.state.value.lastBlockedReason
                        ?: "IP dipakai wallet lain"
                    val wp = WalletProgress(
                        w.id, w.address, WalletTaskStatus.SKIPPED, reason)
                    pushWallet(wp, ok + skipped, i + 1, "IP-Guard: wallet di-skip")
                    onEach(wp)
                    continue
                }
            }
            // v1.14.2 (crash fix): claim bisa melempar (ProxyUnavailable saat
            // semua proxy ter-blacklist mid-task, decode, dsb.) — sebelumnya
            // hanya try/finally sehingga exception menjalar sampai
            // scope.launch UI dan mematikan app. Tangkap: wallet = FAIL,
            // task lanjut ke wallet berikutnya.
            val (done, txHash) = try {
                claim(w)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("task-manual $kind #${w.id}: error — ${e.message}")
                false to null
            } finally {
                if (mode == ExecMode.AIRPLANE_SERIAL) {
                    // release SELALU dipanggil (mirror AutorunEngine.gatedClaim)
                    // — walau claim melempar, reservasi IP tidak menempel.
                    ipGuard?.release(w.address, kindLabel(kind))
                }
            }
            if (done) ok++
            val wp = WalletProgress(
                w.id, w.address,
                if (done) WalletTaskStatus.OK else WalletTaskStatus.FAIL,
                if (done) null else "klaim gagal (lihat Logs)",
                txHash = txHash,
            )
            pushWallet(wp, ok + skipped, i + 1, "$label ${if (done) "OK" else "gagal"}")
            onEach(wp)
            // Jeda antar wallet (mirror refillAll; tidak berlaku mode proxy).
            if (i < effective.size - 1 && ctx.cfg.agentFaucetMinIntervalSec > 0) {
                delay(ctx.cfg.agentFaucetMinIntervalSec * 1000L)
            }
        }
        val tr = TaskResult(
            kind, mode, ok, effective.size,
            stopped = stopped, quotaExhausted = quotaExhausted,
            message = resultMessage(label, ok, effective.size, stopped, quotaExhausted, skipped),
        )
        publishFinal(kind, mode, tr, ctx)
        return tr
    }

    /**
     * Sisa kuota rotasi pesawat window 1 jam (airplaneMaxRotationsPerHour −
     * rotasi yang dimulai dalam 1 jam terakhir, dari state rotator).
     * Return null bila tanpa batas (setting <= 0) — kuota tidak berlaku.
     */
    private fun remainingRotationQuota(cfg: AppSettings.Snapshot): Int? {
        val max = cfg.airplaneMaxRotationsPerHour
        if (max <= 0) return null
        val rot = airplane ?: return null
        val hourAgo = System.currentTimeMillis() - 3_600_000L
        val used = rot.state.value.rotations.count { it.startedAtMs > hourAgo }
        return (max - used).coerceAtLeast(0)
    }

    // ================= Jalur PARALEL (proxy) =================

    /**
     * Jalur paralel via proxy (PROXY_PARALLEL):
     *  - Semaphore(agentConcurrency) — setting yang sama dengan fase
     *    faucet/refill AutorunEngine (tidak ada setting manual terpisah).
     *  - IpGuard BYPASS (guard perangkat tidak relevan: egress per wallet
     *    via WALLET_INDEX) → singleClaim(guardBypass=true).
     *  - ProxyUnavailableException per wallet → wallet FAIL jujur (message
     *    dari exception), wallet lain lanjut; SEMUA gagal proxy → satu
     *    pesan penyebab umum (bukan per-wallet spam).
     * Stop: dicek sebelum launch baru + di dalam permit; yang sudah berjalan
     * diselesaikan (singleClaim sendiri kooperatif via shouldStop).
     */
    private suspend fun runParallel(
        kind: TaskKind,
        wallets: List<Wallet>,
        onEach: suspend (WalletProgress) -> Unit,
        ctx: ClaimCtx,
        claim: suspend (Wallet) -> Pair<Boolean, String?>,
    ): TaskResult {
        val label = taskIndoLabel(kind)
        val sem = Semaphore(ctx.cfg.agentConcurrency.coerceAtLeast(1))
        val ok = AtomicInteger(0)
        val proxyFail = AtomicInteger(0)
        val firstProxyError = AtomicReference<String?>(null)
        val perWallet = java.util.Collections.synchronizedList(
            mutableListOf<WalletProgress>())
        coroutineScope {
            for ((i, w) in wallets.withIndex()) {
                if (ctx.stopAll()) break // jangan launch baru
                launch {
                    sem.withPermit {
                        if (ctx.stopAll()) {
                            val wp = WalletProgress(
                                w.id, w.address, WalletTaskStatus.STOPPED, "dihentikan user")
                            perWallet.add(wp)
                            publish { p ->
                                p?.copy(perWallet = p.perWallet
                                    .filterNot { it.walletId == w.id } + wp)
                            }
                            onEach(wp)
                            return@withPermit
                        }
                        publish { p ->
                            p?.copy(
                                currentIndex = i + 1,
                                currentAddress = w.address,
                                statusLine = "$label wallet #${w.id}…",
                                perWallet = p.perWallet.filterNot { it.walletId == w.id } +
                                    WalletProgress(w.id, w.address, WalletTaskStatus.RUNNING),
                            )
                        }
                        val (done, txHash) = try {
                            claim(w)
                        } catch (e: ProxyUnavailableException) {
                            // gagal jujur utk wallet ini; wallet lain lanjut
                            proxyFail.incrementAndGet()
                            firstProxyError.compareAndSet(null, e.message)
                            val wp = WalletProgress(
                                w.id, w.address, WalletTaskStatus.FAIL,
                                e.message ?: "proxy tidak tersedia")
                            perWallet.add(wp)
                            publish { p ->
                                p?.copy(perWallet = p.perWallet
                                    .filterNot { it.walletId == w.id } + wp)
                            }
                            onEach(wp)
                            return@withPermit
                        }
                        if (done) ok.incrementAndGet()
                        val wp = WalletProgress(
                            w.id, w.address,
                            if (done) WalletTaskStatus.OK else WalletTaskStatus.FAIL,
                            if (done) null else "klaim gagal (lihat Logs)",
                            txHash = txHash,
                        )
                        perWallet.add(wp)
                        publish { p ->
                            p?.copy(
                                done = ok.get() + countNonOk(perWallet),
                                perWallet = p.perWallet
                                    .filterNot { it.walletId == w.id } + wp,
                            )
                        }
                        onEach(wp)
                    }
                }
            }
        }
        val stopped = ctx.stopAll()
        val msg = if (proxyFail.get() == wallets.size && wallets.isNotEmpty()) {
            // SEMUA wallet gagal karena proxy → satu pesan penyebab umum.
            "$label gagal: proxy tidak tersedia — ${firstProxyError.get() ?: "?"} — " +
                "matikan toggle proxy aktivitas ini di Settings Proxy untuk beralih ke jalur serial"
        } else {
            resultMessage(label, ok.get(), wallets.size, stopped, false, 0)
        }
        val tr = TaskResult(
            kind, ExecMode.PROXY_PARALLEL, ok.get(), wallets.size,
            stopped = stopped, quotaExhausted = false, message = msg,
        )
        publishFinal(kind, ExecMode.PROXY_PARALLEL, tr, ctx)
        return tr
    }

    private fun countNonOk(list: List<WalletProgress>): Int =
        list.count { it.status != WalletTaskStatus.OK }

    /** Label Indonesia per task untuk pesan hasil. */
    private fun taskIndoLabel(kind: TaskKind): String = when (kind) {
        TaskKind.FAUCET -> "Faucet"
        TaskKind.AGENT_SESSION -> "Sesi agent"
        // v1.17.5: SPEND = kirim/transfer antar wallet, BUKAN belanja miner
        // (belanja = membeli sesi agent; label TaskKind.AGENT_SESSION).
        TaskKind.SPEND -> "Kirim / Transfer FLOP"
        TaskKind.RECOVERY -> "Recovery"
        TaskKind.REFILL -> "Refill"
    }

    /** Finalisasi: publish progress final (running=false, done terisi) +
     *  OpResult ke ManualOps (state.last + notifikasi service). */
    private suspend fun publishFinal(
        kind: TaskKind,
        mode: ExecMode,
        r: TaskResult,
        ctx: ClaimCtx,
    ) {
        publish { p ->
            (p ?: TaskProgress(kind = kind)).copy(
                running = false,
                done = if (p == null || p.total == 0) r.okCount else p.done,
                total = r.total,
                statusLine = r.message,
                mode = mode,
                rotation = null,
                stopRequested = ctx.stopAll(),
                quotaExhausted = r.quotaExhausted,
            )
        }
        val detail = buildString {
            _progress.value?.perWallet?.forEach { wp ->
                append("#${wp.walletId} ${wp.address.take(8)}…: ${wp.status.name}")
                wp.message?.let { append(" ($it)") }
                append("\n")
            }
        }.trim()
        manualOps.publishResult(
            ManualOps.OpResult(
                kind = kindLabel(kind),
                ok = r.okCount > 0,
                message = r.message,
                detail = detail,
                txHash = _progress.value?.perWallet
                    ?.firstOrNull { it.txHash != null }?.txHash,
            ))
    }

    /** Konversi Rotation rotator → RotationInfo untuk UI. */
    private fun AirplaneModeRotator.Rotation.toInfo(): RotationInfo {
        // Saat rotasi selesai (ok/gagal), cermin state live rotator supaya
        // waitingManual/instruction akurat (bukan data rotation mentah).
        val st = airplane?.state?.value
        return RotationInfo(
            phase = st?.phase?.name ?: "DONE",
            waitingManual = st?.waitingManual ?: false,
            instruction = st?.manualInstruction,
            error = if (ok) null else (error ?: st?.lastError),
            ipBefore = ipBefore,
            ipAfter = ipAfter,
        )
    }

    // ================= Task: FAUCET =================

    /**
     * Task "Request Faucet" — klaim faucet untuk [targets] (null → semua
     * wallet eligible via AccountMode.select, konsisten ManualOps). Berjalan
     * di bawah mutex ManualOps (busyKind "faucet"); hasil akhir dipublikasikan
     * sebagai OpResult sehingga area hasil UI + notifikasi service tetap sama.
     */
    suspend fun faucetTask(
        targets: List<Wallet>? = null,
        onEach: suspend (WalletProgress) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): TaskResult {
        val kind = TaskKind.FAUCET
        val cfg = settings.snapshot()
        // v1.15: gate toggle tugas — "Request faucet" OFF di Worker → task
        // manual/AI juga tidak jalan (konsisten dengan gate fase AUTORUN).
        if (!cfg.taskFaucetEnabled) {
            return emptyResult(kind, "Klaim faucet dilewati — tugas \"Request faucet\" OFF (toggle di Worker/Dashboard)")
        }
        val wallets = targets ?: AccountMode.select(cfg, store)
        if (wallets.isEmpty()) {
            return emptyResult(kind, "Tidak ada wallet eligible — atur di tab Wallets (mode akun)")
        }
        beginTask(kind, ProxyActivity.FAUCET, wallets.size)?.let { return it }
        val mode = executionMode(cfg, ProxyActivity.FAUCET)
        val ctx = ClaimCtx(cfg, mode)
        return manualOps.runUnderMutex(kindLabel(kind), null) {
            stopFlag.set(false)
            startProgress(kind, mode, wallets.size, ctx)
            when (mode) {
                ExecMode.PROXY_PARALLEL -> runParallel(kind, wallets, onEach, ctx) { w ->
                    // IpGuard bypass: egress per wallet via proxy WALLET_INDEX.
                    val ok = faucet.singleClaim(
                        w, shouldStop = { ctx.stopAll() || shouldStop() },
                        guardBypass = true)
                    ok to w.faucetTxHash
                }
                else -> runSerial(kind, mode, wallets, onEach, ctx) { w ->
                    val ok = faucet.singleClaim(
                        w, shouldStop = { ctx.stopAll() || shouldStop() },
                        guardBypass = mode == ExecMode.AIRPLANE_SERIAL)
                    ok to w.faucetTxHash
                }
            }
        }
    }

    // ================= Task: BUY (sesi agent) =================

    /**
     * Task "Kirim / Belanja" — beli sesi agent untuk [targets] (null →
     * agent.buildPlan() difilter status "planned"; mirror buy.js). Eksekusi
     * runSession (verifikasi voucher internal, shouldStop kooperatif di loop
     * polling). Refill pasca-sesi (agentRefillBeforeSession) TANPA rotasi
     * tambahan — wallet sama, IP sama (pola runStarterSweep).
     */
    suspend fun buyTask(
        targets: List<Wallet>? = null,
        prompt: String = "Hello agent",
        onEach: suspend (WalletProgress) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): TaskResult {
        val kind = TaskKind.AGENT_SESSION
        val cfg = settings.snapshot()
        // v1.15: gate toggle tugas — "Belanja Miner" OFF → sesi belanja
        // manual/AI tidak jalan (jalur runSession digate terpisah di AgentEngine).
        if (!cfg.taskSpendEnabled) {
            return emptyResult(kind, "Belanja miner dilewati — tugas \"Belanja Miner\" OFF (toggle di Worker/Dashboard)")
        }
        // v1.11.1 (audit 02 P1): targets diberikan → buildPlan untuk semua lalu
        // filter ke targets — SEBELUMNYA PlanItem dibuat tanpa offer (offer=null)
        // yang PASTI gagal "no_offer" di runSession (fitur setengah jadi).
        val items: List<AgentEngine.PlanItem> = if (targets != null) {
            val plan = try {
                agent.buildPlan().filter { it.status == "planned" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("task-manual buy: buildPlan gagal — ${e.message}")
                emptyList()
            }
            val wanted = targets.map { it.address }.toSet()
            plan.filter { it.wallet.address in wanted }
        } else {
            agent.buildPlan().filter { it.status == "planned" }
        }
        if (items.isEmpty()) {
            return emptyResult(
                kind,
                "Tidak ada wallet dengan rencana belanja (saldo cukup + offer aktif) — lihat tab Agent")
        }
        beginTask(kind, ProxyActivity.SPEND, items.size)?.let { return it }
        val mode = executionMode(cfg, ProxyActivity.SPEND)
        val ctx = ClaimCtx(cfg, mode)
        return manualOps.runUnderMutex(kindLabel(kind), null) {
            stopFlag.set(false)
            startProgress(kind, mode, items.size, ctx)
            val runOne: suspend (AgentEngine.PlanItem) -> Pair<Boolean, String?> = { item ->
                val res = agent.runSession(item, prompt, shouldStop = { ctx.stopAll() || shouldStop() })
                // Refill pasca-sesi (mirror runStarterSweep) — serial tanpa
                // rotasi tambahan (wallet sama); paralel via proxy REFILL.
                if (cfg.agentRefillBeforeSession && (res.ok || res.status == "unverified")) {
                    faucet.singleClaim(
                        item.wallet,
                        maxAttempts = cfg.agentFaucetRetries.coerceAtLeast(1),
                        shouldStop = { ctx.stopAll() || shouldStop() },
                        refill = true,
                        guardBypass = mode == ExecMode.PROXY_PARALLEL,
                    )
                }
                res.ok to null
            }
            when (mode) {
                ExecMode.PROXY_PARALLEL -> runParallel(kind, items.map { it.wallet }, onEach, ctx) { w ->
                    val item = items.firstOrNull { it.wallet.id == w.id } ?: return@runParallel false to null
                    runOne(item)
                }
                else -> runSerial(kind, mode, items.map { it.wallet }, onEach, ctx) { w ->
                    val item = items.firstOrNull { it.wallet.id == w.id } ?: return@runSerial false to null
                    runOne(item)
                }
            }
        }
    }

    // ================= Task: RECOVERY =================

    /**
     * Task "Recovery" — retry entri jurnal belanja yang perlu perhatian
     * (retryEntry per entri: gagal → jalankan ulang; sudah ada tx → verifikasi
     * ulang, anti double-spend). Berjalan di bawah mutex ManualOps lewat
     * [ManualOps.runRecovery] (busyKind "recovery") — tidak balapan dengan
     * tombol manual lain.
     *
     * Mode eksekusi dari ProxyActivity.RECOVERY: serial + rotasi ANTAR grup
     * wallet berbeda; entri wallet sama serial tanpa rotasi (IP konsisten
     * per wallet). [maxEntries] batas entri per task (default 5, konstanta
     * lama).
     */
    suspend fun recoveryTask(
        maxEntries: Int = 5,
        onEach: suspend (WalletProgress) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): TaskResult {
        val kind = TaskKind.RECOVERY
        val cfg = settings.snapshot()
        // v1.15: gate toggle tugas — "Recovery" OFF → task recovery manual/AI
        // tidak jalan (gate fase AUTORUN sudah ada; auto-recovery inline di
        // spendWithRecovery tetap hidup demi keamanan transfer berjalan).
        if (!cfg.taskRecoveryEnabled) {
            return emptyResult(kind, "Recovery dilewati — tugas \"Recovery\" OFF (toggle di Worker/Dashboard)")
        }
        val entries = recovery.needsAttention().take(maxEntries)
        if (entries.isEmpty()) {
            return emptyResult(kind, "Tidak ada entri jurnal yang perlu perhatian")
        }
        beginTask(kind, ProxyActivity.RECOVERY, entries.size)?.let { return it }
        val mode = executionMode(cfg, ProxyActivity.RECOVERY)
        val ctx = ClaimCtx(cfg, mode)
        return manualOps.runUnderMutex(kindLabel(kind), null) {
            stopFlag.set(false)
            startProgress(kind, mode, entries.size, ctx)
            var ok = 0
            var skipped = 0
            var stopped = false
            var consecutiveRotFail = 0
            var lastWalletId: Int? = null
            for ((i, e) in entries.withIndex()) {
                if (ctx.stopAll() || shouldStop()) {
                    stopped = true
                    publish { p -> p?.copy(stopRequested = true) }
                    break
                }
                // Rotasi hanya saat PINDAH grup wallet (entri wallet lain);
                // entri wallet sama serial tanpa rotasi (IP konsisten).
                val newGroup = lastWalletId != null && e.walletId != lastWalletId
                lastWalletId = e.walletId
                if (mode == ExecMode.AIRPLANE_SERIAL && newGroup && airplane != null) {
                    publish { p -> p?.copy(statusLine = "menunggu IP baru…", rotation = null) }
                    val rot = airplane.rotateOnce("recovery wallet#${e.walletId}")
                    setRotation(rot.toInfo())
                    if (!rot.ok) {
                        consecutiveRotFail++
                        skipped++
                        val wp = WalletProgress(
                            e.walletId, e.address, WalletTaskStatus.SKIPPED,
                            "rotasi gagal: ${rot.error ?: "?"}")
                        pushWallet(wp, ok + skipped, i + 1, "rotasi gagal — entri di-skip")
                        onEach(wp)
                        if (consecutiveRotFail >= 2) {
                            val tr = TaskResult(
                                kind, mode, ok, entries.size,
                                message = "Recovery dihentikan: rotasi IP gagal 2× berturut-turut " +
                                    "(${rot.error ?: "?"}) ($ok/${entries.size} sukses)")
                            publishFinal(kind, mode, tr, ctx)
                            return@runUnderMutex tr
                        }
                        continue
                    }
                    consecutiveRotFail = 0
                }
                publish { p ->
                    p?.copy(
                        currentIndex = i + 1,
                        currentAddress = e.address,
                        statusLine = "Recovery entri #${e.id}…",
                        perWallet = p.perWallet.filterNot { it.walletId == e.walletId } +
                            WalletProgress(e.walletId, e.address, WalletTaskStatus.RUNNING),
                    )
                }
                // ProxyUnavailableException per entri → gagal jujur entri itu,
                // entri lain lanjut (proxy lain / direct sesuai mode).
                var outcome: RecoveryEngine.RecoveryOutcome? = null
                var failMsg: String? = null
                try {
                    outcome = recovery.retryEntry(e.id)
                } catch (ex: ProxyUnavailableException) {
                    failMsg = ex.message ?: "proxy tidak tersedia"
                }
                val okEntry = outcome?.ok == true
                if (okEntry) ok++
                val wp = WalletProgress(
                    e.walletId, e.address,
                    if (okEntry) WalletTaskStatus.OK else WalletTaskStatus.FAIL,
                    outcome?.message ?: failMsg ?: "gagal",
                    txHash = outcome?.entry?.txHash,
                )
                pushWallet(wp, ok + skipped, i + 1, "Recovery entri #${e.id} ${if (okEntry) "OK" else "gagal"}")
                onEach(wp)
            }
            val tr = TaskResult(
                kind, mode, ok, entries.size,
                stopped = stopped,
                message = resultMessage("Recovery", ok, entries.size, stopped, false, skipped),
            )
            publishFinal(kind, mode, tr, ctx)
            tr
        }
    }

    // ================= Task: REFILL =================

    /**
     * Task "Refill" — klaim faucet ulang untuk [targets] (null → semua wallet
     * eligible). Bila [AppSettings.Snapshot.refillDoubleClaim] aktif dan klaim
     * pertama sukses → klaim kedua wallet sama (top-up bertingkat, mirror
     * refill.js) TANPA rotasi tambahan (jeda agentFaucetMinIntervalSec berlaku).
     */
    suspend fun refillTask(
        targets: List<Wallet>? = null,
        onEach: suspend (WalletProgress) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): TaskResult {
        val kind = TaskKind.REFILL
        val cfg = settings.snapshot()
        // v1.15: gate toggle tugas — "Refill" OFF → task refill manual/AI tidak
        // jalan (konsisten dengan gate fase AUTORUN).
        if (!cfg.taskRefillEnabled) {
            return emptyResult(kind, "Refill dilewati — tugas \"Refill\" OFF (toggle di Worker/Dashboard)")
        }
        val wallets = targets ?: AccountMode.select(cfg, store)
        if (wallets.isEmpty()) {
            return emptyResult(kind, "Tidak ada wallet eligible — atur di tab Wallets (mode akun)")
        }
        beginTask(kind, ProxyActivity.REFILL, wallets.size)?.let { return it }
        val mode = executionMode(cfg, ProxyActivity.REFILL)
        val ctx = ClaimCtx(cfg, mode)
        return manualOps.runUnderMutex(kindLabel(kind), null) {
            stopFlag.set(false)
            startProgress(kind, mode, wallets.size, ctx)
            val claimOne: suspend (Wallet) -> Pair<Boolean, String?> = { w ->
                val first = faucet.singleClaim(
                    w, shouldStop = { ctx.stopAll() || shouldStop() },
                    refill = true,
                    guardBypass = mode == ExecMode.PROXY_PARALLEL)
                // Klaim kedua bertingkat (opsional): hanya bila pertama OK —
                // tanpa rotasi tambahan (wallet+IP sama; server menganggap
                // klaim ulang antar-interval, jeda min interval berlaku).
                if (first && cfg.refillDoubleClaim) {
                    if (cfg.agentFaucetMinIntervalSec > 0) {
                        delay(cfg.agentFaucetMinIntervalSec * 1000L)
                    }
                    faucet.singleClaim(
                        w, shouldStop = { ctx.stopAll() || shouldStop() },
                        refill = true,
                        guardBypass = mode == ExecMode.PROXY_PARALLEL)
                }
                first to w.faucetTxHash
            }
            when (mode) {
                ExecMode.PROXY_PARALLEL -> runParallel(kind, wallets, onEach, ctx, claimOne)
                else -> runSerial(kind, mode, wallets, onEach, ctx, claimOne)
            }
        }
    }

    // ================= Helper progress awal =================

    /** Publish progress awal task (running=true) + peringatan DIRECT_SERIAL. */
    private suspend fun startProgress(
        kind: TaskKind,
        mode: ExecMode,
        total: Int,
        ctx: ClaimCtx,
    ) {
        val warning = if (mode == ExecMode.DIRECT_SERIAL) {
            LogHub.warn(
                "task-manual $kind: proxy & mode pesawat nonaktif — semua operasi dari IP yang sama"
            )
            "Semua operasi dari IP yang sama (proxy & mode pesawat nonaktif) — " +
                "risiko ditandai multi-account; aktifkan proxy atau rotasi pesawat"
        } else null
        _progress.value = TaskProgress(
            kind = kind,
            running = true,
            total = total,
            mode = mode,
            parallelCount = if (mode == ExecMode.PROXY_PARALLEL)
                ctx.cfg.agentConcurrency.coerceAtLeast(1) else 1,
            warning = warning,
            stopRequested = ctx.stopAll(),
        )
    }

    /** TaskResult untuk kasus kosong/ditolak (tanpa eksekusi) — publish
     *  OpResult supaya UI menampilkan pesan; progress tetap null (tidak
     *  pernah mulai berjalan). */
    private suspend fun emptyResult(kind: TaskKind, message: String): TaskResult {
        LogHub.info("task-manual $kind: $message")
        manualOps.publishResult(
            ManualOps.OpResult(kind = kindLabel(kind), ok = false, message = message))
        return TaskResult(
            kind = kind,
            mode = ExecMode.DIRECT_SERIAL,
            okCount = 0,
            total = 0,
            message = message,
        )
    }
}




