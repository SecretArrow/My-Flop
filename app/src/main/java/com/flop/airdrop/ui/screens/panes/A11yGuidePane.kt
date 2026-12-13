package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.service.AirplaneAccessibilityService
import com.flop.airdrop.ui.SettingsItemActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * A11yGuidePane (v1.9) — panduan aktivasi service a11y "My Flop (Mode Pesawat)".
 * Label service BARU (dulu "FLOP Airplane Toggle"); kalibrasi koordinat tidak
 * diperlukan lagi (tile dicari via label multi-bahasa, bukan tap buta);
 * ditambah: status enabled+live (dua hal berbeda), troubleshooting
 * "Restricted setting" Android 13+, dan link ke pane Diagnostics.
 */
@Composable
fun A11yGuidePane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine

    var refresh by remember { mutableStateOf(0) }

    // Refresh berkala 2s: status sistem bisa berubah saat user di Settings.
    LaunchedEffect(Unit) {
        while (true) {
            refresh++
            kotlinx.coroutines.delay(2000)
        }
    }

    val enabledInSettings = remember(refresh) {
        runCatching { AirplaneAccessibilityService.isEnabled(context) }.getOrDefault(false)
    }
    val live = remember(refresh) { AirplaneAccessibilityService.instance != null }

    PaneScaffold(
        header = "Panduan Aksesibilitas",
        subtitle = "Aktifkan service \"My Flop (Mode Pesawat)\" di Settings Android",
        onExit = onExit,
    ) {
        item {
            SectionCard("Langkah mengaktifkan") {
                HintText("1. Buka Pengaturan Android (Settings) > Accessibility / Aksesibilitas.")
                Spacer(Modifier.height(4.dp))
                HintText("2. Pilih \"Downloaded apps / Aplikasi yang diunduh\" (nama bagian bervariasi per versi).")
                Spacer(Modifier.height(4.dp))
                HintText("3. Cari \"My Flop (Mode Pesawat)\" — tap, aktifkan switch, pilih Izinkan.")
                Spacer(Modifier.height(4.dp))
                HintText("4. Kembali ke app — status di bawah harus AKTIF & TERHUBUNG. Bila masih belum: cek ulang.")
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { engine.airplane.openAccessibilitySettings() }) {
                    Text("Buka Settings > Accessibility")
                }
            }
        }

        item {
            SectionCard("Status service") {
                FlopBadge(
                    when {
                        enabledInSettings && live -> "AKTIF & TERHUBUNG"
                        enabledInSettings -> "AKTIF (belum terhubung)"
                        else -> "BELUM AKTIF"
                    },
                    ok = enabledInSettings && live,
                )
                Spacer(Modifier.height(6.dp))
                if (enabledInSettings && live) {
                    StatusBanner(BannerKind.SUCCESS, "Service terhubung — otomasi pesawat via Accessibility siap.")
                } else if (enabledInSettings) {
                    StatusBanner(
                        BannerKind.WARN,
                        "Service diaktifkan di Settings tapi instance belum terhubung. " +
                            "Biasanya cukup buka ulang app My Flop (service bind saat app hidup).",
                    )
                } else {
                    StatusBanner(BannerKind.WARN, "Belum diaktifkan — ikuti langkah di atas.")
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Buka Diagnostik lengkap",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        context.startActivity(
                            android.content.Intent(context, SettingsItemActivity::class.java)
                                .putExtra(SettingsItemActivity.EXTRA_PANE, SettingsItemActivity.PANE_DIAGNOSTICS)
                        )
                    },
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { refresh++ }) { Text("Cek ulang status") }
            }
        }

        item {
            SectionCard("Tidak muncul di daftar / \"Restricted setting\"?") {
                HintText(
                    "Android 13+ memblokir aksesibilitas untuk app sideload baru: tombol " +
                        "aktif di-disable dengan label \"Restricted setting\". Solusi: " +
                        "Settings > Apps > My Flop > (⋮) > \"Allow restricted settings\" / " +
                        "izinkan dari aplikasi tidak dikenal — lalu kembali ke Accessibility.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "isAccessibilityTool sudah dideklarasikan di app (v1.9) sehingga " +
                        "service tampil sebagai accessibility tool resmi — meminimalkan " +
                        "kasus restricted.",
                )
            }
        }

        item {
            SectionCard("Cara kerja & privasi") {
                HintText(
                    "Saat rotasi berjalan, service membuka panel Quick Settings, mencari tile " +
                        "\"Airplane mode\" berdasarkan label (mendukung en/id/zh/ja/ko/es/de/fr/" +
                        "ru/tr/vi/th/it), lalu men-tap tile tersebut. State pesawat diverifikasi " +
                        "dari Settings.Global — bukan dari asumsi tap berhasil.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "Service membaca layout panel HANYA saat rotasi berjalan. Tidak ada " +
                        "penyimpanan/ pengiriman isi layar. Tidak pernah berjalan di luar rotasi. " +
                        "Kalibrasi koordinat X/Y tidak diperlukan lagi.",
                )
            }
        }
    }
}
