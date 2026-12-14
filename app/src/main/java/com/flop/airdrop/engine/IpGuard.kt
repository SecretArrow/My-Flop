package com.flop.airdrop.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * IP-GUARD — "1 IP = 1 wallet" (fitur on/off di Settings).
 *
 * Masalah: faucet & server mengikat klaim per-IP; beberapa wallet klaim dari
 * IP sama dalam window waktu tertentu → riskan ditandai multi-account /
 * ratelimit. Fitur ini memastikan SATU IP eksternal hanya dipakai SATU wallet
 * dalam rolling window.
 *
 * Perilaku (mirror permintaan user):
 *  - Saat engine mau klaim/spend untuk wallet B dari IP yang sedang dipakai
 *    wallet A: beri PERINGATAN (log + notif) dan SKIP wallet B — jangan
 *    dikerjakan; lanjut wallet berikutnya.
 *  - IP dipetakan per wallet + timestamp; assignment kedaluwarsa setelah
 *    [staleMs] sehingga IP bisa dipakai wallet lain lagi nanti.
 *  - Mode rotasi IP (airplane) yang dipakai AirplaneModeRotator akan
 *    memanggil [releaseForRotation] agar pemetaan reset saat IP berganti.
 *
 * Persistensi: file ip_guard.json di filesDir (ringan, survive restart).
 */
class IpGuard(
    private val appContext: Context,
    private val settings: AppSettings,
    private val network: FlopNetwork,
) {

    @Serializable
    data class Assignment(
        val address: String,
        val ip: String,
        val atMs: Long,
        val task: String, // faucet | spend | refill | session | voucher
    )

    data class GuardState(
        val enabled: Boolean = false,
        val currentIp: String? = null,
        val currentWallet: String? = null,
        val currentTask: String? = null,
        val sinceMs: Long = 0,
        val blocked: List<Assignment> = emptyList(), // terakhir diblokir
        val lastBlockedReason: String? = null,
    )

    private val _state = MutableStateFlow(GuardState())
    val state: StateFlow<GuardState> = _state.asStateFlow()

    /** Hook opsional: dipanggil saat wallet diblokir (untuk notifikasi service). */
    @Volatile var onBlocked: ((address: String, reason: String?) -> Unit)? = null

    private val file = java.io.File(appContext.filesDir, "ip_guard.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val serializer = MapSerializer(String.serializer(), Assignment.serializer())
    private val mutex = Mutex()

    companion object {
        /**
         * Gate murni "guard diberlakukan?" (v1.7.1, open-for-test): guard aktif
         * bila ipGuardEnabled DAN (airplaneOnlyForGuard == false ATAU pesawat
         * aktif). Sebelumnya airplaneOnlyForGuard tersimpan + ada UI tapi tidak
         * pernah dibaca engine — kini acquire/release/statusLine memakai gate ini.
         */
        fun guardActive(cfg: AppSettings.Snapshot): Boolean =
            cfg.ipGuardEnabled && (!cfg.airplaneOnlyForGuard || cfg.airplaneEnabled)
    }

    /** Window assignment: setelah sekian ms, IP dianggap bebas untuk wallet lain. */
    private val staleMs: Long get() {
        // default 10 menit; bisa diperluas via settings nanti
        return 10 * 60 * 1000L
    }

    // ================= Persistence =================

    private fun load(): MutableMap<String, Assignment> =
        try {
            if (file.exists()) {
                json.decodeFromString(serializer, file.readText()).toMutableMap()
            } else mutableMapOf()
        } catch (e: Exception) {
            mutableMapOf()
        }

    private fun save(map: Map<String, Assignment>) {
        try {
            file.writeText(json.encodeToString(serializer, map))
        } catch (e: Exception) {
            LogHub.warn("ip-guard save: ${e.message}")
        }
    }

    // ================= Core API =================

    /** IP eksternal saat ini (via ipify, cache 20 detik). */
    @Volatile private var ipCache: Pair<Long, String>? = null
    suspend fun currentIp(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!force && ipCache != null && now - ipCache!!.first < 20_000) return ipCache!!.second
        val ip = network.fetchPublicIp() ?: return ipCache?.second
        ipCache = now to ip
        return ip
    }

    /**
     * Cek + reservasi IP untuk wallet & task. Return true = BOLEH jalan di IP
     * sekarang; false = IP sedang dipakai wallet lain → wallet ini harus SKIP
     * (peringatan sudah di-log & state.blocked diisi untuk notifikasi).
     *
     * v1.7.1: kini menghormati setting airplane_only_for_guard — bila true
     * (default) guard hanya diberlakukan saat rotasi pesawat aktif; bila
     * false, guard berlaku selalu (perilaku lama) sesuai toggle di IpGuardPane.
     */
    suspend fun acquire(walletAddress: String, task: String): Boolean = mutex.withLock {
        val cfg = settings.snapshot()
        if (!guardActive(cfg)) {
            _state.value = _state.value.copy(enabled = false)
            return true
        }
        _state.value = _state.value.copy(enabled = true)
        val ip = currentIp() ?: run {
            // IP tidak diketahui (offline?) → jangan blokir, biarkan engine keputusan
            LogHub.warn("ip-guard: IP eksternal tidak terdeteksi — lewati cek")
            return true
        }
        val map = load()
        val now = System.currentTimeMillis()

        // bersihkan assignment kedaluwarsa
        map.entries.removeAll { now - it.value.atMs > staleMs }

        val existing = map.entries.find { it.value.ip == ip }
        if (existing != null && existing.value.address != walletAddress) {
            // IP DIPAKAI WALLET LAIN → blokir + peringatan
            val b = Assignment(walletAddress, ip, now, task)
            _state.value = _state.value.copy(
                currentIp = ip,
                currentWallet = existing.value.address,
                currentTask = existing.value.task,
                sinceMs = existing.value.atMs,
                blocked = (_state.value.blocked + b).takeLast(10),
                lastBlockedReason = "IP $ip sedang dipakai wallet ${existing.value.address.take(8)}… " +
                    "(task ${existing.value.task}) — wallet ${walletAddress.take(8)}… ($task) di-SKIP",
            )
            LogHub.warn(_state.value.lastBlockedReason!!)
            save(map)
            return false
        }

        // reservasi / refresh
        map[ip] = Assignment(walletAddress, ip, now, task)
        save(map)
        _state.value = _state.value.copy(
            currentIp = ip,
            currentWallet = walletAddress,
            currentTask = task,
            sinceMs = now,
            lastBlockedReason = null,
        )
        return true
    }

    /**
     * Lepas reservasi IP (setelah tugas tuntas).
     * v1.11.1 (audit 03 P2): key map adalah IP sedangkan pencarian by-ADDRESS —
     * wallet A acquire di IP-X, app pindah jaringan, A release → tidak ketemu
     * (assignment IP-X menggantung sampai stale 10 menit). Sekarang: hapus
     * SEMUA entry milik wallet ini (find-first single → removeAll by address).
     */
    suspend fun release(walletAddress: String, task: String? = null) = mutex.withLock {
        if (!guardActive(settings.snapshot())) return
        val map = load()
        val targets = map.entries.filter {
            it.value.address == walletAddress && (task == null || it.value.task == task)
        }
        if (targets.isEmpty()) return
        targets.forEach { map.remove(it.key) }
        save(map)
        _state.value = _state.value.copy(currentWallet = null, currentTask = null)
    }

    /**
     * Dipanggil AirplaneModeRotator SETELAH toggle pesawat selesai: IP baru
     * diharapkan — reset cache & assignment lama agar wallet lain bisa klaim.
     */
    suspend fun onIpRotated() = mutex.withLock {
        ipCache = null
        val map = load()
        map.clear()
        save(map)
        _state.value = _state.value.copy(
            currentWallet = null, currentTask = null, lastBlockedReason = null,
        )
    }

    /** IP sama dengan pemilik sekarang? (untuk UI di Settings). */
    suspend fun statusLine(): String {
        val cfg = settings.snapshot()
        if (!guardActive(cfg)) return "IP-Guard OFF"
        val ip = currentIp()
        val map = load()
        val owner = map.entries.find { it.value.ip == ip }?.value
        return when {
            ip == null -> "IP-Guard ON — IP tidak diketahui (offline?)"
            owner == null -> "IP-Guard ON — IP $ip bebas"
            else -> "IP-Guard ON — IP $ip dipakai ${owner.address.take(8)}… (${owner.task})"
        }
    }
}
