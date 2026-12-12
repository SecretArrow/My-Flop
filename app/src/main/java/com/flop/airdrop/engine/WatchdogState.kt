package com.flop.airdrop.engine

/**
 * State watchdog worker faucet (v1.4.1) — logika murni tanpa dependensi
 * Android supaya bisa diuji unit test; pemakaian nyata di FlopWorkerService.
 *
 * Definisi "macet": status faucet RUNNING tetapi tidak ada kemajuan nyata
 * (processed/total/cycle tidak berubah — collector progress service memanggil
 * [markProgress]) selama [thresholdMs]. Siklus aksi per episode:
 *  - NOTIFY   → deteksi pertama (log + notifikasi "tampak macet");
 *  - RESTART  → bila auto-restart aktif, pada tick berikutnya: service
 *               me-restart faucet (checkpoint per wallet tetap aman);
 *  - GAVE_UP  → setelah [maxRestarts] kali restart tanpa kemajuan nyata:
 *               berhenti merestart + notifikasi kritis (butuh cek manual).
 *
 * Jendela waktu terus digeser selama faucet TIDAK running (pause/stop),
 * sehingga durasi pause tidak pernah dihitung sebagai "tanpa kemajuan".
 * [noteRestarted] (dipanggil service setelah korutin restart selesai,
 * termasuk abort) membuka jendela baru TETAPI tidak me-reset counter
 * restart — anti loop restart tanpa henti. Sementara restart berjalan,
 * [evaluate] diam (gate) dan [isRestarting] true supaya loop service
 * tidak keluar di tengah proses. Reset penuh (counter + gave-up) hanya
 * lewat [markProgress] (kemajuan faucet nyata) atau start/resume user.
 */
class WatchdogState(
    private val thresholdMs: Long = DEFAULT_THRESHOLD_MS,
    private val maxRestarts: Int = DEFAULT_MAX_RESTARTS,
) {
    companion object {
        const val DEFAULT_THRESHOLD_MS = 15 * 60_000L
        const val DEFAULT_MAX_RESTARTS = 3
    }

    enum class Action { NONE, NOTIFY, RESTART, GAVE_UP }

    private var lastProgressMs = -1L
    private var wasRunning = false
    private var notified = false
    private var restarting = false
    private var restarts = 0
    private var gaveUp = false

    /** Jumlah restart otomatis yang sudah terjadi (untuk log/notifikasi). */
    val restartCount: Int get() = restarts

    /** True saat korutin restart service masih berjalan (gate evaluate). */
    val isRestarting: Boolean get() = restarting

    /** Lama waktu tanpa kemajuan (ms) — untuk pesan log/notifikasi. */
    fun stuckMillis(now: Long): Long = (now - lastProgressMs).coerceAtLeast(0)

    /** Kemajuan faucet NYATA (processed/total/cycle berubah) → reset penuh. */
    fun markProgress(now: Long) {
        lastProgressMs = now
        notified = false
        restarting = false
        restarts = 0
        gaveUp = false
    }

    /**
     * Dipanggil service setelah restart otomatis selesai (atau abort):
     * jendela waktu baru untuk percobaan berikutnya, TETAPI counter restart
     * tidak direset (anti loop restart tanpa henti).
     */
    fun noteRestarted(now: Long) {
        lastProgressMs = now
        notified = false
        restarting = false
    }

    /**
     * Evaluasi satu tick loop service (dipanggil tiap ~2 detik).
     *
     * @param running status faucet == RUNNING (hanya status ini yang bisa macet)
     * @param autoRestart setting watchdog_auto_restart_enabled
     */
    fun evaluate(now: Long, running: Boolean, autoRestart: Boolean): Action {
        if (lastProgressMs < 0) lastProgressMs = now
        if (!running) {
            // Faucet tidak aktif: geser jendela supaya durasi pause/stop
            // tidak pernah ikut dihitung sebagai "tanpa kemajuan".
            wasRunning = false
            lastProgressMs = now
            return Action.NONE
        }
        if (!wasRunning) {
            // Transisi masuk RUNNING (start/resume user): mulai jendela baru.
            // Counter restart/gaveUp sengaja TIDAK direset di sini — hanya
            // markProgress (start/resume user & kemajuan nyata) yang mereset.
            wasRunning = true
            lastProgressMs = now
            notified = false
            return Action.NONE
        }
        if (gaveUp) return Action.NONE
        if (now - lastProgressMs <= thresholdMs) return Action.NONE
        if (!notified) {
            notified = true
            return Action.NOTIFY
        }
        if (!autoRestart) return Action.NONE // perilaku v1.4.0: notifikasi saja
        if (restarting) return Action.NONE   // restart sebelumnya masih jalan
        if (restarts >= maxRestarts) {
            gaveUp = true
            return Action.GAVE_UP
        }
        restarting = true
        restarts++
        return Action.RESTART
    }
}
