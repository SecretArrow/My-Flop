package com.flop.airdrop.ui.screens.panes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.service.FlopWorkerService
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * WorkerPane (v1.4) — perilaku foreground service worker: auto-start saat
 * boot (BootReceiver membaca setting ini), auto-resume setelah crash, dan
 * info wake-lock/optimasi baterai. Status live worker ditampilkan juga.
 */
@Composable
fun WorkerPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = com.flop.airdrop.FlopApp.instance.engine
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    // Status live worker faucet (menjalankan / jeda / berhenti).
    val status by engine.faucet.status.collectAsState()

    PaneScaffold(
        header = "Worker",
        subtitle = "Foreground service, boot, dan pemulihan otomatis",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Foreground Service") {
                FlopSwitchRow(
                    title = "Auto-start setelah reboot",
                    subtitle = "BootReceiver memulai ulang worker setelah boot/update bila aktif.",
                    checked = cfg.autoStartOnBoot,
                ) { state.edit { setAutoStartOnBoot(it) } }
                FlopSwitchRow(
                    title = "Auto-resume setelah crash",
                    subtitle = "Checkpoint run_state.json dipakai untuk melanjutkan batch.",
                    checked = cfg.autoResume,
                ) { state.edit { setAutoResume(it) } }
                HintText(
                    "Worker berjalan sebagai foreground service tipe dataSync dengan notifikasi " +
                        "progress (pause/resume/stop). Wake-lock implisit dari foreground service " +
                        "menjaga loop tetap hidup; untuk stabilitas penuh lepaskan optimasi baterai " +
                        "di Pusat Perizinan.",
                )
            }
        }

        item {
            SectionCard("Status Worker Saat Ini") {
                val running = status == FaucetEngine.Status.RUNNING || status == FaucetEngine.Status.PAUSED
                FlopBadge(if (running) "BERJALAN (${status.name})" else "IDLE (${status.name})", ok = running)
                Spacer(
                    Modifier.height(0.dp)
                )
                val rs = engine.store.loadRunState()
                MonoText(
                    "status=${rs.status} cursor=${rs.cursor} processed=${rs.processed} total=${rs.total} cycle=${rs.cycle}",
                    maxLines = 3,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    androidx.compose.material3.OutlinedButton(onClick = { FlopWorkerService.start(context) }) {
                        androidx.compose.material3.Text("Mulai worker", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    }
                    androidx.compose.material3.OutlinedButton(onClick = { FlopWorkerService.stop(context) }) {
                        androidx.compose.material3.Text("Stop worker", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        item {
            SectionCard("Restart Saat Boot (BootReceiver)") {
                HintText(
                    "BootReceiver terdaftar untuk BOOT_COMPLETED + MY_PACKAGE_REPLACED. Saat perangkat " +
                        "hidup kembali (atau app di-update), ia mengecek setting \"Auto-start setelah " +
                        "reboot\" di atas: aktif = worker faucet dilanjutkan otomatis; nonaktif = " +
                        "user harus membuka app dulu.",
                )
            }
        }
    }
}
