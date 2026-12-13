package com.flop.airdrop.ui.screens.panes

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.service.AirplaneAccessibilityService
import com.flop.airdrop.ui.SettingsItemActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch
import androidx.compose.material3.FilterChip

/**
 * AirplanePane (v1.7) — migrasi bagian rotasi Mode Pesawat dari section
 * "IP-Guard & Mode Pesawat" SettingsScreen v1.3.0: toggle aktif, selector
 * metode (manual / accessibility / adb_root / auto), grid ketersediaan live
 * tiap metode, banner peringatan bila metode terpilih belum tersedia,
 * kalibrasi tile + reset default, batas rotasi per jam, status a11y, dan
 * tombol tes rotasi.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AirplanePane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val rotator = engine.airplane
    val scope = rememberCoroutineScope()
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    // Status live rotator (enabled/method/rotating/waitingManual).
    val rotatorState by rotator.state.collectAsState()

    // Ketersediaan live tiap metode — dihitung ulang saat konfigurasi metode
    // berubah atau saat siklus rotasi selesai (a11y bisa baru diaktifkan).
    val rootAvailable = remember(cfg.airplaneMethod, rotatorState.rotating) { rotator.isRootAvailable() }
    val a11yAvailable = remember(cfg.airplaneMethod, rotatorState.rotating) {
        runCatching { AirplaneAccessibilityService.isEnabled(context) }.getOrDefault(false)
    }

    PaneScaffold(
        header = "Mode Pesawat",
        subtitle = "Rotasi IP otomatis untuk IP-Guard",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Rotasi Otomatis") {
                FlopSwitchRow(
                    title = "Rotasi otomatis via on/off Mode Pesawat",
                    subtitle = "Saat tugas wallet lain butuh IP berbeda: ON → tunggu → OFF → verifikasi.",
                    checked = cfg.airplaneEnabled,
                ) { state.edit { setAirplaneEnabled(it) } }

                if (cfg.airplaneEnabled) {
                    Text("Metode toggle Mode Pesawat:", style = MaterialTheme.typography.labelMedium)
                    // FlowRow: chip wrap ke baris baru di layar sempit
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(
                            "manual" to "Manual",
                            "accessibility" to "Accessibility",
                            "adb_root" to "Root (su)",
                            "auto" to "Otomatis (pilih yang tersedia)",
                        ).forEach { (value, label) ->
                            FilterChip(
                                selected = cfg.airplaneMethod == value,
                                onClick = { state.edit { setAirplaneMethod(value) } },
                                label = { Text(label) },
                            )
                        }
                    }

                    // Grid status ketersediaan live per metode (3 baris kecil).
                    val okColor = MaterialTheme.colorScheme.primary
                    val badColor = MaterialTheme.colorScheme.error
                    Text(
                        "Root: ${if (rootAvailable) "tersedia" else "tidak"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (rootAvailable) okColor else badColor,
                    )
                    Text(
                        "Accessibility: ${if (a11yAvailable) "aktif" else "belum aktif"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (a11yAvailable) okColor else badColor,
                    )
                    Text(
                        "Manual: selalu tersedia",
                        style = MaterialTheme.typography.labelSmall,
                        color = okColor,
                    )

                    // Peringatan bila metode terpilih belum tersedia di ponsel
                    // (tidak memblok pilihan — rotator sudah fallback ke manual).
                    val unavailableWarning = when (cfg.airplaneMethod) {
                        "accessibility" -> if (a11yAvailable) null else
                            "Metode Accessibility belum tersedia di ponsel ini — " +
                                "aktifkan dulu service di Settings > Accessibility / jatuh ke Manual saat rotasi."
                        "adb_root" -> if (rootAvailable) null else
                            "Metode Root (su) belum tersedia di ponsel ini — " +
                                "ponsel belum terdeteksi root / jatuh ke Manual saat rotasi."
                        else -> null
                    }
                    if (unavailableWarning != null) {
                        StatusBanner(BannerKind.WARN, unavailableWarning)
                    }

                    HintText(
                        "Root: otomatis penuh (butuh akses root). Accessibility: app men-tap " +
                            "ikon pesawat di quick settings. Manual: Anda toggle sendiri, app " +
                            "mendeteksi koneksi & lanjut otomatis. Otomatis: app memakai root " +
                            "bila ada, lalu accessibility bila service aktif, kalau tidak manual.",
                    )
                    when (cfg.airplaneMethod) {
                        "manual" -> MonoText(
                            "Manual: saat rotasi dibutuhkan, app menampilkan notifikasi + banner — " +
                                "ON-kan Mode Pesawat, tunggu ±5 detik, OFF-kan; app mendeteksi otomatis dan lanjut.",
                            maxLines = 5,
                        )
                        "accessibility" -> {
                            MonoText(
                                "Accessibility: app membuka quick settings lalu tap otomatis ikon pesawat. " +
                                "Aktifkan service \"FLOP Airplane Toggle\" di Settings Android > Accessibility dulu.",
                                maxLines = 5,
                            )
                            // Status a11y reaktif — pakai hasil cek live di atas.
                            Text(
                                if (a11yAvailable) "Service accessibility: AKTIF ✓"
                                else "Service accessibility: BELUM AKTIF — tap untuk membuka pengaturan",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (a11yAvailable) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error,
                                modifier = Modifier.clickable {
                                    rotator.openAccessibilitySettings()
                                },
                            )
                            // Tombol cepat: buka Settings > Accessibility langsung,
                            // atau buka pane panduan lengkap menyiapkan service a11y.
                            androidx.compose.foundation.layout.FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(onClick = {
                                    rotator.openAccessibilitySettings()
                                }) { Text("Buka Settings > Accessibility") }
                                OutlinedButton(onClick = {
                                    context.startActivity(
                                        Intent(context, SettingsItemActivity::class.java)
                                            .putExtra(
                                                SettingsItemActivity.EXTRA_PANE,
                                                SettingsItemActivity.PANE_A11Y_GUIDE,
                                            ),
                                    )
                                }) { Text("Panduan") }
                            }
                        }
                        "adb_root" -> MonoText(
                            "Root (su): butuh ponsel root — app menjalankan settings put global " +
                                "airplane_mode_on via su. Untuk non-root, pilih Manual/Accessibility.",
                            maxLines = 4,
                        )
                        "auto" -> MonoText(
                            "Otomatis: app memilih metode terbaik saat rotasi — root bila binary su " +
                                "ada, lalu accessibility bila service aktif, kalau tidak jatuh ke " +
                                "Manual (hasil pilihan dicatat sebagai AUTO→<METODE>).",
                            maxLines = 5,
                        )
                        else -> MonoText("metode tidak dikenal: ${cfg.airplaneMethod}", maxLines = 2)
                    }
                }
            }
        }

        item {
            SectionCard("Kalibrasi & Batas") {
                DebouncedNumberField("Kalibrasi ikon pesawat — X (px)", cfg.airplaneTileX.toInt().toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneTileX(v.toDouble().coerceIn(0.0, 4000.0)) } }
                }
                DebouncedNumberField("Kalibrasi ikon pesawat — Y (px)", cfg.airplaneTileY.toInt().toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneTileY(v.toDouble().coerceIn(0.0, 4000.0)) } }
                }
                DebouncedNumberField("Batas rotasi per jam (0 = tanpa batas)", cfg.airplaneMaxRotationsPerHour.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneMaxRotationsPerHour(v.coerceIn(0, 60)) } }
                }
                HintText(
                    "Koordinat = posisi ikon Mode Pesawat di quick settings (dipakai gesture a11y). " +
                        "Batas per jam mencegah siklus rotasi tanpa henti.",
                )
                HintText(
                    "Cara cepat menemukan koordinat: aktifkan Developer options > " +
                        "Show taps (Visual feedback for taps), buka quick settings, " +
                        "catat posisi (X, Y) di titik-tap ikon pesawat, lalu isi ke kolom di atas.",
                )
                OutlinedButton(onClick = {
                    state.edit {
                        setAirplaneTileX(100.0)
                        setAirplaneTileY(140.0)
                    }
                }) { Text("Reset kalibrasi (default 100/140)") }
            }
        }

        item {
            SectionCard("Status & Tes") {
                val busyRotating = rotatorState.rotating || rotatorState.waitingManual
                FlopBadge(
                    when {
                        rotatorState.rotating -> "ROTASI BERJALAN"
                        rotatorState.waitingManual -> "MENUNGGU MANUAL ON/OFF"
                        rotatorState.enabled -> "SIAP (${rotatorState.method.displayName()})"
                        else -> "NONAKTIF"
                    },
                    ok = rotatorState.enabled && !busyRotating,
                )
                Spacer(Modifier.height(6.dp))
                if (rotatorState.rotations.isNotEmpty()) {
                    val last = rotatorState.rotations.last()
                    MonoText(
                        "rotasi terakhir #${last.seq}: ${last.methodUsed} " +
                            "ok=${last.ok} ${last.ipBefore ?: "?"}→${last.ipAfter ?: "?"}",
                        maxLines = 3,
                    )
                    // Metode terakhir yang benar-benar dipakai + error bila gagal.
                    MonoText("metode terakhir dipakai: ${last.methodUsed}", maxLines = 2)
                    if (last.error != null && !last.ok) {
                        MonoText(
                            "error: ${last.error}",
                            maxLines = 4,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    HintText("Belum ada rotasi tercatat sekarang.")
                }
                OutlinedButton(onClick = {
                    scope.launch { rotator.rotateOnce("tes manual dari Settings") }
                }) { Text("Tes rotasi sekarang") }
            }
        }
    }
}
