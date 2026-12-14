package com.flop.airdrop.ui.screens.panes

import androidx.compose.runtime.Composable
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * AutorunPane (v1.4) — migrasi section "AUTORUN (Otomatis Penuh)" dari
 * SettingsScreen v1.3.0: toggle autorun, interval siklus, pemantau miner,
 * plus knob worker yang relevan autorun (loop, batchSize, faucetMaxRounds,
 * autoRetry, concurrency, requestDelay, useProxy) — memakai
 * DebouncedNumberField baru agar DataStore tidak ditulis per ketikan.
 */
@Composable
fun AutorunPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    PaneScaffold(
        header = "Autorun",
        subtitle = "Orkestrasi otomatis: faucet, belanja, refill, loop",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Otomatisasi Utama") {
                FlopSwitchRow(
                    title = "AUTORUN — jalankan semua otomatis",
                    subtitle = "faucet, spend, refill untuk seluruh wallet yang memenuhi syarat.",
                    checked = cfg.autorun,
                ) { state.edit { setAutorun(it) } }
                DebouncedNumberField("Interval siklus AUTORUN (detik)", cfg.autorunIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAutorunIntervalSec(v.coerceIn(15, 86400)) } }
                }
                MonoText(
                    "Saat aktif: sistem otomatis klaim faucet, belanja FLOP di miner, refill, dan tugas " +
                        "lain untuk seluruh wallet yang memenuhi syarat — segera setelah ada wallet. " +
                        "Log lengkap tersedia di tab Logs.",
                    maxLines = 8,
                )
                FlopSwitchRow(
                    title = "Pemantauan miner & spending otomatis",
                    subtitle = "Loop internal cek toggle ini tiap iterasi.",
                    checked = cfg.autoMinerWatch,
                ) { state.edit { setAutoMinerWatch(it) } }
            }
        }

        item {
            SectionCard("Worker Faucet (dipakai autorun)") {
                DebouncedNumberField("Batch size", cfg.batchSize.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setBatchSize(v.coerceIn(1, 1000)) } }
                }
                DebouncedNumberField("Concurrency (paralel)", cfg.concurrency.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setConcurrency(v.coerceIn(1, 64)) } }
                }
                DebouncedNumberField("Delay antar request (detik)", cfg.requestDelaySec.toString()) {
                    it.toDoubleOrNull()?.let { v -> state.edit { setRequestDelaySec(v.coerceIn(0.0, 60.0)) } }
                }
                DebouncedNumberField("Rounds per wallet (0 = 1 round)", cfg.faucetMaxRounds.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setFaucetMaxRounds(v.coerceIn(0, 10)) } }
                }
                FlopSwitchRow("Loop berkelanjutan", null, cfg.loop) {
                    state.edit { setLoop(it) }
                }
                DebouncedNumberField("Interval loop (detik)", cfg.loopIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setLoopIntervalSec(v.coerceIn(10, 86400)) } }
                }
                FlopSwitchRow(
                    title = "Auto-retry sampai sukses",
                    subtitle = "Retry faucet mengikuti aturan server (retryAfter).",
                    checked = cfg.autoRetryUntilSuccess,
                ) { state.edit { setAutoRetryUntilSuccess(it) } }
                // v1.10: toggle proxy dipindah ke Settings → Proxy (per-aktivitas).
                // v1.12: pane Proxy kini punya pintu masuk dari Settings hub —
                // hint ini dulu mengarah ke menu yang tidak pernah ada.
                HintText("Proxy: buka Settings → Proxy (global + per-aktivitas + mode assignment) — sekarang ada di daftar Settings, antara Endpoint & Tampilan.")
            }
        }
    }
}
