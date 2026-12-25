package com.flop.airdrop.engine

/**
 * WORKER PLANNER (v1.6.0) — planner MURNI worker state-driven: keputusan
 * klaim per wallet & jeda siklus, TANPA side-effect (tanpa log, tanpa IO,
 * tanpa jam dinding) sehingga mudah diuji unit dari luar.
 *
 * Perilaku state-driven yang didukung (permintaan user v1.6.0):
 *  - FAUCET/REFILL: wallet terpilih yang belum punya FLOP / belum dapat
 *    refill HARI INI terus dicoba (retry berkala via backoff per address
 *    di pemanggil), TIDAK menunggu jadwal harian. Status faucet terminal
 *    untuk HARI INI (daily_cap, spend_required) tetap dihormati supaya
 *    tidak retry buta; "ip_blocked" BUKAN terminal — layak retry (dengan
 *    backoff) karena IP bisa berotasi.
 *  - POLL REAKTIF: begitu siklus tadi menghasilkan aksi (ada kerja),
 *    siklus berikutnya digenjut cepat ([REACTIVE_POLL_MS], dibatasi
 *    interval bila interval setting lebih pendek) supaya belanja/klaim
 *    lanjutan dikerjakan SEGERA; bila tak ada kerja, tunggu interval
 *    penuh — hemat jaringan & baterai.
 */
object WorkerPlanner {

    /** Keputusan klaim untuk satu wallet pada satu siklus. */
    enum class ClaimDecision { CLAIM, SKIP_BALANCE_OK, SKIP_CLAIMED_TODAY, SKIP_TERMINAL, SKIP_BACKOFF }

    /** Status faucet terminal untuk HARI INI (tidak di-retry buta): daily_cap & spend_required. */
    fun isTerminalStatus(status: String?): Boolean =
        status != null && status.trim().lowercase() in TERMINAL_STATUSES

    /**
     * Urutan evaluasi: saldo≥min → SKIP_BALANCE_OK; claimedToday → SKIP_CLAIMED_TODAY;
     * terminal hari ini → SKIP_TERMINAL; backoff belum lewat → SKIP_BACKOFF; selain itu CLAIM.
     *
     * v1.22.0 MODE AGRESIF (permintaan user: "refill jangan pernah skip, paksa terus
     * refill dan belanja"): [aggressive]=true menghapus gate saldo & claimed-today —
     * klaim/refill SELALU dicoba tiap siklus (backoff tetap dihormati agar tidak
     * spam server). Status spend_required BUKAN skip di mode ini: begitu spend
     * compute-channel terfinalisasi, klaim berikutnya berpeluang sukses, jadi
     * tetap di-attempt (403 murah). daily_cap tetap terminal (batas keras server).
     */
    fun claimDecision(
        balanceFlop: Double,
        minFlop: Double,
        claimedToday: Boolean,
        status: String?,
        backoffElapsed: Boolean,
        aggressive: Boolean = false,
    ): ClaimDecision = when {
        isTerminalStatus(status) && !(aggressive && status?.trim()?.lowercase() == "spend_required") ->
            ClaimDecision.SKIP_TERMINAL
        !backoffElapsed -> ClaimDecision.SKIP_BACKOFF
        aggressive -> ClaimDecision.CLAIM
        balanceFlop >= minFlop -> ClaimDecision.SKIP_BALANCE_OK
        claimedToday -> ClaimDecision.SKIP_CLAIMED_TODAY
        else -> ClaimDecision.CLAIM
    }

    /** Jeda ke siklus berikutnya: baru ada aksi → poll reaktif pendek; tak ada kerja → interval penuh. */
    fun nextCycleDelayMs(anyActionDone: Boolean, autorunIntervalSec: Int): Long {
        val fullMs = autorunIntervalSec.coerceAtLeast(1) * 1000L
        return if (anyActionDone) minOf(REACTIVE_POLL_MS, fullMs) else fullMs
    }

    /** Poll reaktif: jeda singkat antar siklus saat siklus tadi masih ada kerja. */
    const val REACTIVE_POLL_MS = 5_000L

    private val TERMINAL_STATUSES = setOf("daily_cap", "spend_required")
}
