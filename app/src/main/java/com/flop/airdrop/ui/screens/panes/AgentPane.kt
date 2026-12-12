package com.flop.airdrop.ui.screens.panes

import androidx.compose.runtime.Composable
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * AgentPane (v1.4) — migrasi section "Sesi Agent" SettingsScreen v1.3.0 +
 * interval repetisi sesi (setAgentRepeatSec — setter baru v1.4, kunci
 * agent_repeat_sec sudah ada sejak v1.3.0). Faucet retries/delay dan
 * verify tries ditampilkan read-only info; concurrency + cap/min editabel.
 */
@Composable
fun AgentPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    PaneScaffold(
        header = "Agent",
        subtitle = "Sesi belanja otomatis, refill, dan repetisi",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Repetisi Sesi") {
                DebouncedNumberField(
                    "Interval repetisi sesi (detik)",
                    cfg.agentRepeatSec.toString(),
                ) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentRepeatSec(v.coerceIn(0, 2_592_000)) } }
                }
                HintText(
                    "0 = tanpa repetisi otomatis. Default 86400 (sekali sehari). Sesi agent " +
                        "mengulang belanja FLOP + refill tiap interval ini bila saldo memenuhi.",
                )
            }
        }

        item {
            SectionCard("Batas Belanja") {
                DebouncedNumberField("Cap escrow maksimum (FLOP)", cfg.agentMaxFlopCap.toString()) {
                    it.toDoubleOrNull()?.let { v -> state.edit { setAgentMaxFlopCap(v.coerceIn(0.1, 100.0)) } }
                }
                DebouncedNumberField("Spend minimum (FLOP)", cfg.agentMinFlop.toString()) {
                    it.toDoubleOrNull()?.let { v -> state.edit { setAgentMinFlop(v.coerceIn(0.0, 100.0)) } }
                }
                HintText(
                    "Default 0.5 FLOP (v1.5) — wallet low-balance tetap bisa belanja saat ada " +
                        "miner/offer cocok. Naikkan bila ingin hanya belanja di miner besar.",
                )
                DebouncedNumberField("Concurrency agent", cfg.agentConcurrency.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentConcurrency(v.coerceIn(1, 16)) } }
                }
                MonoText(
                    "Reserve saldo untuk fee: ${cfg.agentSpendReserve} FLOP — jangan diatur 0: " +
                        "transfer_keep_alive butuh saldo untuk fee transaksi.",
                    maxLines = 3,
                )
            }
        }

        item {
            SectionCard("Faucet & Verifikasi (read-only)") {
                HintText(
                    "Nilai ini dikelola engine sesi agent (dipakai refill antar-sesi) dan " +
                        "ditampilkan sebagai informasi:",
                )
                MonoText("retry faucet refill: ${cfg.agentFaucetRetries}x", maxLines = 1)
                MonoText("delay antar retry: ${cfg.agentFaucetMinIntervalSec}s (min)", maxLines = 1)
                MonoText("verify tries: ${cfg.agentVerifyTries}x tiap ${cfg.agentVerifyDelaySec}s", maxLines = 1)
                MonoText(
                    "refill sebelum sesi: ${if (cfg.agentRefillBeforeSession) "aktif" else "nonaktif"}",
                    maxLines = 1,
                )
            }
        }
    }
}
