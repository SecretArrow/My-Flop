package com.flop.airdrop.network

import com.flop.airdrop.data.JsonStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * PROXY ROUTER v1.10 — otomasi assignment proxy per-aktivitas (spec proxy).
 *
 * Aktivitas (empat, sesuai spec):
 *  - FAUCET  : klaim faucet (batch worker + manual faucet)
 *  - SPEND   : belanja FLOP — transfer tx + pembelian sesi (runSession/offers)
 *  - RECOVERY: pemulihan belanja gagal (retry jurnal)
 *  - REFILL  : refill saldo (starter / autorun fase refill)
 *
 * Mode assignment (dipilih user per aktivitas, tersimpan di AppSettings):
 *  - WALLET_INDEX: wallet #1 → proxy #1, #2 → #2, …; setelah proxy habis,
 *    kembali ke #1 (modulo). Deterministik dari index wallet dalam daftar
 *    wallet lengkap — KONSISTEN antar-restart tanpa state (index stabil).
 *  - SEQUENTIAL  : pointer berjalan maju per pemakaian; setelah proxy
 *    terakhir kembali ke #1. Pointer di-persist (proxy_rotation_state.json)
 *    supaya restart app tidak mereset rotasi.
 *
 * Keandalan (spec §7):
 *  - [markFailed] mencatat kegagalan per (aktivitas, proxy) dengan TTL
 *    (default [BLACKLIST_TTL_MS]); resolve MELEWATI proxy yang masih diblokir
 *    TIDAK pernah diam-diam jatuh ke koneksi direct: bila daftar kosong atau
 *    semua terblokir, resolve mengembalikan null dan PEMANGGIL wajib gagal
 *    jujur (engine melaporkan + retry policy-nya sendiri).
 *  - Semua operasi state dilindungi mutex/ConcurrentHashMap — concurrent
 *    wallet tidak bisa saling menimpa assignment.
 *
 * Lapisan murni [ProxyAssigner] (tanpa I/O) dipisah supaya bisa diunit-test
 * di JVM (pola IpGuard.guardActive / ProxyParser).
 */
enum class ProxyActivity { FAUCET, SPEND, RECOVERY, REFILL;
    /** Nama file list proxy aktivitas ini (plain text, satu baris satu proxy). */
    fun listFile(): String = "proxy_${name.lowercase()}.txt"
    /** Label Indonesia untuk UI. */
    fun label(): String = when (this) {
        FAUCET -> "Faucet"
        // v1.17.5: aktivitas SPEND dipakai jalur KIRIM (transfer antar wallet)
        // DAN BELANJA (beli sesi agent dari miner) — label mencakup keduanya.
        SPEND -> "Kirim / Belanja FLOP"
        RECOVERY -> "Recovery"
        REFILL -> "Refill"
    }
}

enum class ProxyAssignMode { WALLET_INDEX, SEQUENTIAL;
    fun label(): String = if (this == WALLET_INDEX) "wallet_index" else "sequential"
    companion object {
        fun from(s: String?): ProxyAssignMode =
            if (s?.trim().equals("sequential", ignoreCase = true)) SEQUENTIAL else WALLET_INDEX
    }
}

/**
 * Bagian MURNI (tanpa I/O, tanpa state) — unit-testable.
 * Aturan modulo untuk kedua mode identik; perbedaannya hanya sumber index:
 * walletIndex (dari daftar wallet, stabil) vs cursor (pointer berjalan).
 */
object ProxyAssigner {

    /** WALLET_INDEX: list[(walletIndex % size)] — wrap-around ke #1. */
    fun forWalletIndex(list: List<ProxySpec>, walletIndex: Int): ProxySpec? {
        if (list.isEmpty()) return null
        val i = walletIndex % list.size
        return list[i]
    }

    /** SEQUENTIAL: list[(cursor % size)] — caller memegang dan menaikkan cursor. */
    fun forCursor(list: List<ProxySpec>, cursor: Int): ProxySpec? {
        if (list.isEmpty()) return null
        return list[cursor % list.size]
    }

    /**
     * Pilih proxy menurut mode, melewati yang diblokir (isBlocked):
     * mencoba hingga [maxSkips] proxy pengganti dalam urutan maju (modulo),
     * sesuai aturan "melewati proxy gagal tapi tidak jatuh ke direct".
     * Return null bila kosong / semua terblokir.
     */
    fun resolve(
        list: List<ProxySpec>,
        index: Int,
        mode: ProxyAssignMode,
        isBlocked: (ProxySpec) -> Boolean = { false },
        maxSkips: Int = 64,
    ): ProxySpec? {
        if (list.isEmpty()) return null
        var i = index % list.size
        var skips = 0
        while (skips <= maxSkips.coerceAtMost(list.size)) {
            val cand = list[i % list.size]
            if (!isBlocked(cand)) return cand
            skips++
            i++
        }
        return null // semua terblokir — jangan diam-diam direct
    }
}

/**
 * State persist rotasi sequential + blacklist TTL (in-memory).
 * File: proxy_rotation_state.json — { "faucet": 3, "spend": 0, … }
 * (counter = berapa kali nextSequential dipanggil untuk aktivitas itu).
 */
@Serializable
data class RotationState(val counters: Map<String, Int> = emptyMap())

/**
 * Router stateful — satu instance dibuat FlopEngine dan dipakai semua engine.
 * Thread-safe: cursor per aktivitas di AtomicInteger; blacklist di
 * ConcurrentHashMap keyed raw (aman — raw mengandung kredensial tapi tidak
 * pernah keluar dari kelas ini; redaksi saat [describe]).
 */
class ProxyRouter(private val store: JsonStore) {

    companion object {
        /** TTL blokir proxy gagal (5 menit) — setelah itu boleh dicoba lagi. */
        const val BLACKLIST_TTL_MS = 5 * 60_000L
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    }

    private val file = java.io.File(store.dir, "proxy_rotation_state.json")

    /** Cursor per aktivitas (nilai awal dari persist, default 0). */
    private val cursors = ConcurrentHashMap<String, AtomicInteger>()

    /** Blacklist: key raw → deadlineMs. */
    private val blocked = ConcurrentHashMap<String, Long>()

    // ================= Persistence (rotation) =================

    private fun loadRotation(): Map<String, Int> = try {
        if (file.exists()) {
            json.decodeFromString(
                MapSerializer(String.serializer(), Int.serializer()), file.readText())
        } else emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    /** Tulis seluruh counter ke file (atomic .tmp→rename). @Synchronized:
     *  dipanggil dari banyak thread (worker paralel); serialize mencegah
     *  rename race. Gagal tulis = best-effort (tidak boleh mengganggu routing). */
    @Synchronized
    private fun persistRotation() {
        try {
            val out = cursors.entries.associate { it.key to it.value.get() }
            val tmp = java.io.File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(
                MapSerializer(String.serializer(), Int.serializer()), out))
            if (!tmp.renameTo(file)) {
                file.writeText(json.encodeToString(
                    MapSerializer(String.serializer(), Int.serializer()), out))
                tmp.delete()
            }
        } catch (e: Exception) {
            // best-effort
        }
    }

    /**
     * Ambil & naikkan cursor sequential untuk aktivitas — persist setiap
     * perubahan (restart-safe: rotasi lanjut dari posisi terakhir).
     * Counter disimpan MODULO besar (100_000) supaya file tidak membengkak.
     * Persist di-serialize (@Synchronized) — tulis file < 1KB, aman dipanggil
     * dari banyak thread; race getOrPut pada ConcurrentHashMap diterima
     * (last-writer-wins untuk counter yang hampir sama nilainya).
     */
    fun nextCursor(activity: ProxyActivity, listSize: Int): Int {
        if (listSize <= 0) return 0
        val key = activity.name.lowercase()
        val cur = cursors.getOrPut(key) {
            AtomicInteger((loadRotation()[key] ?: 0) % 100_000)
        }
        val v = cur.getAndUpdate { (it + 1) % 100_000 }
        persistRotation()
        return v
    }

    /** Reset cursor aktivitas (dipanggil saat list aktivitas diganti total). */
    fun resetCursor(activity: ProxyActivity) {
        cursors[activity.name.lowercase()]?.set(0)
        persistRotation()
    }

    // ================= Blacklist TTL =================

    /**
     * Key blacklist per (aktivitas, proxy) — v1.13 FIX (audit 03 P2 #10):
     * key kini MENYERTAKAN username. Dua proxy berbeda kredensial pada
     * host:port sama (kunci cache client FlopNetwork sudah membedakan
     * username sejak v1.10) tadinya saling menimpa blokir — satu gagal
     * auth = keduanya diblokir / blokir satu menghapus blokir lainnya.
     * Key internal (raw username tidak pernah keluar kelas; blockedSummary
     * tetap memotong ke host:port).
     */
    private fun blockKey(activity: ProxyActivity, spec: ProxySpec): String =
        "${activity.name}:${spec.scheme}://${spec.host}:${spec.port}/u=${spec.username ?: "-"}"

    /** Blokir proxy (per aktivitas) selama TTL — key internal raw, tidak keluar. */
    fun markFailed(activity: ProxyActivity, spec: ProxySpec?, ttlMs: Long = BLACKLIST_TTL_MS) {
        if (spec == null) return
        blocked[blockKey(activity, spec)] = System.currentTimeMillis() + ttlMs
    }

    fun isBlocked(activity: ProxyActivity, spec: ProxySpec): Boolean {
        val deadline = blocked[blockKey(activity, spec)] ?: return false
        if (System.currentTimeMillis() >= deadline) {
            blocked.remove(blockKey(activity, spec))
            return false
        }
        return true
    }

    /** Daftar proxy terblokir per aktivitas (raw DIREDAKSI — untuk UI/diagnostik).
     *  v1.13: key kini berisi /u=<username> — potong sebelum output.
     *  v1.17.3 FIX: entri yang TTL-nya SUDAH HABIS dibuang dulu — dulu
     *  summary (dipakai indikator hidup/mati dashboard) tetap menghitung
     *  proxy mati padahal isBlocked sudah tidak lagi memblokirnya, sehingga
     *  "mati" menempel selamanya sampai ada resolve yang kebetulan memanggil
     *  isBlocked untuk proxy itu. */
    fun blockedSummary(activity: ProxyActivity): List<String> {
        val now = System.currentTimeMillis()
        blocked.entries.removeIf { it.value <= now }
        return blocked.keys.filter { it.startsWith("${activity.name}:") }
            .map { it.substringAfter(':') }              // scheme://host:port/u=… (tanpa kredensial)
            .map { it.substringBefore("/u=") }           // buang segmen username
            .map { it.substringAfter("://") }            // host:port
            .sorted()
    }

    // ================= Resolve utama =================

    /**
     * RESOLVE utama — dipanggil engine sebelum request network.
     *
     * @param activity aktivitas (menentukan mode + list + cursor)
     * @param walletIndex index wallet dalam daftar wallet lengkap (0-based);
     *        hanya dipakai mode WALLET_INDEX. Stabil antar-restart.
     * @param enabledToggle hasil AND(global useProxy, toggle aktivitas) —
     *        FALSE → null (direct) HARUS diputuskan pemanggil, bukan router;
     *        router selalu menghormati keputusan pemanggil.
     * @param mode mode assignment aktivitas ini
     * @param list daftar proxy aktivitas ini (sudah di-parse & difilter)
     * @return ProxySpec atau null (list kosong / semua terblokir) — pemanggil
     *         wajib gagal jujur, BUKAN diam-diah direct saat proxy enabled.
     */
    fun resolve(
        activity: ProxyActivity,
        walletIndex: Int,
        mode: ProxyAssignMode,
        list: List<ProxySpec>,
    ): ProxySpec? {
        if (list.isEmpty()) return null
        return when (mode) {
            ProxyAssignMode.WALLET_INDEX ->
                ProxyAssigner.resolve(list, walletIndex, mode,
                    isBlocked = { s -> isBlocked(activity, s) })
            ProxyAssignMode.SEQUENTIAL -> {
                val cursor = nextCursor(activity, list.size)
                ProxyAssigner.resolve(list, cursor, mode,
                    isBlocked = { s -> isBlocked(activity, s) })
            }
        }
    }

    /**
     * Deskripsi aman-untuk-log: host:port per proxy (TANPA username/password).
     * Dipakai LogHub & UI — tidak pernah membocorkan kredensial.
     */
    fun describeSpec(spec: ProxySpec?): String =
        if (spec == null) "direct" else "${spec.scheme}://${spec.host}:${spec.port}"
}
