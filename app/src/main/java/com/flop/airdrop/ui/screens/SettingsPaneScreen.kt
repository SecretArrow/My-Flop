package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.screens.panes.AboutPane
import com.flop.airdrop.ui.screens.panes.AccountPane
import com.flop.airdrop.ui.screens.panes.A11yGuidePane
import com.flop.airdrop.ui.screens.panes.AgentPane
import com.flop.airdrop.ui.screens.panes.AiPane
import com.flop.airdrop.ui.screens.panes.AirplanePane
import com.flop.airdrop.ui.screens.panes.AutorunPane
import com.flop.airdrop.ui.screens.panes.DiagnosticsPane
import com.flop.airdrop.ui.screens.panes.DisplayPane
import com.flop.airdrop.ui.screens.panes.ProxySettingsPane
import com.flop.airdrop.ui.screens.panes.EndpointPane
import com.flop.airdrop.ui.screens.panes.GatewayPane
import com.flop.airdrop.ui.screens.panes.IpGuardPane
import com.flop.airdrop.ui.screens.panes.NotificationsPane
import com.flop.airdrop.ui.screens.panes.ParticipantsSettingsPane
import com.flop.airdrop.ui.screens.panes.PermissionsPane
import com.flop.airdrop.ui.screens.panes.RecoveryPane
import com.flop.airdrop.ui.screens.panes.SendPane
import com.flop.airdrop.ui.screens.panes.WalletPane
import com.flop.airdrop.ui.screens.panes.WorkerPane

// Konstanta id pane v1.4 — dipakai hub SettingsScreen & SettingsItemActivity.
const val PANE_RECOVERY = "recovery"
const val PANE_ABOUT = "about"
const val PANE_GATEWAY = "gateway"
const val PANE_PARTICIPANTS = "participants-settings"

/**
 * Router pane Settings v1.4: petakan id pane → composable pane.
 * Id berasal dari konstanta SettingsItemActivity (PANE_*) dan konstanta
 * top-level di file ini. Id tak dikenal → PlaceholderPane "Tidak ditemukan".
 */
@Composable
fun SettingsPaneScreen(pane: String, onExit: () -> Unit) {
    when (pane) {
        com.flop.airdrop.ui.SettingsItemActivity.PANE_PERMISSIONS -> PermissionsPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_ACCOUNT -> AccountPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_WALLETS -> WalletPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_AUTORUN -> AutorunPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_WORKER -> WorkerPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_AGENT -> AgentPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_AI -> AiPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_IPGUARD -> IpGuardPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_AIRPLANE -> AirplanePane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_A11Y_GUIDE -> A11yGuidePane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_DIAGNOSTICS -> DiagnosticsPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_PROXY -> ProxySettingsPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_NOTIFICATIONS -> NotificationsPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_ENDPOINT -> EndpointPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_DISPLAY -> DisplayPane(onExit)
        com.flop.airdrop.ui.SettingsItemActivity.PANE_SEND -> SendPane(onExit)
        PANE_RECOVERY -> RecoveryPane(onExit)
        PANE_ABOUT -> AboutPane(onExit)
        PANE_GATEWAY -> GatewayPane(onExit)
        PANE_PARTICIPANTS -> ParticipantsSettingsPane(onExit)
        else -> PlaceholderPane(pane, onExit)
    }
}

/** Fallback: pane id tak dikenal — header "Tidak ditemukan" + tombol kembali. */
@Composable
private fun PlaceholderPane(pane: String, onExit: () -> Unit) {
    // v1.17.2 FIX insets: fallback pane beralih ke Scaffold agar konten tidak
    // menabrak status bar / navigation bar (LazyColumn polos tanpa insets).
    androidx.compose.material3.Scaffold { padding ->
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(16.dp),
    ) {
        item {
            FlopHeaderBar(
                title = "Tidak ditemukan",
                subtitle = "Pane \"$pane\" tidak dikenal",
                onBack = onExit,
            )
        }
        item {
            SectionCard("Pane tidak tersedia") {
                Text(
                    "Kategori pengaturan ini tidak ada. Kembali ke daftar Pengaturan dan pilih kategori lain.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = onExit) { Text("Kembali") }
            }
        }
    }
    }
}
