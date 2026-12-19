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

        // ===== v1.20: PRESET 4-TURN (offer-4turn-parallel PROVEN) =====
        item {
            SectionCard("Preset Sesi 4-Turn (PROVEN)") {
                HintText(
                    "Mode sesi belanja miner. \"4-Turn Direct\" (v1.20, default): buka channel " +
                        "spot via SIGNED OFFER langsung ke endpoint miner — prompt 40.367 token, " +
                        "4 turn × 256 token → 7.503.124 G_n → voucher ±0.1501/sesi (minerPaid 0.425 " +
                        "= syarat refill faucet). \"Gateway\" (lama): flopmesh /api/session satu-turn.",
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.agentSessionMode != "gateway",
                        onClick = { state.edit { setAgentSessionMode("fourturn") } },
                    )
                    Text("4-Turn Direct (disarankan — voucher ~0.15/sesi)", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.agentSessionMode == "gateway",
                        onClick = { state.edit { setAgentSessionMode("gateway") } },
                    )
                    Text("Gateway flopmesh (lama, satu turn)", style = MaterialTheme.typography.bodyMedium)
                }
                if (cfg.agentSessionMode != "gateway") {
                    DebouncedNumberField("Turn per sesi (1-6, default 4)", cfg.agentTurns.toString()) {
                        it.toIntOrNull()?.let { v -> state.edit { setAgentTurns(v.coerceIn(1, 6)) } }
                    }
                    HintText(
                        "4 turn = sweet spot PROVEN (settle 583-917 blok). 3 turn paling cepat settle " +
                            "(need 391 blok, voucher 0.1125). 5+ belum terbukti — risiko maxDuration.",
                    )
                    DebouncedNumberField("Escrow sesi (FLOP, default 0.5)", cfg.agentDirectEscrow.toString(), decimal = true) {
                        it.replace(',', '.').toDoubleOrNull()?.let { v ->
                            state.edit { setAgentDirectEscrow(v.coerceIn(0.1, 2.0)) }
                        }
                    }
                    DebouncedNumberField("minDuration offer (blok, default 1200)", cfg.agentDirectDuration.toString()) {
                        it.toIntOrNull()?.let { v -> state.edit { setAgentDirectDuration(v.coerceIn(600, 3600)) } }
                    }
                    HintText(
                        "Offer harus maxDuration ≥ nilai ini. Bitscale 1200; flopmesh 1200-3600. " +
                            "Gate kandidat: need ≤ 0.6 × maxdur + free ≥ rate (kapasitas on-chain).",
                    )
                    DebouncedNumberField("Fee multiplier ceiling (x, default 120)", cfg.agentFeeCeiling.toString()) {
                        it.toIntOrNull()?.let { v -> state.edit { setAgentFeeCeiling(v.coerceIn(10, 1000)) } }
                    }
                    HintText(
                        "Mult pasar berubah (19,9 → 100 → 94×) — sesi dibatalkan bila fee melebihi " +
                            "ceiling. Biaya nyata per sesi ≈ escrow 0.5 + fee ~2.6 ≈ 3.1-3.2 FLOP; " +
                            "budget shot = floor(saldo / 3.2).",
                    )
                    // prompt preset
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = cfg.agentPromptPreset != "unique",
                            onClick = { state.edit { setAgentPromptPreset("preset40k") } },
                        )
                        Text("Prompt preset 40.367 token (PROVEN)", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = cfg.agentPromptPreset == "unique",
                            onClick = { state.edit { setAgentPromptPreset("unique") } },
                        )
                        Text("Forge lama (lebih pendek — G_n lebih kecil)", style = MaterialTheme.typography.bodyMedium)
                    }
                    HintText(
                        "Prompt 40.367 token + 256 output = 40.623 dari batas 40.960 max_model_len " +
                            "Qwen3-14B — ukuran optimal; tiap turn 1.875.781 G_n, ±110 detik.",
                    )
                }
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
