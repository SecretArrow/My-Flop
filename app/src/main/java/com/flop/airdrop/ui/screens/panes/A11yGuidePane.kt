package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * A11yGuidePane (v1.8) — panduan langkah demi langkah mengaktifkan service
 * a11y "FLOP Airplane Toggle" (rotasi IP via gesture tap ikon pesawat di
 * quick settings). Berisi: langkah aktivasi, status live service (badge
 * AKTIF/BELUM AKTIF), tips kalibrasi koordinat ikon pesawat, dan alasan
 * kenapa service ini diperlukan + jaminan privasi.
 */
@Composable
fun A11yGuidePane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine

    // Refresh status saat halaman dibuka kembali / tombol "Cek ulang" ditekan:
    // cukup counter sederhana — status dibaca ulang tiap counter berubah.
    var refresh by remember { mutableStateOf(0) }
    val a11yOn = remember(refresh) {
        runCatching { AirplaneAccessibilityService.isEnabled(context) }.getOrDefault(false)
    }

    PaneScaffold(
        header = "Panduan Aksesibilitas",
        subtitle = "Aktifkan service FLOP Airplane Toggle untuk rotasi IP",
        onExit = onExit,
    ) {
        // ---------------- Langkah mengaktifkan ----------------
        item {
            SectionCard("Langkah mengaktifkan") {
                HintText(
                    "1. Buka \"Tombol Cek Service\" di bawah (Settings > Accessibility) " +
                        "ATAU buka Pengaturan Android > Aksesibilitas.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "2. Cari \"FLOP Airplane Toggle\" — biasanya di bagian " +
                        "\"Downloaded apps / Aplikasi yang diunduh\".",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "3. Tap service \"FLOP Airplane Toggle\" → aktifkan switch " +
                        "\"Use service / Gunakan layanan\" → pilih Izinkan.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "4. Kembali ke app — status service di bawah harus \"AKTIF\". " +
                        "Jika masih BELUM AKTIF, tekan \"Cek ulang status\".",
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = {
                    engine.airplane.openAccessibilitySettings()
                    refresh++
                }) { Text("Tombol Cek Service (buka Settings > Accessibility)") }
            }
        }

        // ---------------- Status service ----------------
        item {
            SectionCard("Status service") {
                FlopBadge(if (a11yOn) "AKTIF" else "BELUM AKTIF", ok = a11yOn)
                Spacer(Modifier.height(6.dp))
                if (a11yOn) {
                    StatusBanner(
                        BannerKind.SUCCESS,
                        "Service \"FLOP Airplane Toggle\" aktif — rotasi Mode Pesawat " +
                            "via gesture siap dipakai.",
                    )
                } else {
                    StatusBanner(
                        BannerKind.WARN,
                        "Service belum aktif. Ikuti langkah di atas, lalu tekan " +
                            "\"Cek ulang status\".",
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Buka Settings > Accessibility",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        engine.airplane.openAccessibilitySettings()
                        refresh++
                    },
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { refresh++ }) { Text("Cek ulang status") }
            }
        }

        // ---------------- Tips kalibrasi ikon pesawat ----------------
        item {
            SectionCard("Tips kalibrasi ikon pesawat") {
                HintText(
                    "Metode \"Accessibility\" men-tap ikon Mode Pesawat di panel quick " +
                        "settings pada koordinat X/Y yang diatur di pane Mode Pesawat " +
                        "(Settings > Mode Pesawat > Kalibrasi & Batas). Default: X=100, Y=140.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "Cara mengetahui koordinat yang tepat: aktifkan \"Show taps / " +
                        "Tampilkan ketukan\" di Developer Options, buka quick settings, " +
                        "lalu catat posisi ikon pesawat saat Anda men-tap-nya — angka " +
                        "X/Y muncul di titik ketukan.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "Alternatif praktis: pakai default 100/140 dulu, lalu uji dengan " +
                        "tombol \"Tes rotasi sekarang\" di pane Mode Pesawat. Kalau tap " +
                        "meleset, sesuaikan X/Y sedikit demi sedikit lalu tes lagi.",
                )
            }
        }

        // ---------------- Mengapa perlu? ----------------
        item {
            SectionCard("Mengapa perlu?") {
                HintText(
                    "Rotasi IP (ON/OFF Mode Pesawat) membuat setiap tugas wallet berjalan " +
                        "dari IP berbeda sehingga IP-Guard bisa menjaga aturan 1 IP = 1 " +
                        "wallet — mengurangi risiko semua wallet terkait ke satu IP yang sama.",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "Jaminan privasi: service ini TIDAK membaca layar, teks, ataupun " +
                        "konten aplikasi lain (canRetrieveWindowContent=false). Ia hanya " +
                        "menjalankan gesture tap buta pada koordinat ikon pesawat yang " +
                        "Anda kalibrasi sendiri.",
                )
            }
        }
    }
}
