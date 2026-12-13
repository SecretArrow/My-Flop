package com.flop.airdrop.ui.screens.panes

import androidx.compose.runtime.Composable
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopSwitchRow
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
                    "0 = tanpa jeda antar ronde drain (belanja beruntun, perilaku lama). " +
                        "Default 86400 (sekali sehari) dipakai sebagai jeda antar ronde " +
                        "pembelian otomatis miner-watch (agent_repeat_sec).",
                )
            }
        }

        item {
            SectionCard("Batas Belanja") {
                DebouncedNumberField("Cap escrow maksimum (FLOP)", cfg.agentMaxFlopCap.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setAgentMaxFlopCap(v.coerceIn(0.1, 100.0)) }
                    }
                }
                DebouncedNumberField("Spend minimum (FLOP)", cfg.agentMinFlop.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setAgentMinFlop(v.coerceIn(0.0, 100.0)) }
                    }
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
            SectionCard("Faucet & Verifikasi") {
                HintText(
                    "Nilai ini dibaca engine sesi agent saat starter sweep / verifikasi voucher:",
                )
                FlopSwitchRow(
                    title = "Refill setelah starter spend",
                    subtitle = "Klaim faucet ulang otomatis setelah sesi starter sukses.",
                    checked = cfg.agentRefillBeforeSession,
                ) { state.edit { setAgentRefillBeforeSession(it) } }
                DebouncedNumberField("Retry faucet refill (x)", cfg.agentFaucetRetries.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentFaucetRetries(v.coerceIn(1, 20)) } }
                }
                DebouncedNumberField("Delay antar retry (detik, minimum)", cfg.agentFaucetMinIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentFaucetMinIntervalSec(v.coerceIn(0, 3600)) } }
                }
                DebouncedNumberField("Verify tries (x)", cfg.agentVerifyTries.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentVerifyTries(v.coerceIn(1, 30)) } }
                }
                DebouncedNumberField("Delay verifikasi (detik)", cfg.agentVerifyDelaySec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentVerifyDelaySec(v.coerceIn(1, 120)) } }
                }
            }
        }
    }
}
