package com.flop.airdrop.ui.screens.panes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier

/**
 * IpGuardPane (v1.4) — migrasi toggle IP-Guard dari section
 * "IP-Guard & Mode Pesawat" SettingsScreen v1.3.0 (dipecah: IP-Guard di sini,
 * rotasi pesawat di AirplanePane). Menampilkan status live pemetaan IP.
 */
@Composable
fun IpGuardPane(onExit: () -> Unit) {
    val engine = FlopApp.instance.engine
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    // Status live IP guard (pemetaan IP -> wallet + blok terakhir).
    val guardState by engine.ipGuard.state.collectAsState()

    PaneScaffold(
        header = "IP-Guard",
        subtitle = "1 IP = 1 wallet — hindari IP sama untuk wallet berbeda",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Aturan Guard") {
                FlopSwitchRow(
                    title = "IP-Guard aktif",
                    subtitle = "Saat IP dipakai wallet A, tugas wallet B di-SKIP dengan peringatan.",
                    checked = cfg.ipGuardEnabled,
                ) { state.edit { setIpGuardEnabled(it) } }
                HintText(
                    "Pemetaan IP→wallet dipersist di ip_guard.json dan kedaluwarsa 10 menit; " +
                        "setelah itu IP dianggap bebas lagi. Rotasi IP diatur di pane Mode Pesawat.",
                )
                FlopSwitchRow(
                    title = "Hanya saat Mode Pesawat aktif",
                    subtitle = "Guard diberlakukan hanya ketika rotasi pesawat menyala. " +
                        (if (cfg.airplaneEnabled) "Sekarang: pesawat AKTIF — guard berjalan."
                        else "Sekarang: pesawat nonaktif — guard dilepas."),
                    checked = cfg.airplaneOnlyForGuard,
                ) { state.edit { setAirplaneOnlyForGuard(it) } }
            }
        }

        item {
            SectionCard("Status Live") {
                // v1.7.1: status gate dari snapshot setting (sinkron dengan
                // IpGuard.guardActive) — tidak lagi bergantung acquire terakhir.
                val gateOn = cfg.ipGuardEnabled &&
                    (!cfg.airplaneOnlyForGuard || cfg.airplaneEnabled)
                FlopBadge(
                    if (gateOn) "GUARD AKTIF" else "GUARD NONAKTIF",
                    ok = gateOn,
                )
                if (cfg.airplaneOnlyForGuard && !cfg.airplaneEnabled) {
                    HintText(
                        "Guard dilepas sementara: flag \"hanya saat Mode Pesawat\" aktif " +
                            "tetapi rotasi pesawat belum dinyalakan (pane Mode Pesawat).",
                    )
                }
                Spacer(
                    Modifier.height(6.dp)
                )
                MonoText(
                    "IP sekarang: ${guardState.currentIp ?: "?"} — pemilik: " +
                        (guardState.currentWallet?.let { it.take(10) + "…" } ?: "bebas"),
                    maxLines = 2,
                )
                guardState.lastBlockedReason?.let {
                    MonoText("Terakhir di-SKIP: $it", maxLines = 4)
                }
                if (guardState.blocked.isNotEmpty()) {
                    HintText("Blok tersimpan: ${guardState.blocked.size} entri (terlihat di atas).")
                }
            }
        }
    }
}
