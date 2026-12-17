package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
                    "0 = tanpa jeda antar ronde belanja beruntun / auto-spend (perilaku lama). " +
                        "Default 86400 (sekali sehari) dipakai sebagai jeda antar ronde " +
                        "pembelian otomatis miner-watch (agent_repeat_sec).",
                )
            }
        }

        item {
            SectionCard("Batas Belanja") {
                DebouncedNumberField("Batas escrow penawaran (FLOP)", cfg.agentOfferMaxEscrow.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setAgentOfferMaxEscrow(v.coerceIn(0.1, 100.0)) }
                    }
                }
                HintText(
                    "Hanya penawaran (offer) dengan escrow <= nilai ini yang dibeli — " +
                        "default 2.0 FLOP: penawaran live termurah 0.49-0.89, aturan server " +
                        "refill butuh spend compute-channel >= 0.425 FLOP. Dulu field ini berupa " +
                        "\"cap 9.9\" yang dipakai ganda (filter penawaran + belanja beruntun saldo per wallet).",
                )
                DebouncedNumberField("Spend minimum (FLOP)", cfg.agentMinFlop.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setAgentMinFlop(v.coerceIn(0.0, 100.0)) }
                    }
                }
                HintText(
                    "Lantai spend per sesi (default 0.5) — sesi dibeli sekecil mungkin: " +
                        "spend = max(minimum ini, escrow penawaran), bukan sebanyak saldo wallet.",
                )
                // v1.17.3: batas minimum saldo wallet — dana lindungan yang
                // tidak boleh ikut dibelanjakan (semua jalur spend manual,
                // agent, belanja beruntun miner-watch).
                DebouncedNumberField("Saldo minimum wallet (FLOP)", cfg.minimumSaldoWallet.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setMinimumSaldoWallet(v.coerceIn(0.0, 100.0)) }
                    }
                }
                HintText(
                    "Sisa saldo per wallet yang TIDAK boleh dipakai belanja/transfer " +
                        "(default 2 FLOP) — wallet tidak akan dipilih sebagai sumber " +
                        "dana bila saldonya <= nilai ini + reserve fee.",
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

        // ===== v1.19: OPTIMASI VOUCHER (G_n) =====
        item {
            SectionCard("Optimasi Voucher (G_n)") {
                HintText(
                    "Voucher testnet = min(FLOP dibayar, G_n × 2e-8) — G_n = komputasi nyata " +
                        "(model × token). Escrow besar TIDAK menambah voucher; yang menambah: " +
                        "prompt prefill panjang + completion token banyak.",
                )
                // mode prompt
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.agentPromptMode != "legacy",
                        onClick = { state.edit { setAgentPromptMode("unique") } },
                    )
                    Text("Prompt panjang-unik otomatis (disarankan)", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.agentPromptMode == "legacy",
                        onClick = { state.edit { setAgentPromptMode("legacy") } },
                    )
                    Text("Legacy \"Hello agent\" (pembanding)", style = MaterialTheme.typography.bodyMedium)
                }
                HintText(
                    "Mode unik: tiap sesi menghasilkan prompt spesifikasi teknis baru (topik × " +
                        "domain × angka beban × kendala × urutan bab diacak) — prefill besar & " +
                        "jawaban panjang, dan tetap tampak organik utk audit integritas.",
                )
                DebouncedNumberField("Maks completion token", cfg.agentMaxTokens.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAgentMaxTokens(v.coerceIn(256, 8192)) } }
                }
                HintText(
                    "Default 8192 (contoh resmi flopmesh) — dulu 256 bawaan SDK sehingga voucher " +
                        "per sesi hanya ±0.0002.",
                )
                DebouncedNumberField("Target escrow per sesi (FLOP)", cfg.agentEscrowTarget.toString(), decimal = true) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setAgentEscrowTarget(v.coerceIn(0.4, 100.0)) }
                    }
                }
                HintText(
                    "Plafon spend per sesi (default 0.45 = ambang sesi standar flopmesh, ≥ syarat " +
                        "refill 0.425). Spend aktual = min(target, kebutuhan offer) — sisa saldo " +
                        "dipakai sesi berikutnya; voucher per FLOP jadi jauh lebih besar.",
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
