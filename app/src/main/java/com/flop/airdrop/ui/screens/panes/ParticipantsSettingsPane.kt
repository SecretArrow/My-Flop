package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.ui.Modifier

/**
 * ParticipantsSettingsPane (v1.4) — settings partisipan airdrop: toggle
 * pelacakan, target klaim harian (FLOP), dan saldo minimum partisipan.
 * Semua kunci baru v1.4 (participant_tracking_enabled,
 * participant_daily_target_flop, min_participant_balance_flop).
 */
@Composable
fun ParticipantsSettingsPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    PaneScaffold(
        header = "Partisipan Airdrop",
        subtitle = "Pelacakan klaim harian & syarat saldo minimum",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Pelacakan") {
                FlopSwitchRow(
                    title = "Pelacakan partisipan",
                    subtitle = "Catat klaim harian tiap wallet & progres menuju target.",
                    checked = cfg.participantTrackingEnabled,
                ) { state.edit { setParticipantTrackingEnabled(it) } }
            }
        }

        item {
            SectionCard("Target & Syarat") {
                DebouncedNumberField(
                    "Target klaim harian (FLOP)",
                    cfg.participantDailyTargetFlop.toString(),
                    decimal = true,
                ) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setParticipantDailyTargetFlop(v.coerceIn(0.0, 10_000.0)) }
                    }
                }
                DebouncedNumberField(
                    "Saldo minimum partisipan (FLOP)",
                    cfg.minParticipantBalanceFlop.toString(),
                    decimal = true,
                ) {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        state.edit { setMinParticipantBalanceFlop(v.coerceIn(0.0, 10_000.0)) }
                    }
                }
                Spacer(Modifier.height(4.dp))
                MonoText(
                    "wallet dihitung partisipan bila saldo >= ${cfg.minParticipantBalanceFlop} FLOP; " +
                        "progres klaim harian dihitung terhadap target ${cfg.participantDailyTargetFlop} FLOP.",
                    maxLines = 3,
                )
                HintText(
                    "Aturan testnet (terverifikasi live): spend yang dihitung untuk syarat adalah " +
                        "spend compute-channel miner yang difinalisasi, bukan transfer biasa.",
                )
            }
        }
    }
}
