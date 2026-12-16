package com.flop.airdrop.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.AirplanemodeActive
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.ui.SettingsItemActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.StatusBanner

/**
 * Settings HUB (v1.4) — daftar kategori (FlopListRow per topik); sentuh
 * kategori membuka pane via onOpenPane (nav in-app) atau fallback Intent ke
 * SettingsItemActivity (pola ProxyEditorActivity). Konten monolitik v1.3.0
 * dimigrasi penuh ke 15 pane di ui/screens/panes/. Signature lama
 * dipertahankan: DashboardScreen v1.3.0 memanggil SettingsScreen() tanpa
 * parameter — aman.
 */
@Composable
fun SettingsScreen(onOpenPane: ((String) -> Unit)? = null) {
    val context = LocalContext.current
    // Fallback bila tak disuntik nav: buka activity standalone (pola ProxyEditor).
    val openPane: (String) -> Unit = onOpenPane ?: remember {
        { pane ->
            context.startActivity(
                Intent(context, SettingsItemActivity::class.java)
                    .putExtra(SettingsItemActivity.EXTRA_PANE, pane)
            )
        }
    }

    // Kategori hub: id pane (konstanta SettingsItemActivity) → judul + ikon.
    data class HubItem(val pane: String, val title: String, val subtitle: String, val icon: ImageVector)
    val items = listOf(
        HubItem(
            SettingsItemActivity.PANE_PERMISSIONS, "Pusat Perizinan",
            "Notifikasi, baterai, accessibility, penyimpanan", Icons.Filled.VerifiedUser,
        ),
        HubItem(
            SettingsItemActivity.PANE_ACCOUNT, "Akun & Keamanan",
            "Enkripsi SecretCipher, backup, hapus data", Icons.Filled.Security,
        ),
        HubItem(
            SettingsItemActivity.PANE_WALLETS, "Wallet",
            "Jumlah wallet, derivasi mnemonic, seed phrase", Icons.Filled.Wallet,
        ),
        HubItem(
            SettingsItemActivity.PANE_AUTORUN, "Autorun",
            "Siklus otomatis faucet, belanja, refill, loop", Icons.Filled.PlayCircle,
        ),
        HubItem(
            SettingsItemActivity.PANE_WORKER, "Worker",
            "Foreground service, boot, pemulihan crash", Icons.Filled.Settings,
        ),
        HubItem(
            SettingsItemActivity.PANE_AGENT, "Agent",
            "Sesi belanja otomatis, cap/spend, repetisi", Icons.Filled.ReceiptLong,
        ),
        HubItem(
            SettingsItemActivity.PANE_AI, "AI Provider",
            "OpenCode Serve / OpenRouter, model, langkah tool", Icons.Filled.AutoAwesome,
        ),
        HubItem(
            SettingsItemActivity.PANE_IPGUARD, "IP-Guard",
            "1 IP = 1 wallet — status pemetaan live", Icons.Filled.CloudDone,
        ),
        HubItem(
            SettingsItemActivity.PANE_AIRPLANE, "Mode Pesawat",
            "Otomasi ON/OFF: root / accessibility / manual", Icons.Filled.AirplanemodeActive,
        ),
        HubItem(
            SettingsItemActivity.PANE_DIAGNOSTICS, "Diagnostik Pesawat",
            "Cek service, root, state & network — hasil nyata", Icons.Outlined.BugReport,
        ),
        HubItem(
            SettingsItemActivity.PANE_A11Y_GUIDE, "Panduan Aksesibilitas",
            "Aktifkan service \"My Flop (Mode Pesawat)\"", Icons.Filled.Accessibility,
        ),
        HubItem(
            SettingsItemActivity.PANE_NOTIFICATIONS, "Notifikasi",
            "Toggle channel & tombol uji notifikasi", Icons.Filled.Notifications,
        ),
        HubItem(
            SettingsItemActivity.PANE_ENDPOINT, "Endpoint & Jaringan",
            "RPC URL, faucet, timeout request", Icons.Filled.Dns,
        ),
        // v1.12: pane Proxy sebelumnya tidak punya pintu masuk sama sekali
        // (PANE_PROXY di-route tapi tak pernah dipanggil) — toggle global
        // useProxy & mode assignment per-aktivitas tidak terjangkau user.
        HubItem(
            SettingsItemActivity.PANE_PROXY, "Proxy",
            "Routing per-aktivitas (Faucet/Kirim-Belanja/Recovery/Refill) + Proxy Manager", Icons.Filled.VpnKey,
        ),
        HubItem(
            SettingsItemActivity.PANE_DISPLAY, "Tampilan",
            "Tema gelap/terang, kepadatan info Minimalis/Standart/Detail", Icons.Filled.Palette,
        ),
        HubItem(
            SettingsItemActivity.PANE_RECOVERY, "Recovery",
            "Auto-recovery realtime & jurnal transfer (kirim FLOP)", Icons.Filled.ShoppingCart,
        ),
        // v1.17: pintu masuk pane Send (Kirim FLOP massal) — sebelumnya hanya
        // aksi AI; kini bisa dijalankan manual dari Settings.
        HubItem(
            SettingsItemActivity.PANE_SEND, "Kirim FLOP",
            "Kirim ke satu/daftar address — fee otomatis, opsi max saldo", Icons.Filled.Send,
        ),
        HubItem(
            SettingsItemActivity.PANE_GATEWAY, "Auto-Gateway",
            "Health-check endpoint & fallback RPC", Icons.Filled.SwapHoriz,
        ),
        HubItem(
            SettingsItemActivity.PANE_PARTICIPANTS, "Partisipan Airdrop",
            "Pelacakan, target klaim harian, saldo minimum", Icons.Filled.Groups,
        ),
        HubItem(
            SettingsItemActivity.PANE_ABOUT, "Tentang App",
            "Versi, README ringkas, kredit", Icons.Filled.Info,
        ),
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Sentuh kategori untuk membuka. Perubahan di tiap halaman tersimpan otomatis.",
            )
        }
        items.forEach { hub ->
            item(key = hub.pane) {
                FlopListRow(
                    leading = hub.icon,
                    title = hub.title,
                    subtitle = hub.subtitle,
                    onClick = { openPane(hub.pane) },
                )
            }
        }
    }
}
