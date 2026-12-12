package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * GatewayPane (v1.4) — status Auto-Gateway LIVE dari AutoGatewayEngine:
 *  - master toggle (auto_gateway_enabled),
 *  - status health RPC aktif: sehat/gangguan + latensi + sumber (user/auto)
 *    + waktu cek terakhir + pesan perpindahan terakhir,
 *  - status AI (bila aktif): URL + model + sehat/tidak,
 *  - daftar kandidat statis (hanya endpoint resmi FLOP).
 */
@Composable
fun GatewayPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    val engine = FlopApp.instance.engine
    val gw = engine.autoGateway.state.collectAsState().value

    val checkedAgo = if (gw.lastCheckedMs > 0) {
        val s = (System.currentTimeMillis() - gw.lastCheckedMs) / 1000
        when {
            s < 60 -> "$s dtk lalu"
            s < 3600 -> "${s / 60} mnt lalu"
            else -> "${s / 3600} jam lalu"
        }
    } else "belum pernah"

    PaneScaffold(
        header = "Auto-Gateway",
        subtitle = "Pemilihan endpoint RPC otomatis dengan health-check",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                if (gw.rpcHealthy) BannerKind.SUCCESS else BannerKind.WARN,
                if (gw.rpcHealthy) {
                    "RPC aktif sehat${gw.rpcLatencyMs?.let { " — latensi $it ms" } ?: ""}. Cek ulang tiap 60 detik."
                } else {
                    "RPC aktif gagal health-check terakhir — gateway mencoba kandidat lain bila URL belum kamu edit sendiri."
                },
            )
        }

        item {
            SectionCard("Master Toggle") {
                FlopSwitchRow(
                    title = "Auto-gateway aktif",
                    subtitle = "Cek kesehatan endpoint tiap 60 detik & pindah bila perlu.",
                    checked = cfg.autoGatewayEnabled,
                ) { state.edit { setAutoGatewayEnabled(it) } }
                HintText(
                    "Bila nonaktif, app selalu memakai RPC URL dari pane Endpoint tanpa fallback. " +
                        "URL yang sudah kamu edit sendiri (flag \"diedit user\") tetap dihormati " +
                        "saat gateway mencoba normalisasi.",
                )
            }
        }

        item {
            SectionCard("Status RPC Aktif") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MonoText(gw.rpcUrl.ifBlank { cfg.rpcUrl.ifBlank { "—" } }, maxLines = 1)
                    Spacer(Modifier.width(8.dp))
                    FlopBadge(if (gw.rpcSource == "user") "DIEDIT USER" else "OTOMATIS", ok = gw.rpcSource != "user")
                    Spacer(Modifier.width(8.dp))
                    FlopBadge(if (gw.rpcHealthy) "SEHAT" else "GANGGUAN", ok = gw.rpcHealthy)
                }
                Spacer(Modifier.height(4.dp))
                HintText("Latensi terakhir: ${gw.rpcLatencyMs?.toString() ?: "—"} ms • dicek $checkedAgo")
                if (gw.lastSwitchMs != null) {
                    HintText("Terakhir berpindah: ${java.time.Instant.ofEpochMilli(gw.lastSwitchMs!!)}")
                }
                gw.message?.let { m ->
                    Spacer(Modifier.height(4.dp))
                    HintText("Pesan gateway: $m")
                }
            }
        }

        item {
            SectionCard("Status AI (OpenRouter / OpenCode)") {
                if (!cfg.aiEnabled) {
                    HintText("AI nonaktif — aktifkan di pane AI.")
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MonoText(gw.aiUrl.ifBlank { "—" }, maxLines = 1)
                        Spacer(Modifier.width(8.dp))
                        FlopBadge(if (gw.aiSource == "user") "DIEDIT USER" else "OTOMATIS", ok = gw.aiSource != "user")
                        Spacer(Modifier.width(8.dp))
                        FlopBadge(if (gw.aiHealthy) "SEHAT" else "GANGGUAN", ok = gw.aiHealthy)
                    }
                    Spacer(Modifier.height(4.dp))
                    HintText("Model aktif: ${gw.aiModel.ifBlank { "—" }}")
                }
            }
        }

        item {
            SectionCard("Kandidat Endpoint (statis)") {
                HintText("Urutan kandidat yang dicek gateway — hanya endpoint resmi FLOP.")
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MonoText("1. RPC utama: https://testnet.flop.network", maxLines = 2)
                    Spacer(Modifier.width(8.dp))
                    FlopBadge("UTAMA", ok = true)
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MonoText("2. Endpoint AI OpenRouter: https://openrouter.ai/api/v1", maxLines = 2)
                    Spacer(Modifier.width(8.dp))
                    FlopBadge("AI", ok = true)
                }
            }
        }
    }
}
