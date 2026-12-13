package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.flop.airdrop.network.FlopChainProfiles
import com.flop.airdrop.ui.ThemePref
import com.flop.airdrop.ui.UiDensity
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.BannerKind
import androidx.compose.ui.Modifier

/**
 * DisplayPane (v1.8) — preferensi tampilan app:
 *  - Tema: Gelap / Terang / Ikut Sistem (live, tanpa restart).
 *  - Kepadatan UI: Minimalis / Standart / Detail (live via LocalUiDensity).
 *  - Info SDK flop-labs: versi profile chain yang di-mirror + pin genesis.
 *
 * Perubahan tersimpan otomatis ke DataStore dan langsung diterapkan karena
 * FlopTheme membaca snapshotFlow (CompositionLocal LocalUiDensity).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DisplayPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    PaneScaffold(
        header = "Tampilan",
        subtitle = "Tema gelap/terang & kepadatan antarmuka",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Perubahan diterapkan langsung (live) di semua layar — tanpa restart app.",
            )
        }

        // ===== Tema =====
        item {
            SectionCard("Tema Warna") {
                HintText(
                    "Pilih skema warna app. \"Ikut Sistem\" mengikuti pengaturan gelap/terang " +
                        "Android Anda — perilaku bawaan app sebelumnya.",
                )
                FlowRow {
                    ThemePref.entries.forEach { pref ->
                        FilterChip(
                            selected = ThemePref.fromRaw(cfg.themePref) == pref,
                            onClick = { state.edit { setThemePref(pref.name.lowercase()) } },
                            label = { Text(pref.label) },
                        )
                    }
                }
                HintText(
                    "Terapkan seketika: palet terang memakai latar hijau muda " +
                        "off-white; palet gelap hijau khas app.",
                )
            }
        }

        // ===== Density =====
        item {
            SectionCard("Kepadatan Informasi") {
                HintText(
                    "Tingkat detail info yang ditampilkan di Dashboard, Wallets, Worker, dan Log:",
                )
                FlowRow {
                    UiDensity.entries.forEach { d ->
                        FilterChip(
                            selected = UiDensity.fromRaw(cfg.uiDensity) == d,
                            onClick = { state.edit { setUiDensity(d.name.lowercase()) } },
                            label = { Text(d.label) },
                        )
                    }
                }
                HintText(
                    "Minimalis: hanya status utama & aksi — subjudul, statistik sekunder, " +
                        "dan hint disembunyikan.\n" +
                        "Standart: tampilan lengkap bawaan (seperti saat ini).\n" +
                        "Detail: semua info + nilai mentah (hash panjang, URL penuh, angka presisi).",
                )
            }
        }

        // ===== Info SDK flop-labs =====
        item {
            SectionCard("Kompatibilitas SDK flop-labs") {
                HintText(
                    "Profil chain app mengikuti paket resmi @flop-labs/sdk (npm). " +
                        "Saat ini app meng-mirror versi:",
                )
                FlopBadge("SDK ${FlopChainProfiles.PINNED_SDK_VERSION}", ok = true)
                Spacer(Modifier.height(4.dp))
                MonoText("SS58: ${FlopChainProfiles.SS58_FORMAT}", maxLines = 1)
                MonoText(
                    "decimals: ${FlopChainProfiles.DECIMALS} (${FlopChainProfiles.TOKEN_SYMBOL})",
                    maxLines = 1,
                )
                MonoText("genesis testnet: ${FlopChainProfiles.TESTNET_GENESIS_HASH}", maxLines = 1)
                HintText(
                    "CI memeriksa npm tiap Senin; bila ada SDK baru, issue otomatis dibuat " +
                        "agar profil chain app diperbarui.",
                )
            }
        }
    }
}
