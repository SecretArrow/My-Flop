package com.flop.airdrop.ui.screens.panes

import android.app.NotificationManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier

/**
 * NotificationsPane (v1.4) — migrasi toggle notifikasi dari section
 * "Notifikasi & Background" SettingsScreen v1.3.0 + tombol uji notifikasi
 * per channel (progress/status/critical) memakai builder Notifications.
 */
@Composable
fun NotificationsPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val state = rememberPaneState()
    val cfg = state.cfg ?: return
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    fun notify(id: Int, build: (Context) -> android.app.Notification) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(id, build(context))
            banner = BannerKind.SUCCESS to "notifikasi uji dikirim (id $id) — cek shade notifikasi."
        }.onFailure {
            banner = BannerKind.ERROR to "gagal kirim notifikasi uji: ${it.message}"
        }
    }

    PaneScaffold(
        header = "Notifikasi",
        subtitle = "3 channel: progress, status, kritis",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Toggle Notifikasi") {
                FlopSwitchRow(
                    title = "Notifikasi aktif",
                    subtitle = "Master toggle seluruh channel.",
                    checked = cfg.notificationsEnabled,
                ) { state.edit { setNotificationsEnabled(it) } }
                FlopSwitchRow(
                    title = "Notifikasi ringkasan batch",
                    subtitle = "Channel STATUS — hasil batch faucet & opsi manual.",
                    checked = cfg.notifyBatchSummary,
                ) { state.edit { setNotifyBatchSummary(it) } }
                FlopSwitchRow(
                    title = "Notifikasi kritis (crash)",
                    subtitle = "Channel CRITICAL — error beruntun, worker berhenti.",
                    checked = cfg.notifyCritical,
                ) { state.edit { setNotifyCritical(it) } }
                FlopSwitchRow(
                    title = "Notifikasi saat miner kosong",
                    subtitle = "Alert saat slot offer miner bisa diambil.",
                    checked = cfg.minerNotifyOnFree,
                ) { state.edit { setMinerNotifyOnFree(it) } }
            }
        }

        item {
            SectionCard("Uji Notifikasi") {
                HintText(
                    "Kirim contoh notifikasi ke tiap channel untuk memastikan izin & suara bekerja. " +
                        "Bila tidak muncul di Android 13+, buka Pusat Perizinan untuk minta POST_NOTIFICATIONS.",
                )
                banner?.let { StatusBanner(it.first, it.second) }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    androidx.compose.material3.OutlinedButton(onClick = {
                        notify(9001) {
                            com.flop.airdrop.service.Notifications.statusNotification(
                                it, "Uji STATUS", "Contoh notifikasi ringkasan batch dari Settings.",
                            )
                        }
                    }) { TestLabel("STATUS") }
                    androidx.compose.material3.OutlinedButton(onClick = {
                        notify(9002) {
                            com.flop.airdrop.service.Notifications.criticalNotification(
                                it, "Uji CRITICAL", "Contoh notifikasi kritis dari Settings.",
                            )
                        }
                    }) { TestLabel("CRITICAL") }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    androidx.compose.material3.OutlinedButton(onClick = {
                        notify(9003) {
                            com.flop.airdrop.service.Notifications.progressNotification(
                                it, "Uji PROGRESS", "Contoh notifikasi progress worker (silent).",
                                processed = 3, total = 10,
                                status = com.flop.airdrop.engine.FaucetEngine.Status.RUNNING,
                            )
                        }
                    }) { TestLabel("PROGRESS") }
                }
            }
        }

        item {
            SectionCard("Channel Terdaftar") {
                listOf(
                    FlopApp.CHANNEL_PROGRESS to "flop_progress — progres worker (silent, ongoing)",
                    FlopApp.CHANNEL_STATUS to "flop_status — hasil batch & operasi manual",
                    FlopApp.CHANNEL_CRITICAL to "flop_critical — error beruntun / crash",
                ).forEach { (_, desc) ->
                    FlopBadge(desc.substringBefore(" — "), ok = true)
                    Spacer(
                        Modifier.height(6.dp)
                    )
                    HintText(desc.substringAfter(" — "))
                    Spacer(
                        Modifier.height(4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TestLabel(text: String) {
    androidx.compose.material3.Text(
        text,
        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
    )
}
