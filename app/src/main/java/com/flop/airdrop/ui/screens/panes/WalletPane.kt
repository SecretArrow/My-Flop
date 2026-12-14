package com.flop.airdrop.ui.screens.panes

import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp

/**
 * WalletPane (v1.4) — migrasi section "Wallet" SettingsScreen v1.3.0:
 * jumlah wallet default, derivasi pola (one-seed vs master mnemonic),
 * show/hide master mnemonic (Dialog) + salin ke clipboard, konfirmasi.
 */
@Composable
fun WalletPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val state = rememberPaneState()
    val cfg = state.cfg ?: return
    var showMnemonic by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    PaneScaffold(
        header = "Wallet",
        subtitle = "Jumlah default, derivasi mnemonic, dan seed phrase",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Jumlah & Pola Derivasi") {
                DebouncedNumberField("Jumlah wallet (WALLET_COUNT)", cfg.walletCount.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setWalletCount(v.coerceIn(1, 100000)) } }
                }
                FlopSwitchRow(
                    title = "Satu mnemonic per wallet",
                    subtitle = "ON: tiap wallet mnemonic unik. OFF: turunkan dari master mnemonic (//hard junction).",
                    checked = cfg.oneSeedPerWallet,
                ) { state.edit { setOneSeedPerWallet(it) } }
                FlopSwitchRow(
                    title = "Auto-generate DID",
                    subtitle = "Buat dokumen DID otomatis saat wallet dibuat.",
                    checked = cfg.didAutogen,
                ) { state.edit { setDidAutogen(it) } }
            }
        }

        item {
            SectionCard("Master Mnemonic") {
                HintText(
                    "Kosong = mode satu seed per wallet. Master mnemonic dipakai untuk " +
                        "derivasi hard-junction (master//N) — jangan bagikan ke siapa pun.",
                )
                // v1.7.1: field edit — sebelumnya hanya bisa dilihat/disalin,
                // tidak ada cara mengatur master mnemonic dari UI (fitur
                // "derivasi master//N" diiklankan toggle tapi tak terpakai).
                var mnemonicText by remember(cfg.masterMnemonic) { mutableStateOf(cfg.masterMnemonic) }
                OutlinedTextField(
                    value = mnemonicText,
                    onValueChange = { mnemonicText = it },
                    label = { Text("Master mnemonic (12/24 kata, opsional)") },
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = {
                    val cleaned = mnemonicText.trim()
                    if (cleaned.isBlank()) {
                        state.edit { setMasterMnemonic("") }
                        banner = BannerKind.INFO to "master mnemonic dikosongkan — kembali ke mode satu seed per wallet."
                    } else {
                        val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
                        if (words.size != 12 && words.size != 24) {
                            banner = BannerKind.WARN to "mnemonic harus 12 atau 24 kata (terdeteksi ${words.size})."
                        } else {
                            state.edit { setMasterMnemonic(cleaned) }
                            banner = BannerKind.SUCCESS to "master mnemonic disimpan — wallet baru (saat one-seed OFF) diturunkan dari mnemonic ini."
                        }
                    }
                }) { Text("Simpan master mnemonic") }
                if (showMnemonic) {
                    // v1.12 (security R1): mnemonic tidak lagi dirender polos —
                    // tampil masked "kata pertama …4 kata tengah… kata terakhir"
                    // (12/24 kata penuh hanya terlihat di field edit user sendiri).
                    val words = cfg.masterMnemonic.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val masked = when {
                        cfg.masterMnemonic.isBlank() -> "(kosong — belum diatur)"
                        words.size <= 3 -> "${words.first()} … ${words.last()}"
                        else -> "${words.first()} … ${words[words.size / 2]} … ${words.last()} (${words.size} kata)"
                    }
                    MonoText(masked, maxLines = 4)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            if (cm != null && cfg.masterMnemonic.isNotBlank()) {
                                // v1.12 (security R1): label netral + tandai
                                // sensitive di Android 13+ (EXTRA_IS_SENSITIVE)
                                // agar isi tidak terlihat di panel clipboard.
                                val clip = android.content.ClipData.newPlainText("teks", cfg.masterMnemonic)
                                if (android.os.Build.VERSION.SDK_INT >= 33) {
                                    clip.description.extras = android.os.PersistableBundle().apply {
                                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                                cm.setPrimaryClip(clip)
                                banner = BannerKind.SUCCESS to "mnemonic disalin ke clipboard"
                            } else {
                                banner = BannerKind.WARN to "tidak ada yang disalin — mnemonic kosong"
                            }
                        }) { Text("Salin") }
                        Button(onClick = { showMnemonic = false }) { Text("Sembunyikan") }
                    }
                } else {
                    OutlinedButton(onClick = {
                        if (cfg.masterMnemonic.isBlank()) {
                            banner = BannerKind.WARN to "master mnemonic belum diatur — tidak ada yang ditampilkan"
                        } else {
                            showMnemonic = true
                            banner = BannerKind.INFO to "mnemonic terlihat — jauhkan dari mata orang lain"
                        }
                    }) { Text("Tampilkan mnemonic") }
                }
                HintText(
                    "Mnemonic per wallet dilihat lewat tab Wallets (rahasia, terenkripsi di wallets.json).",
                )
                banner?.let { StatusBanner(it.first, it.second) }
            }
        }

        item {
            SectionCard("Konfirmasi") {
                HintText(
                    "Mengurangi jumlah wallet TIDAK menghapus wallet lama — data di wallets.json " +
                        "tetap utuh; hanya wallet baru yang dibuat mengikuti jumlah ini.",
                )
            }
        }
    }
}
