package com.flop.airdrop.ui.screens.panes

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
import com.flop.airdrop.engine.AirplaneAccessibilityService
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
 * AirplanePane (v1.4) — migrasi bagian rotasi Mode Pesawat dari section
 * "IP-Guard & Mode Pesawat" SettingsScreen v1.3.0: toggle aktif, radio metode
 * (adb_root / accessibility / manual), kalibrasi tile, batas rotasi per jam,
 * status service a11y (baca runCatching), dan tombol tes rotasi.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AirplanePane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    // Status live rotator (enabled/method/rotating/waitingManual).
    val rotatorState by engine.airplane.state.collectAsState()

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
                    // FlowRow: chip wrap ke baris baru di layar sempit (v1.5)
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(
                            "manual" to "Manual",
                            "accessibility" to "Accessibility",
                            "adb_root" to "Root (ADB)",
                        ).forEach { (value, label) ->
                            androidx.compose.material3.FilterChip(
                                selected = cfg.airplaneMethod == value,
                                onClick = { state.edit { setAirplaneMethod(value) } },
                                label = { Text(label) },
                            )
                        }
                    }
                    HintText(
                        "Root: otomatis penuh (butuh akses root). Accessibility: app men-tap " +
                            "ikon pesawat di quick settings. Manual: Anda toggle sendiri, app " +
                            "mendeteksi koneksi & lanjut otomatis.",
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
                            // Status a11y reaktif — dibaca ulang tiap metode/aktifitas berubah.
                            val a11yOn = androidx.compose.runtime.remember(cfg.airplaneMethod, rotatorState.rotating) {
                                runCatching { AirplaneAccessibilityService.isEnabled(context) }.getOrDefault(false)
                            }
                            Text(
                                if (a11yOn) "Service accessibility: AKTIF ✓"
                                else "Service accessibility: BELUM AKTIF — tap untuk membuka pengaturan",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (a11yOn) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error,
                                modifier = Modifier.clickable {
                                    engine.airplane.openAccessibilitySettings()
                                },
                            )
                        }
                        "adb_root" -> MonoText(
                            "Root (ADB): butuh ponsel root — app menjalankan settings put global " +
                                "airplane_mode_on via su. Untuk non-root, pilih Manual/Accessibility.",
                            maxLines = 4,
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
            }
        }

        item {
            SectionCard("Status & Tes") {
                val busyRotating = rotatorState.rotating || rotatorState.waitingManual
                FlopBadge(
                    when {
                        rotatorState.rotating -> "ROTASI BERJALAN"
                        rotatorState.waitingManual -> "MENUNGGU MANUAL ON/OFF"
                        rotatorState.enabled -> "SIAP (${rotatorState.method.name})"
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
                } else {
                    HintText("Belum ada rotasi tercatat sekarang.")
                }
                OutlinedButton(onClick = {
                    scope.launch { engine.airplane.rotateOnce("tes manual dari Settings") }
                }) { Text("Tes rotasi sekarang") }
            }
        }
    }
}
