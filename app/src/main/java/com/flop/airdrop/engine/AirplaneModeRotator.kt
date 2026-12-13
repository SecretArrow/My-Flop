package com.flop.airdrop.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * AIRPLANE MODE ROTATOR — ganti IP dengan on/off Mode Pesawat (fitur on/off
 * di Settings; metode: ADB root / Accessibility / manual oleh pengguna /
 * "auto" — di-resolve saat rotasi: root bila ada, lalu a11y bila aktif,
 * else manual).
 * Service a11y-nya sendiri ada di service/AirplaneAccessibilityService.kt.
 */
class AirplaneModeRotator(
    private val appContext: Context,
    private val settings: AppSettings,
    private val network: com.flop.airdrop.network.FlopNetwork,
    private val ipGuard: IpGuard,
    private val scope: CoroutineScope,
) {

    enum class Method {
        ADB_ROOT, ACCESSIBILITY, MANUAL;

        /** Label tampilan untuk UI (Indonesia). */
        fun displayName(): String = when (this) {
            ADB_ROOT -> "Root (su)"
            ACCESSIBILITY -> "Accessibility"
            MANUAL -> "Manual"
        }
    }

    data class Rotation(
        val seq: Int,
        val reason: String,       // wallet/task yang minta
        val startedAtMs: Long,
        val finishedAtMs: Long? = null,
        val ipBefore: String? = null,
        val ipAfter: String? = null,
        val ok: Boolean = false,
        val methodUsed: String = "",
        val error: String? = null,
    )

    data class RotatorState(
        val enabled: Boolean = false,
        val method: Method = Method.MANUAL,
        val rotating: Boolean = false,
        val waitingManual: Boolean = false,
        val rotations: List<Rotation> = emptyList(),
        val lastRotation: Rotation? = null,
        val ipNow: String? = null,
        /** Banner instruksi untuk UI (mode MANUAL): "Mode Pesawat ON sekarang…" */
        val manualInstruction: String? = null,
    )

    private val _state = MutableStateFlow(RotatorState())
    val state: StateFlow<RotatorState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val seqCounter = java.util.concurrent.atomic.AtomicInteger(0)

    companion object {
        /** Tunggu setelah pesawat ON (network benar-benar putus). */
        const val SETTLE_ON_MS = 6_000L
        /** Tunggu setelah pesawat OFF (network nyala + IP baru terbit). */
        const val SETTLE_OFF_MS = 12_000L
        /** Timeout menunggu user manual toggle (menit). */
        const val MANUAL_TIMEOUT_MS = 3 * 60_000L
        /** Settling IP-check attempts. */
        const val IP_VERIFY_TRIES = 10
    }

    // ================= Eksekusi rotasi =================

    /**
     * Satu siklus penuh: ON → tunggu → OFF → tunggu → verifikasi IP baru.
     * Return Rotation (sukses bila IP berubah ATAU metode manual selesai).
     */
    suspend fun rotateOnce(reason: String): Rotation = mutex.withLock {
        val cfg = settings.snapshot()
        // Parsing metode dari konfigurasi (string) — "auto" di-resolve saat runtime:
        // root bila tersedia, lalu accessibility bila service aktif, kalau tidak manual.
        val rawMethod = cfg.airplaneMethod.lowercase().trim()
        val method: Method
        val methodUsedLabel: String
        when (rawMethod) {
            "adb_root", "adb", "root" -> { method = Method.ADB_ROOT; methodUsedLabel = Method.ADB_ROOT.name }
            "accessibility", "a11y" -> { method = Method.ACCESSIBILITY; methodUsedLabel = Method.ACCESSIBILITY.name }
            "manual" -> { method = Method.MANUAL; methodUsedLabel = Method.MANUAL.name }
            "auto" -> {
                method = resolveAutoMethod()
                methodUsedLabel = "AUTO→${method.name}"
                LogHub.info("airplane: metode auto di-resolve → ${method.name}")
            }
            else -> {
                method = Method.MANUAL
                methodUsedLabel = "MANUAL"
                LogHub.warn("airplane: metode tidak dikenal \"$rawMethod\" — fallback manual")
            }
        }
        val seq = seqCounter.incrementAndGet()
        val ipBefore = ipGuard.currentIp(force = true)
        var r = Rotation(seq, reason, System.currentTimeMillis(), ipBefore = ipBefore, methodUsed = methodUsedLabel)

        LogHub.info("airplane[$seq]: mulai rotasi — alasan: $reason (metode $method)")

        if (method == Method.MANUAL) {
            // --- MANUAL: minta user toggle, tunggu online kembali ---
            _state.value = _state.value.copy(
                rotating = true, waitingManual = true,
                manualInstruction = "MODE PESAWAT: ON-kan sekarang, tunggu 5 detik, lalu OFF-kan. App lanjut otomatis setelah online.",
            )
            notifyManualInstruction("Mode Pesawat diperlukan",
                "Untuk tugas: $reason.\nNyalakan Mode Pesawat, tunggu ±5 detik, matikan. App mendeteksi otomatis.")
            try {
                val back = awaitNetworkBack(MANUAL_TIMEOUT_MS)
                if (back) {
                    ipGuard.onIpRotated()
                    val ipAfter = ipGuard.currentIp(force = true)
                    r = r.copy(finishedAtMs = System.currentTimeMillis(), ipAfter = ipAfter, ok = true)
                    LogHub.ok("airplane[$seq]: manual selesai — IP ${ipBefore ?: "?"} → ${ipAfter ?: "?"}")
                } else {
                    r = r.copy(finishedAtMs = System.currentTimeMillis(), ok = false,
                        error = "timeout menunggu manual toggle")
                    LogHub.fail("airplane[$seq]: user tidak menyelesaikan toggle (timeout)")
                }
            } finally {
                _state.value = _state.value.copy(
                    rotating = false, waitingManual = false, manualInstruction = null)
            }
        } else {
            // --- ADB_ROOT / ACCESSIBILITY: app melakukan toggle sendiri ---
            _state.value = _state.value.copy(rotating = true, waitingManual = false)
            try {
                // batas rotasi per jam
                if (tooManyRecentRotations(cfg)) {
                    r = r.copy(finishedAtMs = System.currentTimeMillis(), ok = false,
                        error = "batas ${cfg.airplaneMaxRotationsPerHour}/jam tercapai")
                    LogHub.warn("airplane[$seq]: skip — batas per jam tercapai")
                } else {
                    val toggled = when (method) {
                        Method.ADB_ROOT -> toggleAdbRoot(true)
                        Method.ACCESSIBILITY -> toggleAccessibility(true)
                        else -> false
                    }
                    if (!toggled) {
                        r = r.copy(finishedAtMs = System.currentTimeMillis(), ok = false,
                            error = "toggle ON gagal (metode ${method.name} tidak tersedia?)")
                        LogHub.fail("airplane[$seq]: toggle ON gagal — fallback manual?")
                    } else {
                        delay(SETTLE_ON_MS)
                        val off = when (method) {
                            Method.ADB_ROOT -> toggleAdbRoot(false)
                            Method.ACCESSIBILITY -> toggleAccessibility(false)
                            else -> false
                        }
                        if (!off) {
                            r = r.copy(finishedAtMs = System.currentTimeMillis(), ok = false,
                                error = "toggle OFF gagal — IP mungkin tidak berubah")
                            LogHub.fail("airplane[$seq]: toggle OFF gagal")
                        } else {
                            // tunggu network kembali
                            awaitNetworkBack(30_000L)
                            delay(SETTLE_OFF_MS)
                            ipGuard.onIpRotated()
                            val ipAfter = ipGuard.currentIp(force = true)
                            val changed = ipAfter != null && ipAfter != ipBefore
                            r = r.copy(finishedAtMs = System.currentTimeMillis(),
                                ipAfter = ipAfter, ok = changed,
                                error = if (changed) null else "IP tidak berubah (${ipBefore} → $ipAfter)")
                            if (changed) LogHub.ok("airplane[$seq]: IP $ipBefore → $ipAfter ✓")
                            else LogHub.warn("airplane[$seq]: IP TIDAK berubah ($ipBefore → $ipAfter)")
                        }
                    }
                }
            } finally {
                _state.value = _state.value.copy(rotating = false, waitingManual = false)
            }
        }

        _state.value = _state.value.copy(
            rotations = (_state.value.rotations + r).takeLast(20),
            lastRotation = r,
            ipNow = r.ipAfter ?: _state.value.ipNow,
        )
        return r
    }

    // ================= Metode toggle =================

    /** ADB/root: `su -c settings put global airplane_mode_on X` + broadcast. */
    private fun toggleAdbRoot(on: Boolean): Boolean = try {
        val v = if (on) "1" else "0"
        val cmds = listOf(
            arrayOf("su", "-c", "settings put global airplane_mode_on $v"),
            arrayOf("su", "-c", "am broadcast -a android.intent.action.AIRPLANE_MODE " +
                "--ez state ${if (on) "true" else "false"}"),
        )
        var ok = false
        for (cmd in cmds) {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().decodeToString().trim()
            p.waitFor()
            if (p.exitValue() == 0) ok = true
            LogHub.info("airplane adb: `${cmd.joinToString(" ").takeLast(60)}` → exit ${p.exitValue()} $out".take(140))
        }
        ok
    } catch (e: Exception) {
        LogHub.fail("airplane adb root: ${e.message}")
        false
    }

    /** Accessibility: buka quick settings lalu dispatch gesture tap. */
    private suspend fun toggleAccessibility(on: Boolean): Boolean {
        val svc = com.flop.airdrop.service.AirplaneAccessibilityService.instance ?: run {
            LogHub.warn("airplane a11y: service belum aktif — aktifkan di Settings Android > Accessibility")
            return false
        }
        return try {
            // 1) buka panel quick settings (global action)
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            delay(1200)
            // 2) gesture tap pada koordinat ikon pesawat — default perkiraan
            //    baris pertama quick settings; user bisa kalibrasi via settings.
            val cfg = settings.snapshot()
            val x = cfg.airplaneTileX
            val y = cfg.airplaneTileY
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()); lineTo(x.toFloat() + 2f, y.toFloat() + 2f) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 48))
                .build()
            val dispatched = svc.dispatchGesture(gesture, null, null)
            delay(600)
            // 3) tutup panel (back)
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            dispatched
        } catch (e: Exception) {
            LogHub.fail("airplane a11y gesture: ${e.message}")
            false
        }
    }

    // ================= Helpers =================

    /**
     * Deteksi ketersediaan root — pendekatan file-exists (cepat, non-blocking,
     * aman dipanggil dari UI thread): binary su harus ada di salah satu lokasi
     * standar. Tidak menjamin su bisa memberi grant (itu baru terlihat saat
     * eksekusi), tapi cukup untuk indikator ketersediaan di UI.
     */
    fun isRootAvailable(): Boolean = try {
        File("/system/bin/su").exists() ||
            File("/system/xbin/su").exists() ||
            File("/sbin/su").exists() ||
            File("/system/sbin/su").exists()
    } catch (e: Exception) {
        false
    }

    /**
     * Deteksi service accessibility toggle pesawat aktif/tidak — diteruskan ke
     * [com.flop.airdrop.service.AirplaneAccessibilityService.isEnabled].
     */
    fun isA11yAvailable(context: Context): Boolean = try {
        com.flop.airdrop.service.AirplaneAccessibilityService.isEnabled(context)
    } catch (e: Exception) {
        false
    }

    /**
     * Resolve "auto" → metode nyata saat runtime: root bila binary su ada,
     * lain accessibility bila service live, else manual. Urutan: root paling
     * andal (tanpa UI), lalu a11y, terakhir manual oleh user.
     */
    private fun resolveAutoMethod(): Method {
        if (isRootAvailable()) return Method.ADB_ROOT
        if (com.flop.airdrop.service.AirplaneAccessibilityService.instance != null) return Method.ACCESSIBILITY
        return Method.MANUAL
    }

    private suspend fun awaitNetworkBack(timeoutMs: Long): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val deadline = System.currentTimeMillis() + timeoutMs
        // tunggu offline dulu (bila sangat cepat, lewati)
        var sawOffline = false
        while (System.currentTimeMillis() < deadline) {
            val online = isOnline(cm)
            if (!online) sawOffline = true
            if (sawOffline && online) return true
            if (online && !sawOffline) {
                // mungkin belum sempat offline — anggap online OK untuk manual mode
                if (timeoutMs > 60_000) return true
            }
            delay(1000)
        }
        return isOnline(cm)
    }

    private fun isOnline(cm: ConnectivityManager): Boolean = try {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (e: Exception) {
        true
    }

    private fun tooManyRecentRotations(cfg: AppSettings.Snapshot): Boolean {
        if (cfg.airplaneMaxRotationsPerHour <= 0) return false
        val hourAgo = System.currentTimeMillis() - 3_600_000L
        return _state.value.rotations.count { it.startedAtMs > hourAgo } >= cfg.airplaneMaxRotationsPerHour
    }

    private fun notifyManualInstruction(title: String, text: String) {
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            val n = com.flop.airdrop.service.Notifications.statusNotification(appContext, title, text)
            nm.notify(3004, n)
        } catch (e: Exception) {
            // notification tidak kritikal
        }
    }

    /** Buka halaman Accessibility Android untuk mengaktifkan service (UI helper). */
    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }

    /** Buka pengaturan airplane mode (manual helper). */
    fun openAirplaneSettings() {
        try {
            val intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        } catch (e: Exception) {
            // fallback wireless settings
            val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
    }
}
