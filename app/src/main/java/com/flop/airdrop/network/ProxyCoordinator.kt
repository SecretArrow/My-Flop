package com.flop.airdrop.network

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.engine.LogHub
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * PROXY COORDINATOR v1.10 — pintu tunggal resolusi proxy untuk engine.
 *
 * Dipanggil engine sebelum request network:
 *   when (val r = coordinator.resolve(FAUCET, walletIdx)) {
 *     Direct      -> null            // proxy mati utk aktivitas ini → koneksi langsung
 *     Assigned(p) -> p              // pakai proxy ini utk seluruh request aktivitas-wallet ini
 *     Unavailable -> GAGAL jujur    // proxy aktif tapi tak ada proxy — JANGAN direct
 *   }
 *
 * Aturan (spec proxy §1 + §7):
 *  - Direct HANYA bila global useProxy OFF atau toggle aktivitas OFF.
 *  - Enabled + list kosong / semua terblokir → [Unavailable] (error jelas
 *    menyebut aktivitas; PEMANGGIL wajib gagal request — tidak pernah
 *    diam-diam direct).
 *  - WALLET_INDEX: index wallet dalam daftar wallet lengkap (stabil antar-
 *    restart, tanpa state). SEQUENTIAL: cursor router (persist).
 *
 * Cache list per aktivitas di memori (key = mtime file) supaya tidak baca
 * file tiap request; editor memanggil [reload] setelah simpan.
 */
class ProxyCoordinator(
    private val settings: AppSettings,
    private val store: JsonStore,
    val router: ProxyRouter,
) {

    sealed class Resolution {
        /** Proxy nonaktif utk aktivitas ini (global/toggle OFF) → koneksi langsung. */
        object Direct : Resolution()
        /** Proxy terpilih — pakai untuk SEMUA request aktivitas+wallet ini. */
        data class Assigned(val spec: ProxySpec) : Resolution()
        /** Proxy aktif tapi tidak ada proxy tersedia — pemanggil wajib gagal. */
        data class Unavailable(val reason: String) : Resolution()
    }

    private data class ListCache(val specs: List<ProxySpec>, val mtime: Long, val size: Long)

    private val cache = ConcurrentHashMap<String, ListCache>()

    /** Nama aktivitas (untuk pesan error) tanpa import engine di network layer. */
    private fun actName(a: ProxyActivity): String = a.label()

    /** List proxy aktivitas — parse sekali, cache by (mtime,size). */
    fun listFor(activity: ProxyActivity): List<ProxySpec> {
        val file: File = store.proxyFileFor(activity.name)
        val mtime = if (file.exists()) file.lastModified() else -1
        val size = if (file.exists()) file.length() else -1
        val c = cache[activity.name]
        if (c != null && c.mtime == mtime && c.size == size) return c.specs
        val lines = try { store.loadProxyLinesFor(activity.name) } catch (e: Exception) { emptyList<String>() }
        val specs = ProxyParser.parseFile(lines)
        cache[activity.name] = ListCache(specs, mtime, size)
        return specs
    }

    /** Paksa reload (dipanggil editor setelah simpan / tombol reload UI). */
    fun reload(activity: ProxyActivity) {
        cache.remove(activity.name)
    }

    fun reloadAll() = ProxyActivity.values().forEach { cache.remove(it.name) }

    /**
     * Apakah proxy aktif untuk aktivitas ini: global AND toggle aktivitas.
     * Murni — dipakai UI preview & engine pre-check.
     */
    fun activityEnabled(cfg: AppSettings.Snapshot, activity: ProxyActivity): Boolean {
        val perActivity = when (activity) {
            ProxyActivity.FAUCET -> cfg.proxyFaucetEnabled
            ProxyActivity.SPEND -> cfg.proxySpendEnabled
            ProxyActivity.RECOVERY -> cfg.proxyRecoveryEnabled
            ProxyActivity.REFILL -> cfg.proxyRefillEnabled
        }
        return cfg.useProxy && perActivity
    }

    /** Mode assignment aktivitas dari snapshot (murni — untuk UI preview). */
    fun modeFor(cfg: AppSettings.Snapshot, activity: ProxyActivity): ProxyAssignMode {
        val s = when (activity) {
            ProxyActivity.FAUCET -> cfg.proxyFaucetMode
            ProxyActivity.SPEND -> cfg.proxySpendMode
            ProxyActivity.RECOVERY -> cfg.proxyRecoveryMode
            ProxyActivity.REFILL -> cfg.proxyRefillMode
        }
        return ProxyAssignMode.from(s)
    }

    /**
     * RESOLVE utama. [walletIndex] index wallet 0-based dalam daftar wallet
     * lengkap (stabil); hanya dipakai mode WALLET_INDEX.
     */
    suspend fun resolve(activity: ProxyActivity, walletIndex: Int): Resolution {
        val cfg = settings.snapshot()
        if (!activityEnabled(cfg, activity)) return Resolution.Direct
        val mode = modeFor(cfg, activity)
        val list = listFor(activity)
        if (list.isEmpty()) {
            return Resolution.Unavailable(
                "proxy ${actName(activity)} aktif tapi daftar kosong — tambahkan proxy di Proxy Manager atau matikan toggle proxy ${actName(activity)}")
        }
        val spec = router.resolve(activity, walletIndex, mode, list)
            ?: return Resolution.Unavailable(
                "semua proxy ${actName(activity)} (${list.size}) sedang terblokir setelah gagal — tunggu TTL blokir habis atau tambah proxy")
        return Resolution.Assigned(spec)
    }

    /**
     * Wrapper untuk engine: return ProxySpec? — null berarti Direct;
     * Unavailable DILEMPAR sebagai ProxyUnavailableException supaya engine
     * gagal jujur + retry policy-nya (tidak pernah direct diam-diam).
     * Log memakai describeSpec (host:port — tanpa kredensial).
     */
    suspend fun specOrNull(activity: ProxyActivity, walletIndex: Int): ProxySpec? =
        when (val r = resolve(activity, walletIndex)) {
            is Resolution.Direct -> null
            is Resolution.Assigned -> r.spec
            is Resolution.Unavailable -> {
                LogHub.fail("proxy ${actName(activity)}: ${r.reason}")
                throw ProxyUnavailableException(r.reason)
            }
        }

    /** Versi non-throw untuk preview/UI (null = direct atau unavailable). */
    suspend fun preview(activity: ProxyActivity, walletIndex: Int): Resolution = resolve(activity, walletIndex)

    /** Jumlah proxy live per aktivitas (UI badge). */
    fun liveCount(activity: ProxyActivity): Int = listFor(activity).size

    /** Terblokir per aktivitas (UI diagnostik; host:port tanpa kredensial). */
    fun blockedFor(activity: ProxyActivity): List<String> = router.blockedSummary(activity)
}

/** Proxy enabled tapi tidak tersedia — pemanggil gagal request (bukan direct). */
class ProxyUnavailableException(message: String) : RuntimeException(message)
