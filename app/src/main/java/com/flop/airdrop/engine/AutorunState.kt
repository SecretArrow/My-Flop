package com.flop.airdrop.engine

/**
 * Status AUTORUN (config #2) — snapshot immutable yang dipublikasikan
 * lewat StateFlow dari [AutorunEngine] untuk UI/service.
 *
 * - [running]: loop orkestrator hidup (start dipanggil, belum stop).
 * - [cycle]: nomor siklus penuh terakhir yang selesai.
 * - [lastCycleAt]: epoch-ms saat siklus terakhir selesai.
 * - [lastSummary]: baris ringkasan siklus terakhir (sama dengan yang
 *   dicetak ke LogHub), mis. "AUTORUN siklus #3 selesai dalam 12.4s —
 *   faucet:+2 spend:+1 refill:+0".
 * - [walletsEligible]: jumlah wallet eligible (hasil AccountMode.select)
 *   pada siklus terakhir.
 * - [actionsDone]: counter kumulatif sejak start — faucet (klaim fase
 *   faucet sukses), spend (sesi spend sukses), refill (klaim refill sukses).
 * - [waitingForWallet]: true bila loop hidup tapi belum ada wallet
 *   eligible (menunggu wallet dibuat / dipilih di mode manual).
 */
data class AutorunState(
    val running: Boolean = false,
    val cycle: Int = 0,
    val lastCycleAt: Long = 0,
    val lastSummary: String = "",
    val walletsEligible: Int = 0,
    val actionsDone: ActionsDone = ActionsDone(),
    val waitingForWallet: Boolean = false,
) {
    /** Counter kumulatif aksi sukses per kategori. */
    data class ActionsDone(
        val faucetOk: Int = 0,
        val spendOk: Int = 0,
        val refillOk: Int = 0,
    )
}
