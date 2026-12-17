package com.flop.airdrop.engine

import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.delay

/**
 * v1.9 — TRANSPORT LAYER MODE PESAWAT.
 *
 * Satu transport = satu metode nyata mengubah/deteksi Mode Pesawat di perangkat:
 *  - [RootShellTransport]     : shell berprivilese (su) — `cmd connectivity
 *                              airplane-mode on|off` (API 33+) atau varian
 *                              legacy `settings put global` + broadcast (pre-33).
 *  - [AccessibilityTransport] : memakai service a11y yang diaktifkan user —
 *                              mencari node tile "Airplane mode" di Quick
 *                              Settings (multi-bahasa) lalu tap node-nya;
 *                              bukan koordinat buta.
 *  - [ManualTransport]        : app tidak menyentuh state; membuka pengaturan
 *                              + notifikasi, menunggu user; verifikasi state.
 *
 * Kontrak SEMUA transport (termasuk fake di unit test):
 *  - [probe]       : bisa dipakai SEKARANG? (root grant nyata / service live /
 *                    manual selalu true). Tidak boleh bohong.
 *  - [currentState]: ON/OFF/UNKNOWN dari Settings.Global — sumber tepercaya.
 *  - [apply]       : minta ON/OFF; HARUS memverifikasi state akhir via
 *                    [verifyStateAfter]; tak boleh asumsi sukses dari exit code
 *                    atau dari "gesture terkirim".
 *  - [describe]    : satu baris diagnostik untuk pane Diagnostics.
 *
 * Semua transport tidak membaca/menyimpan data selain state pesawat.
 */
interface AirplaneTransport {
    val method: AirplaneMethod
    suspend fun probe(): Boolean
    fun currentState(): AirplaneState
    suspend fun apply(on: Boolean, opTimeoutMs: Long): ApplyOutcome
    fun describe(): String

    data class ApplyOutcome(
        val success: Boolean,
        val stateAfter: AirplaneState,
        val method: String,
        val error: String? = null,
        val noOp: Boolean = false,
    )
}

enum class AirplaneState { ON, OFF, UNKNOWN }

enum class AirplaneMethod {
    ROOT, ACCESSIBILITY, MANUAL;
    fun displayName(): String = when (this) {
        ROOT -> "Root (su)"
        ACCESSIBILITY -> "Accessibility"
        MANUAL -> "Manual"
    }
}

/**
 * Polling hingga state pesawat terbaca = target (dari Settings.Global) atau
 * timeout. Return state terakhir yang terbaca — caller membandingkan sendiri.
 */
suspend fun verifyStateAfter(
    target: AirplaneState,
    timeoutMs: Long,
    readState: () -> AirplaneState,
): AirplaneState {
    var last = readState()
    if (last == target) return last
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0)
    while (System.currentTimeMillis() < deadline) {
        delay(200)
        last = readState()
        if (last == target) return last
    }
    return last
}

// ============================================================
// ROOT / ADB
// ============================================================

/**
 * Transport root via `su -c`.
 *
 * Probe menjalankan `su -c true`: exit 0 = grant root NYATA (bukan sekadar
 * binary ada). Hasil dicache; [resetProbe] memaksa cek ulang (diagnostics).
 *
 * Apply menjalankan perintah sesuai SDK (lihat [rootCommands]) lalu
 * memverifikasi state dari Settings.Global — exit code 0 tidak dipercaya
 * (daemon su bisa exit 0 walau perintah ditolak; hanya state nyata bukti).
 */
class RootShellTransport(private val appContext: Context) : AirplaneTransport {

    override val method: AirplaneMethod = AirplaneMethod.ROOT

    private var rootState: RootState = RootState.UNKNOWN
    private enum class RootState { UNKNOWN, AVAILABLE, DENIED }

    override suspend fun probe(): Boolean {
        // v1.19.2: varian LITE — tanpa fitur root/su. JANGAN eksekusi binary
        // `su` sama sekali (probe pun tidak) — transport ini selalu unavailable.
        if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
            rootState = RootState.DENIED
            return false
        }
        val now = System.currentTimeMillis()
        when (rootState) {
            RootState.AVAILABLE -> return true
            // v1.17: DENIED ber-TTL — grant Magisk belakangan terdeteksi tanpa
            // restart app (dulu DENIED tercache selamanya). Belum lewat TTL →
            // jangan spam `su` (popup grant tiap probe mengecewakan user).
            RootState.DENIED ->
                if (!deniedCacheExpired(rootState.name, lastProbeAtMs, now)) return false
            RootState.UNKNOWN -> {}
        }
        lastProbeAtMs = now
        rootState = if (ShellUtil.exec(listOf("su", "-c", "true"), PROBE_TIMEOUT_MS).exit == 0) {
            RootState.AVAILABLE
        } else {
            RootState.DENIED
        }
        return rootState == RootState.AVAILABLE
    }

    /** v1.17: timestamp probe terakhir (untuk TTL cache DENIED). */
    @Volatile private var lastProbeAtMs: Long = 0L

    /** Paksa cek ulang (diagnostics / setelah user meng-grant root). */
    fun resetProbe() {
        rootState = RootState.UNKNOWN
        lastProbeAtMs = 0L
    }

    override fun currentState(): AirplaneState = readGlobalAirplane(appContext)

    override suspend fun apply(on: Boolean, opTimeoutMs: Long): AirplaneTransport.ApplyOutcome {
        val target = if (on) AirplaneState.ON else AirplaneState.OFF
        val before = currentState()
        if (before == target) {
            return AirplaneTransport.ApplyOutcome(true, before, method.name, noOp = true)
        }
        if (!probe()) {
            return AirplaneTransport.ApplyOutcome(
                false, before, method.name,
                "root tidak tersedia (su tidak ada / grant ditolak)",
            )
        }
        var lastError: String? = null
        // v1.16.1: STOP di perintah PERTAMA yang benar-benar mengubah state.
        // Sebelumnya ketiga varian dijalankan berurutan; `settings put global`
        // SETELAH `cmd connectivity` hanya menimpa flag tanpa toggle radio
        // sungguhan → state ON terbaca tapi radio/IP tidak berubah → IP
        // verifikasi gagal → wallet di-SKIP "IP tidak berubah".
        for (cmd in rootCommands(on)) {
            val r = ShellUtil.exec(cmd, minOf(opTimeoutMs, 10_000))
            if (r.exit != 0) {
                lastError = "`${r.cmd}` exit=${r.exit}: ${r.out.take(120)}"
                LogHub.fail("airplane root: $lastError")
                continue
            }
            // exit 0 — cek apakah state BENAR berubah sebelum perintah lanjutan;
            // bila ya, jangan jalankan varian lain (bisa membalik efek radio).
            val mid = currentState()
            if (mid == target) {
                return AirplaneTransport.ApplyOutcome(true, mid, method.name)
            }
        }
        val after = verifyStateAfter(target, minOf(opTimeoutMs, 8_000)) { currentState() }
        return if (after == target) {
            AirplaneTransport.ApplyOutcome(true, after, method.name)
        } else {
            AirplaneTransport.ApplyOutcome(
                false, after, method.name,
                lastError ?: "state tetap ${after.name} setelah perintah (su exit 0 tapi tak berwenang?)",
            )
        }
    }

    override fun describe(): String {
        // v1.19.2: varian lite — transport root tidak tersedia by design.
        if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
            return "Root: tidak tersedia (varian Lite — tanpa fitur root/su) — pesawat ${currentState().name}"
        }
        val s = when (rootState) {
            RootState.UNKNOWN -> "belum dicek"
            RootState.AVAILABLE -> "tersedia (grant su OK)"
            RootState.DENIED -> "tidak tersedia (su ditolak/tidak ada)"
        }
        return "Root: $s — pesawat ${currentState().name}"
    }

    companion object {

        /**
         * v1.17: timeout eksekusi probe `su -c true` — popup grant Magisk
         * butuh waktu dijawab user; 5s lama terlalu pendek (probe timeout
         * dibaca DENIED palsu saat user masih berpikir) → naik ke 15s.
         */
        const val PROBE_TIMEOUT_MS: Long = 15_000L

        /** v1.17: TTL cache DENIED — 30s (bukan permanen). */
        const val DENIED_TTL_MS: Long = 30_000L

        /**
         * Murni (diuji unit): cache DENIED layak di-probe ulang?
         *  - state DENIED + (now - lastProbeAtMs) >= ttl → true (probe ulang).
         *  - AVAILABLE → selalu false (cache stabil — tidak pernah kedaluwarsa).
         *  - UNKNOWN → false (belum pernah di-probe — jalur probe normal,
         *    bukan "kedaluwarsa").
         */
        fun deniedCacheExpired(
            state: String,
            lastProbeAtMs: Long,
            nowMs: Long,
            ttlMs: Long = DENIED_TTL_MS,
        ): Boolean {
            if (state != "DENIED") return false
            return nowMs - lastProbeAtMs >= ttlMs
        }

        /**
         * Perintah per SDK. API 33+: `cmd connectivity airplane-mode` (cara
         * modern, tanpa broadcast terproteksi); fallback `settings put global`
         * + broadcast untuk ROM 13+ tanpa cmd itu. Pre-33: hanya varian legacy.
         * Semua dicoba berurutan — verifikasi state di apply() yang memutuskan.
         * Param [sdk] untuk unit test (default SDK perangkat).
         */
        fun rootCommands(on: Boolean, sdk: Int = Build.VERSION.SDK_INT): List<List<String>> {
            val mod = if (on) "on" else "off"
            val legacyV = if (on) "1" else "0"
            val modState = if (on) "true" else "false"
            return if (sdk >= 33) {
                listOf(
                    listOf("su", "-c", "cmd connectivity airplane-mode $mod"),
                    listOf("su", "-c", "settings put global airplane_mode_on $legacyV"),
                    listOf("su", "-c", "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $modState"),
                )
            } else {
                listOf(
                    listOf("su", "-c", "settings put global airplane_mode_on $legacyV"),
                    listOf("su", "-c", "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $modState"),
                )
            }
        }
        // Pemanggil runtime selalu memakai SDK perangkat.
        // (apply() di bawah memanggil rootCommands(on) — default param.)

        /** Baca state pesawat dari Settings.Global — sumber tepercaya tunggal. */
        fun readGlobalAirplane(context: Context): AirplaneState = try {
            if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) {
                AirplaneState.ON
            } else {
                AirplaneState.OFF
            }
        } catch (e: Exception) {
            AirplaneState.UNKNOWN
        }
    }
}

/** Eksekusi shell dengan timeout; tidak pernah melempar. */
object ShellUtil {
    data class Result(val cmd: String, val exit: Int, val out: String)

    fun exec(cmd: List<String>, timeoutMs: Long): Result = try {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString().trim()
        val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            p.destroyForcibly()
            Result(cmd.joinToString(" "), -998, "timeout ${timeoutMs}ms")
        } else {
            Result(cmd.joinToString(" "), p.exitValue(), out)
        }
    } catch (e: Exception) {
        Result(cmd.joinToString(" "), -999, e.message ?: e.javaClass.simpleName)
    }
}

// ============================================================
// ACCESSIBILITY
// ============================================================

/**
 * Transport a11y — bekerja lewat [A11yBridge] (disediakan service
 * AirplaneAccessibilityService; ditukar fake di unit test).
 *
 * Alur apply:
 *  1. state sudah = target? → no-op (jangan balik-balik).
 *  2. buka Quick Settings (global action) → poll tile pesawat muncul.
 *  3. tap pusat node tile → verifikasi state via Settings.Global.
 *  4. tutup panel QS — SELALU (sukses maupun gagal).
 * Layar terkunci / tile tak ketemu → gagal jujur dengan pesan actionable;
 * jatuh ke transport lain oleh rotator (fallback chain).
 */
class AccessibilityTransport(private val appContext: Context) : AirplaneTransport {

    override val method: AirplaneMethod = AirplaneMethod.ACCESSIBILITY

    override suspend fun probe(): Boolean = AirplaneA11yHooks.bridge() != null

    fun serviceEnabledInSettings(): Boolean =
        AirplaneA11yHooks.serviceEnabledInSettings(appContext)

    override fun currentState(): AirplaneState = RootShellTransport.readGlobalAirplane(appContext)

    override suspend fun apply(on: Boolean, opTimeoutMs: Long): AirplaneTransport.ApplyOutcome {
        val target = if (on) AirplaneState.ON else AirplaneState.OFF
        val before = currentState()
        if (before == target) {
            return AirplaneTransport.ApplyOutcome(true, before, method.name, noOp = true)
        }
        val bridge = AirplaneA11yHooks.bridge() ?: return AirplaneTransport.ApplyOutcome(
            false, before, method.name,
            "service a11y belum terhubung (aktifkan di Settings Android > Accessibility, lalu buka ulang app)",
        )
        if (!bridge.openQuickSettings()) {
            return AirplaneTransport.ApplyOutcome(
                false, before, method.name, "gagal membuka quick settings (global action)",
            )
        }
        try {
            var tile: TileSpec? = null
            val panelDeadline = System.currentTimeMillis() + minOf(opTimeoutMs, 6_000L)
            while (tile == null && System.currentTimeMillis() < panelDeadline) {
                tile = bridge.findAirplaneTile()
                if (tile == null) delay(250)
            }
            if (tile == null) {
                return AirplaneTransport.ApplyOutcome(
                    false, currentState(), method.name,
                    "tile pesawat tidak ditemukan di quick settings — layar terkunci, tile tidak di halaman pertama, atau bahasa tak dikenal",
                )
            }
            if (!bridge.tapTile(tile)) {
                return AirplaneTransport.ApplyOutcome(
                    false, currentState(), method.name,
                    "dispatchGesture ditolak/tidak didukung",
                )
            }
            val after = verifyStateAfter(target, minOf(opTimeoutMs, 8_000)) { currentState() }
            return if (after == target) {
                AirplaneTransport.ApplyOutcome(true, after, method.name)
            } else {
                AirplaneTransport.ApplyOutcome(
                    false, after, method.name,
                    "state tetap ${after.name} setelah tap tile",
                )
            }
        } finally {
            try { bridge.closePanel() } catch (_: Exception) {}
        }
    }

    override fun describe(): String {
        val enabled = AirplaneA11yHooks.serviceEnabledInSettings(appContext)
        val live = AirplaneA11yHooks.bridge() != null
        return when {
            enabled && live ->
                "Accessibility: AKTIF & TERHUBUNG — pesawat ${currentState().name}"
            enabled ->
                "Accessibility: aktif di Settings tapi belum terhubung (restart app / re-bind)"
            else ->
                "Accessibility: service belum diaktifkan di Settings Android"
        }
    }
}

/** Node tile pesawat — versi flat (tanpa class Android) supaya bisa difake. */
data class TileSpec(
    val centerX: Float,
    val centerY: Float,
    val label: String?,
)

/**
 * Bridge a11y: SATU titik interaksi transport ↔ service. Implementasi asli
 * ada di service/AirplaneAccessibilityService (mengimplement interface ini);
 * unit test menukar lewat [AirplaneA11yHooks.bridge].
 */
interface A11yBridge {
    fun openQuickSettings(): Boolean
    fun findAirplaneTile(): TileSpec?
    fun tapTile(tile: TileSpec): Boolean
    fun closePanel(): Boolean
}

/** Hooks statis transport a11y — bisa ditukar fake di unit test JVM. */
object AirplaneA11yHooks {
    var bridge: () -> A11yBridge? =
        { com.flop.airdrop.service.AirplaneAccessibilityService.instanceBridge() }
    var serviceEnabledInSettings: (Context) -> Boolean =
        { com.flop.airdrop.service.AirplaneAccessibilityService.isEnabled(it) }
}

// ============================================================
// MANUAL
// ============================================================

/**
 * Transport manual: app tidak mengubah state. Apply = notifikasi user +
 * buka pengaturan Mode Pesawat (user toggle sendiri), lalu polling state
 * hingga sesuai target atau timeout. Verifikasi tetap dari Settings.Global.
 */
class ManualTransport(
    private val appContext: Context,
    private val notifyUser: (title: String, text: String) -> Unit,
) : AirplaneTransport {

    override val method: AirplaneMethod = AirplaneMethod.MANUAL

    override suspend fun probe(): Boolean = true

    override fun currentState(): AirplaneState = RootShellTransport.readGlobalAirplane(appContext)

    override suspend fun apply(on: Boolean, opTimeoutMs: Long): AirplaneTransport.ApplyOutcome {
        val target = if (on) AirplaneState.ON else AirplaneState.OFF
        val before = currentState()
        if (before == target) {
            return AirplaneTransport.ApplyOutcome(true, before, method.name, noOp = true)
        }
        notifyUser(
            "Mode Pesawat diperlukan",
            "Aktifkan Mode Pesawat ${if (on) "ON" else "OFF"} sekarang — app mendeteksi otomatis lalu lanjut sendiri.",
        )
        val after = verifyStateAfter(target, opTimeoutMs) { currentState() }
        return if (after == target) {
            AirplaneTransport.ApplyOutcome(true, after, method.name)
        } else {
            AirplaneTransport.ApplyOutcome(
                false, after, method.name,
                "timeout menunggu toggle manual (${opTimeoutMs / 1000}s)",
            )
        }
    }

    override fun describe(): String =
        "Manual: selalu tersedia — pesawat ${currentState().name} (user toggle, app verifikasi)"
}
