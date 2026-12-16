package com.flop.airdrop.engine

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * NETWORK LEASE (v1.9) — koordinasi "jangan ganggu tugas network berjalan".
 *
 * Aturan:
 *  - [withNetwork] dipanggil engine di sekitar SETIAP operasi network-atom
 *    (klaim faucet, submit tx, sesi miner, cek saldo, …). Selama blok berjalan,
 *    operasi dihitung aktif.
 *  - Sebelum rotasi pesawat ON, rotator memanggil [barrier]: menunggu semua
 *    operasi aktif selesai (dengan timeout), lalu memasang [hold] — operasi
 *    network BARU menunggu hingga rotasi selesai → tidak ada transaksi yang
 *    diputus di tengah jalan, dan tidak ada dua perintah ON/OFF berbarengan.
 *  - [releaseHold] dipanggil rotator di finally — operasi yang menunggu
 *    melanjutkan sendiri (network sudah pulih saat itu).
 *
 * Poll-based (interval [pollMs]) supaya sederhana + bisa dipercepat di test.
 */
class NetworkLease(private val pollMs: Long = 100) {

    private val mutex = Mutex()
    private var active = 0
    private var hold = false
    private var waiterCount = 0

    /** Jalankan blok sebagai satu operasi network-atom (jangan diputus rotasi). */
    suspend fun <T> withNetwork(task: String, block: suspend () -> T): T {
        // Bila rotasi sedang berlangsung (hold), tunggu sampai selesai.
        while (true) {
            val mustWait = mutex.withLock {
                if (hold) true else { active++; false }
            }
            if (!mustWait) break
            waiterCount++
            try { delay(pollMs) } finally { waiterCount-- }
        }
        try {
            return block()
        } finally {
            mutex.withLock { active-- }
        }
    }

    /**
     * Menunggu semua operasi aktif selesai, lalu memasang hold ATOMIK
     * dengan suksesnya penungguan (tidak ada operasi baru lolos di antara).
     * Return false bila timeout — rotator memutuskan lanjut/gagal.
     */
    suspend fun barrier(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0)
        while (true) {
            val ok = mutex.withLock {
                if (active == 0 && !hold) { hold = true; true } else false
            }
            if (ok) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(pollMs)
        }
    }

    /** Lepas hold (rotasi selesai — operasi menunggu melanjutkan). */
    suspend fun releaseHold() {
        mutex.withLock { hold = false }
    }

    /** Diagnostik: jumlah operasi aktif + penunggu. */
    fun snapshot(): LeaseSnapshot = LeaseSnapshot(
        activeTasks = mutex.tryLock().let { locked ->
            if (locked) { try { active } finally { mutex.unlock() } } else -1
        },
        holdActive = hold,
    )

    data class LeaseSnapshot(val activeTasks: Int, val holdActive: Boolean)
}

/**
 * AIRPLANE MODE ROTATOR v1.9 — mesin status terpusat otomasi Mode Pesawat.
 *
 * Arsitektur:
 *  - TRANSPORT (root/a11y/manual) via [AirplaneTransport] — masing-masing
 *    memverifikasi state nyata (Settings.Global), bukan exit code/asumsi.
 *  - LEASE [NetworkLease] — barrier sebelum ON; jangan ganggu tx berjalan.
 *  - SINGLE-FLIGHT [opMutex] — satu perintah ON/OFF pada satu waktu; perintah
 *    ganda/ganda-urut di tolak jujur ("sudah ada operasi berjalan").
 *  - FASE eksplisit ([Phase]) — setiap transisi dilog + dipublikasikan ke UI.
 *  - RETRY per perintah toggle (airplaneRetryMax), TIMEOUT total per operasi
 *    (airplaneOpTimeoutSec, diterapkan via withTimeoutOrNull).
 *  - RESTORE: bila gagal/cancel di tengah dan pesawat masih ON, best-effort
 *    mengembalikan OFF (NonCancellable) supaya network tidak tertinggal putus.
 *  - Verifikasi IP: setelah OFF + network pulih, IP dibaca ulang; root/a11y
 *    mensyaratkan IP berubah; manual dianggap selesai saat cycle selesai.
 *
 * API lama dipertahankan: [rotateOnce] (AutorunEngine), [state] (Dashboard),
 * [openAccessibilitySettings]/[openAirplaneSettings] (PermissionsPane).
 */
class AirplaneModeRotator(
    private val appContext: Context,
    private val settings: AppSettings,
    private val network: FlopNetwork,
    private val ipGuard: IpGuard,
    private val scope: CoroutineScope,
    /** Lease network bersama dengan engine lain (dibuat FlopEngine). */
    val lease: NetworkLease = NetworkLease(),
    /** Transport override (unit test); null → transport Android asli. */
    private val transports: List<AirplaneTransport>? = null,
    /** Override online-check untuk unit test JVM (null = ConnectivityManager). */
    private val onlineCheck: (() -> Boolean)? = null,
) {

    enum class Phase {
        IDLE, WAITING_QUIET, TOGGLING_ON, HOLDING_ON, TOGGLING_OFF,
        WAITING_ONLINE, VERIFYING_IP, RESTORING, DONE, FAILED,
    }

    data class Rotation(
        val seq: Int,
        val reason: String,
        val startedAtMs: Long,
        val finishedAtMs: Long? = null,
        val ipBefore: String? = null,
        val ipAfter: String? = null,
        val ok: Boolean = false,
        val methodUsed: String = "",
        val error: String? = null,
        val phases: List<String> = emptyList(),
    )

    data class RotatorState(
        val enabled: Boolean = false,
        val method: AirplaneMethod = AirplaneMethod.MANUAL,
        val methodLabel: String = "manual",
        val rotating: Boolean = false,
        val waitingManual: Boolean = false,
        val phase: Phase = Phase.IDLE,
        val rotations: List<Rotation> = emptyList(),
        val lastRotation: Rotation? = null,
        val ipNow: String? = null,
        val airplaneNow: AirplaneState = AirplaneState.UNKNOWN,
        val manualInstruction: String? = null,
        val lastError: String? = null,
        /** Metode yang tersedia live (untuk UI — hanya tawarkan yang didukung). */
        val available: Map<AirplaneMethod, Boolean> = emptyMap(),
    )

    private val _state = MutableStateFlow(RotatorState())
    val state: StateFlow<RotatorState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private val seqCounter = AtomicInteger(0)
    private val phaseLog = mutableListOf<String>()

    /** Transport aktif (lazy): root → a11y → manual; override utk test. */
    private val rootT: AirplaneTransport by lazy {
        transports?.firstOrNull { it.method == AirplaneMethod.ROOT } ?: RootShellTransport(appContext)
    }
    private val a11yT: AirplaneTransport by lazy {
        transports?.firstOrNull { it.method == AirplaneMethod.ACCESSIBILITY }
            ?: AccessibilityTransport(appContext)
    }
    private val manualT: AirplaneTransport by lazy {
        transports?.firstOrNull { it.method == AirplaneMethod.MANUAL } ?: ManualTransport(appContext) { t, x ->
            notifyManualInstruction(t, x)
        }
    }

    // ================= Eksekusi =================

    /**
     * Satu siklus penuh: barrier → ON → hold → OFF → tunggu online → verifikasi
     * IP. Single-flight: bila sudah ada operasi berjalan, return gagal jujur.
     */
    suspend fun rotateOnce(reason: String): Rotation = opMutex.withLock {
        val cfg = settings.snapshot()
        val label = cfg.airplaneMethod.lowercase().trim()
        val chain = resolveChain(label)
        val seq = seqCounter.incrementAndGet()
        phaseLog.clear()
        val ipBefore = readPublicIpSafe()
        var r = Rotation(seq, reason, System.currentTimeMillis(), ipBefore = ipBefore,
            methodUsed = chain.joinToString("→") { it.method.name })

        setPhase(Phase.WAITING_QUIET, seq, "menunggu tugas network selesai (lease)")
        // v1.9.1: guard chain kosong — pilihahan eksplisit (mis. "accessibility"
        // saat service belum aktif) harus gagal JUJUR, bukan crash di
        // chain.first() (bug tertangkap test "metode eksplisit").
        if (chain.isEmpty()) {
            r = failResult(r, "metode \"$label\" tidak tersedia di perangkat ini " +
                "(root tidak ada / service a11y belum aktif / manual tidak dipilih)")
            finishState(r)
            return@withLock r
        }
        pushState(
            _state.value.copy(
                rotating = true, waitingManual = false, phase = Phase.WAITING_QUIET,
                method = chain.first().method, methodLabel = label, lastError = null,
            )
        )
        try {
            if (tooManyRecentRotations(cfg)) {
                r = failResult(r, "batas ${cfg.airplaneMaxRotationsPerHour}/jam tercapai")
                return@withLock r
            }
            val totalTimeoutMs = cfg.airplaneOpTimeoutSec * 1000L + 60_000L
            val result = withTimeoutOrNull(totalTimeoutMs) {
                runCycle(cfg, chain, seq, reason, ipBefore)
            }
            if (result == null) {
                r = r.copy(
                    finishedAtMs = System.currentTimeMillis(), ok = false,
                    error = "timeout operasi ${cfg.airplaneOpTimeoutSec}s+60s (lease/toggle/tunggu online)",
                )
                LogHub.fail("airplane[$seq]: ${r.error}")
            } else {
                r = result
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Job dibatalkan dari luar: best-effort restore OFF, non-cancelable.
            restoreOffBestEffort(chain, seq)
            pushState(_state.value.copy(rotating = false, waitingManual = false,
                phase = Phase.FAILED, lastError = "dibatalkan: ${e.message ?: "cancel"}"))
            throw e
        } catch (e: Exception) {
            LogHub.fail("airplane[$seq]: error: ${e.message ?: e.javaClass.simpleName}")
            r = r.copy(finishedAtMs = System.currentTimeMillis(), ok = false,
                error = e.message ?: e.javaClass.simpleName)
            restoreOffBestEffort(chain, seq)
        } finally {
            lease.releaseHold()
            finishState(r)
        }
        return@withLock r
    }

    /**
     * Inti siklus (dipanggil dalam opMutex, dalam withTimeoutOrNull).
     * Mengembalikan Rotation final; melempar pada kegagalan biasa tidak —
     * semua kegagalan jadi Rotation.ok=false supaya pemanggil bisa fallback.
     */
    private suspend fun runCycle(
        cfg: AppSettings.Snapshot,
        chain: List<AirplaneTransport>,
        seq: Int,
        reason: String,
        ipBefore: String?,
    ): Rotation {
        var r = Rotation(seq, reason, System.currentTimeMillis(), ipBefore = ipBefore,
            methodUsed = chain.joinToString("→") { it.method.name })

        // 0) barrier: tunggu tugas network selesai (jangan putus tx aktif).
        val barrierMs = cfg.airplaneOpTimeoutSec * 1000L / 2
        if (!lease.barrier(barrierMs)) {
            return failResult(r, "masih ada tugas network berjalan setelah ${barrierMs / 1000}s — dibatalkan demi aman")
        }
        if (manualInChain(chain)) {
            pushState(_state.value.copy(
                waitingManual = true,
                manualInstruction = "MODE PESAWAT: nyalakan, tunggu ${cfg.airplaneSettleOnSec}s, lalu matikan — app lanjut otomatis.",
            ))
        }

        // 1) ON (dengan retry per perintah).
        setPhase(Phase.TOGGLING_ON, seq, "meminta ON")
        val onOutcome = applyWithRetry(chain, true, cfg)
        if (!onOutcome.success) {
            return failResult(r, "ON gagal: ${onOutcome.error}")
        }
        // v1.16.1: tunggu RADIO benar-benar mati (data putus) — kalau network
        // masih hidup ~3s setelah ON, flag terganti tapi radio tidak (toggle
        // palsu via settings put); gagal lebih awal daripada IP verify gagal.
        if (!awaitNetworkDown(3_000L)) {
            LogHub.warn("airplane[$seq]: ON terbaca tapi network masih hidup — radio tidak ikut mati (flag saja)")
        }

        // 2) hold ON sesuai settle.
        setPhase(Phase.HOLDING_ON, seq, "tahan ON ${cfg.airplaneSettleOnSec}s")
        delay(cfg.airplaneSettleOnSec * 1000L)

        // 3) OFF (dengan retry).
        setPhase(Phase.TOGGLING_OFF, seq, "meminta OFF")
        val offOutcome = applyWithRetry(chain, false, cfg)
        if (!offOutcome.success) {
            // gagal OFF → network putus: best-effort restore, lalu gagal jujur.
            restoreOffBestEffort(chain, seq)
            return failResult(r, "OFF gagal: ${offOutcome.error} (restore dicoba)")
        }

        // 4) tunggu network kembali.
        setPhase(Phase.WAITING_ONLINE, seq, "menunggu koneksi kembali")
        val online = awaitNetworkBack(cfg.airplaneSettleOffSec * 1000L + 30_000L)
        if (!online) {
            return failResult(r, "network belum kembali ${cfg.airplaneSettleOffSec}s+30s setelah OFF")
        }
        // v1.16.1: anti-bounce — koneksi "validasi" pertama setelah radio
        // nyala sering masih handover (IP lama terbaca beberapa detik).
        delay(3_000L)
        delay(cfg.airplaneSettleOffSec * 1000L)

        // 5) verifikasi IP — v1.16.1: retry baca IP (echo HTTP pertama
        // setelah handover kadang gagal/time-out → IP null → "tidak berubah"
        // palsu). 3 percobaan beri jeda 2s.
        setPhase(Phase.VERIFYING_IP, seq, "verifikasi IP baru")
        ipGuard.onIpRotated()
        var ipAfter = readPublicIpSafe()
        var changed = ipAfter != null && ipAfter != ipBefore
        var attempts = 0
        while (!changed && ipAfter == null && attempts < 2) {
            delay(2_000L)
            ipAfter = readPublicIpSafe()
            changed = ipAfter != null && ipAfter != ipBefore
            attempts++
        }
        val manualOnly = chain.all { it.method == AirplaneMethod.MANUAL }
        r = r.copy(
            finishedAtMs = System.currentTimeMillis(), ipAfter = ipAfter,
            ok = if (manualOnly) true else changed,
            error = if (changed || manualOnly) null
            else "IP tidak berubah (${ipBefore ?: "?"} → ${ipAfter ?: "?"})",
        )
        if (r.ok) {
            setPhase(Phase.DONE, seq, "IP ${ipBefore ?: "?"} → ${ipAfter ?: "?"} ✓")
            LogHub.ok("airplane[$seq]: rotasi selesai — IP ${ipBefore ?: "?"} → ${ipAfter ?: "?"} (${chain.last().method.name})")
        } else {
            setPhase(Phase.FAILED, seq, "IP tidak berubah")
            LogHub.warn("airplane[$seq]: siklus selesai tapi IP tidak berubah (${ipBefore} → ${ipAfter})")
        }
        return r
    }

    /** Terapkan ON/OFF via chain: coba transport berikutnya bila gagal. */
    private suspend fun applyWithRetry(
        chain: List<AirplaneTransport>,
        on: Boolean,
        cfg: AppSettings.Snapshot,
    ): AirplaneTransport.ApplyOutcome {
        var last: AirplaneTransport.ApplyOutcome? = null
        for (t in chain) {
            if (!t.probe()) continue
            val attempts = 1 + cfg.airplaneRetryMax.coerceAtLeast(0)
            for (a in 1..attempts) {
                val out = t.apply(on, cfg.airplaneOpTimeoutSec * 1000L / 2)
                if (out.success) {
                    LogHub.info("airplane: ${if (on) "ON" else "OFF"} via ${t.method.name}" +
                        (if (out.noOp) " (no-op — state sudah sesuai)" else "") +
                        (if (a > 1) " [percobaan $a]" else ""))
                    return out
                }
                last = out
                LogHub.fail("airplane: ${t.method.name} ${if (on) "ON" else "OFF"} gagal " +
                    "(${a}/${attempts}): ${out.error}")
                if (a < attempts) delay(400)
            }
        }
        return last ?: AirplaneTransport.ApplyOutcome(
            false, AirplaneState.UNKNOWN, "NONE",
            "tidak ada transport tersedia (root tidak ada, a11y belum aktif, manual timeout?)",
        )
    }

    /** Best-effort OFF bila state masih ON (dipakai pada kegagalan/cancel). */
    private suspend fun restoreOffBestEffort(chain: List<AirplaneTransport>, seq: Int) {
        val t = chain.firstOrNull { it.probe() } ?: chain.firstOrNull() ?: return
        val now = t.currentState()
        if (now != AirplaneState.ON) return
        setPhase(Phase.RESTORING, seq, "memulihkan OFF setelah kegagalan")
        withContext(NonCancellable) {
            try {
                val out = t.apply(false, 15_000)
                LogHub.warn("airplane[$seq]: restore OFF ${if (out.success) "OK" else "GAGAL (${out.error})"}")
            } catch (e: Exception) {
                LogHub.fail("airplane[$seq]: restore OFF exception: ${e.message}")
            }
        }
    }

    // ================= Chain / state helpers =================

    /**
     * Resolusi chain dari label metode. Bila transport override (unit test)
     * disediakan, chain dibangun HANYA dari transport override tsb (tidak
     * dibuat transport Android nyata) supaya test deterministik.
     *  - "adb_root"/"root"  → [root] bila tersedia.
     *  - "accessibility"/"a11y" → [a11y] bila tersedia.
     *  - "manual" → [manual].
     *  - "auto" → urutan ketersediaan: root?, a11y?, manual (bila ada di
     *    override list; pada Android asli manual selalu dibuat).
     */
    private suspend fun resolveChain(label: String): List<AirplaneTransport> {
        val ov = transports
        if (ov != null) {
            val rootOk = ov.any { it.method == AirplaneMethod.ROOT && it.probe() }
            val a11yOk = ov.any { it.method == AirplaneMethod.ACCESSIBILITY && it.probe() }
            val manual = ov.firstOrNull { it.method == AirplaneMethod.MANUAL && it.probe() }
            updateAvailability(rootOk, a11yOk)
            return when (label) {
                "adb_root", "adb", "root" -> ov.filter { it.method == AirplaneMethod.ROOT && it.probe() }
                "accessibility", "a11y" -> ov.filter { it.method == AirplaneMethod.ACCESSIBILITY && it.probe() }
                "manual" -> listOfNotNull(manual)
                "auto" -> buildList {
                    if (rootOk) add(ov.first { it.method == AirplaneMethod.ROOT && it.probe() })
                    if (a11yOk) add(ov.first { it.method == AirplaneMethod.ACCESSIBILITY && it.probe() })
                    if (manual != null) add(manual)
                }
                else -> emptyList()
            }
        }
        val rootOk = rootT.probe()
        val a11yOk = a11yT.probe()
        updateAvailability(rootOk, a11yOk)
        return when (label) {
            "adb_root", "adb", "root" -> {
                if (rootOk) listOf(rootT) else emptyList()
            }
            "accessibility", "a11y" -> {
                if (a11yOk) listOf(a11yT) else emptyList()
            }
            "manual" -> listOf(manualT)
            "auto" -> buildList {
                if (rootOk) add(rootT)
                if (a11yOk) add(a11yT)
                add(manualT) // manual selalu tersedia di Android
            }
            else -> {
                LogHub.warn("airplane: metode tidak dikenal \"$label\" — pakai manual")
                listOf(manualT)
            }
        }
    }

    private fun manualInChain(chain: List<AirplaneTransport>): Boolean =
        chain.any { it.method == AirplaneMethod.MANUAL }

    private fun updateAvailability(rootOk: Boolean, a11yOk: Boolean) {
        pushState(_state.value.copy(available = mapOf(
            AirplaneMethod.ROOT to rootOk,
            AirplaneMethod.ACCESSIBILITY to a11yOk,
            AirplaneMethod.MANUAL to true,
        )))
    }

    private fun setPhase(p: Phase, seq: Int, note: String) {
        pushState(_state.value.copy(phase = p))
        phaseLog += "${p.name}: $note"
        LogHub.info("airplane[$seq] fase ${p.name} — $note")
    }

    private fun failResult(r: Rotation, error: String): Rotation {
        LogHub.fail("airplane[${r.seq}]: $error")
        notifyRootFailureIfNeeded(error)
        return r.copy(finishedAtMs = System.currentTimeMillis(), ok = false, error = error,
            phases = phaseLog.toList())
    }

    private fun finishState(r: Rotation) {
        val lastOk = r.ok
        if (!lastOk) r.error?.let { notifyRootFailureIfNeeded(it) }
        pushState(_state.value.copy(
            rotating = false,
            waitingManual = false,
            manualInstruction = null,
            phase = if (lastOk) Phase.DONE else Phase.FAILED,
            rotations = (_state.value.rotations + r).takeLast(20),
            lastRotation = r,
            ipNow = r.ipAfter ?: _state.value.ipNow,
            airplaneNow = currentStateSafe(),
            lastError = r.error,
        ))
    }

    /**
     * v1.17: error rotasi yang menyebut infrastruktur metode (root/su atau
     * a11y) → notifikasi KRITIKAL sekali per 10 menit (dedup static) supaya
     * user tahu rotasi diam-diam gagal jalan (rotasi nyaman gagal senyap).
     * Pattern mirror notifyManualInstruction — try/catch, tidak kritikal.
     */
    private fun notifyRootFailureIfNeeded(error: String?) {
        val e = error?.lowercase() ?: return
        val infrastructure = e.contains("tidak tersedia") || e.contains("root") ||
            e.contains("su") || e.contains("a11y") || e.contains("accessibility")
        if (!infrastructure) return
        val now = System.currentTimeMillis()
        synchronized(NotifyGate) {
            if (now - lastRootFailureNotifyAtMs < ROOT_FAILURE_NOTIFY_DEDUP_MS) return
            lastRootFailureNotifyAtMs = now
        }
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            val n = com.flop.airdrop.service.Notifications.criticalNotification(
                appContext,
                "Rotasi IP mode pesawat gagal — cek metode",
                "Rotasi gagal: ${error.take(160)} — buka Settings (Mode Pesawat), " +
                    "cek grant root (su) / service a11y, lalu tes kembali.",
            )
            nm.notify(3006, n)
        } catch (_: Exception) {
            // notifikasi tidak kritikal
        }
    }

    /** Dedup statis 10 menit — dipakai SEMUA instance rotator. */
    private object NotifyGate {
        @Volatile var lastRootFailureNotifyAtMs: Long = 0L
    }
    // v1.17 fix: var delegasi read+write — assignment di notifyRootFailure
    // // gagal kompilasi bila getter-only (val get()). (f2)
    private var lastRootFailureNotifyAtMs
        get() = NotifyGate.lastRootFailureNotifyAtMs
        set(value) { NotifyGate.lastRootFailureNotifyAtMs = value }
    private val ROOT_FAILURE_NOTIFY_DEDUP_MS = 10 * 60_000L

    private fun pushState(s: RotatorState) {
        _state.value = s.copy(airplaneNow = currentStateSafe())
    }

    private fun currentStateSafe(): AirplaneState = try {
        RootShellTransport.readGlobalAirplane(appContext)
    } catch (e: Exception) {
        AirplaneState.UNKNOWN
    }

    private suspend fun readPublicIpSafe(): String? = try {
        ipGuard.currentIp(force = true)
    } catch (e: Exception) {
        null
    }

    private fun tooManyRecentRotations(cfg: AppSettings.Snapshot): Boolean {
        if (cfg.airplaneMaxRotationsPerHour <= 0) return false
        val hourAgo = System.currentTimeMillis() - 3_600_000L
        return _state.value.rotations.count { it.startedAtMs > hourAgo } >= cfg.airplaneMaxRotationsPerHour
    }

    private suspend fun awaitNetworkBack(timeoutMs: Long): Boolean {
        val check: () -> Boolean = onlineCheck ?: {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            if (cm == null) {
                LogHub.warn("airplane: ConnectivityManager tidak tersedia — anggap online")
                true
            } else {
                isOnline(cm)
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return true
            delay(500)
        }
        return check()
    }

    /**
     * v1.16.1: tunggu RADIO benar-benar mati (koneksi data putus) setelah
     * pesawat ON. Polling singkat; return false bila masih online setelah
     * [timeoutMs] — indikasi flag berubah tanpa radio ikut (toggle palsu).
     */
    private suspend fun awaitNetworkDown(timeoutMs: Long): Boolean {
        val check: () -> Boolean = onlineCheck ?: {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            if (cm == null) {
                true // cm null → tak bisa deteksi; anggap down agar tak blokir
            } else {
                isOnline(cm)
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!check()) return true // sudah putus → radio benar mati
            delay(500)
        }
        return false // masih online → flag saja berubah, radio tidak
    }

    private fun isOnline(cm: android.net.ConnectivityManager?): Boolean = try {
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (e: Exception) {
        false
    }

    private fun notifyManualInstruction(title: String, text: String) {
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            val n = com.flop.airdrop.service.Notifications.statusNotification(appContext, title, text)
            nm.notify(3004, n)
        } catch (e: Exception) {
            // notifikasi tidak kritikal
        }
    }

    // ================= API publik lain (UI / PermissionsPane) =================

    /**
     * Tes ringan: ON → verifikasi → OFF → verifikasi (tanpa rotasi IP penuh;
     * tanpa barrier lease — dipakai tombol Tes di Settings supaya user bisa
     * membuktikan metode bekerja tanpa menunggu tugas network). Tetap
     * single-flight lewat opMutex + memakai chain metode pilihan user.
     * Return pasangan (hasil ON, hasil OFF) — dipakai UI menampilkan detail.
     */
    suspend fun testToggle(reason: String): Pair<AirplaneTransport.ApplyOutcome, AirplaneTransport.ApplyOutcome> =
        opMutex.withLock {
            val cfg = settings.snapshot()
            val chain = resolveChain(cfg.airplaneMethod.lowercase().trim())
            val seq = seqCounter.incrementAndGet()
            LogHub.info("airplane[$seq] TES: ON→OFF ringan ($reason)")
            val onOut = applyWithRetry(chain, true, cfg)
            var offOut = onOut
            if (onOut.success) {
                delay(1000)
                offOut = applyWithRetry(chain, false, cfg)
            }
            val okBoth = onOut.success && offOut.success
            if (okBoth) {
                LogHub.ok("airplane[$seq] TES OK — ON ${onOut.stateAfter.name} lalu OFF ${offOut.stateAfter.name}")
            } else {
                LogHub.fail("airplane[$seq] TES GAGAL — ON:${onOut.error ?: (if (onOut.success) "ok" else "?")}" +
                    " OFF:${offOut.error ?: (if (offOut.success) "ok" else "?")}")
            }
            pushState(_state.value.copy(
                airplaneNow = currentStateSafe(),
                lastError = if (okBoth) null else "tes: ON=${onOut.error ?: "ok"} OFF=${offOut.error ?: "ok"}",
            ))
            onOut to offOut
        }

    /** a11y real (bukan fake) punya method tambahan serviceEnabledInSettings. */
    private fun a11yAsReal(): AccessibilityTransport? = a11yT as? AccessibilityTransport

    /** Status a11y live: enabled di Settings (sumber sistem, bukan asumsi). */
    fun isA11yAvailable(): Boolean = try {
        a11yAsReal()?.serviceEnabledInSettings()
            ?: com.flop.airdrop.service.AirplaneAccessibilityService.isEnabled(appContext)
    } catch (e: Exception) {
        false
    }

    /** Status root (probe nyata `su -c true`; cache). */
    suspend fun isRootAvailable(): Boolean = rootT.probe()

    /**
     * v1.17: reset cache probe root (DENIED ber-TTL 30s / AVAILABLE) —
     * dipakai AirplanePane saat user memilih chip "Root (su)" setelah
     * meng-grant Magisk: probe ulang SEKARANG tanpa menunggu TTL.
     * No-op aman bila transport root bukan RootShellTransport (fake test).
     */
    fun resetRootProbe() {
        (rootT as? RootShellTransport)?.resetProbe()
    }

    /** Buka Settings Android > Accessibility (user mengaktifkan sendiri). */
    fun openAccessibilitySettings() {
        try {
            appContext.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            LogHub.fail("buka accessibility settings: ${e.message}")
        }
    }

    /** Buka pengaturan Mode Pesawat (helper manual). */
    fun openAirplaneSettings() {
        val intent = try {
            Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } catch (e: Exception) {
            null
        } ?: return
        try {
            appContext.startActivity(intent)
        } catch (e: Exception) {
            try {
                appContext.startActivity(
                    Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) {
                LogHub.fail("buka airplane settings: ${e.message}")
            }
        }
    }

    /** Deskripsi semua transport + lease — dipakai pane Diagnostics. */
    fun describeAll(): List<String> = listOf(
        rootT.describe(),
        a11yT.describe(),
        manualT.describe(),
        "Lease network: ${lease.snapshot()}",
    )
}
