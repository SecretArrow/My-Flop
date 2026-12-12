package com.flop.airdrop.ui.screens.panes

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import com.flop.airdrop.ui.components.SectionCard

/**
 * PermissionsPane (v1.4) — Pusat Perizinan: status granted/diminta untuk
 * POST_NOTIFICATIONS, ignore battery optimization, accessibility (mode
 * pesawat), dan storage legacy. Tanpa dependency eksternal: launcher
 * ActivityResultContracts + checkSelfPermission ditulis sendiri di sini.
 */
@Composable
fun PermissionsPane(onExit: () -> Unit) {
    val context = LocalContext.current
    // Dialog rationale: teks yang sedang diminta (null = tertutup).
    var rationaleFor by remember { mutableStateOf<String?>(null) }

    // Helper status sederhana (pengganti accompanist — DILARANG dependency baru).
    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var notifGranted by remember { mutableStateOf(granted(Manifest.permission.POST_NOTIFICATIONS)) }
    var refresh by remember { mutableStateOf(0) }

    // Launcher permission runtime generik — hasilnya memicu refresh status.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { notifGranted = granted(Manifest.permission.POST_NOTIFICATIONS); refresh++ }

    PaneScaffold(
        header = "Pusat Perizinan",
        subtitle = "Status izin runtime & layanan yang dibutuhkan app",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Izin diperiksa langsung saat halaman ini dibuka; sebagian izin (baterai, accessibility) diatur lewat Settings Android.",
            )
        }

        // ---------- Notifikasi (POST_NOTIFICATIONS, Android 13+) ----------
        item {
            val sdkBelow33 = android.os.Build.VERSION.SDK_INT < 33
            FlopListRow(
                leading = Icons.Filled.Notifications,
                title = "Notifikasi",
                subtitle = if (sdkBelow33) {
                    "Android < 13: izin otomatis diberikan, tidak perlu diminta."
                } else {
                    "POST_NOTIFICATIONS — wajib agar status worker & alert kritis tampil."
                },
                trailing = {
                    FlopBadge(if (sdkBelow33) "OTOMATIS" else if (notifGranted) "GRANTED" else "DIMINTA", ok = sdkBelow33 || notifGranted)
                },
                onClick = {
                    if (!sdkBelow33 && !notifGranted) {
                        rationaleFor = "Notifikasi dipakai untuk status worker faucet, ringkasan batch, dan alert kritis (crash). Tanpa izin ini kamu tidak akan melihat notifikasi app."
                    }
                },
            )
        }

        // ---------- Baterai (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) ----------
        item {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val ignoring = remember(refresh) {
                pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            }
            FlopListRow(
                leading = Icons.Filled.BatteryFull,
                title = "Baterai tanpa optimasi",
                subtitle = if (ignoring) {
                    "App dikecualikan dari Doze — worker latar belakang lebih stabil."
                } else {
                    "Lepaskan optimasi baterai agar worker tidak dibunuh sistem."
                },
                trailing = { FlopBadge(if (ignoring) "GRANTED" else "DIMINTA", ok = ignoring) },
                onClick = {
                    val i = android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:${context.packageName}"),
                    )
                    runCatching { context.startActivity(i) }
                    refresh++
                },
            )
        }

        // ---------- Accessibility (mode pesawat) ----------
        item {
            val a11yOn = remember(refresh) {
                com.flop.airdrop.engine.AirplaneAccessibilityService.isEnabled(context)
            }
            FlopListRow(
                leading = Icons.Filled.Accessibility,
                title = "Accessibility (Mode Pesawat)",
                subtitle = if (a11yOn) {
                    "Service \"FLOP Airplane Toggle\" aktif — rotasi via gesture siap."
                } else {
                    "Aktifkan service \"FLOP Airplane Toggle\" di Settings Android > Accessibility."
                },
                trailing = { FlopBadge(if (a11yOn) "AKTIF" else "DIMINTA", ok = a11yOn) },
                onClick = {
                    com.flop.airdrop.FlopApp.instance.engine.airplane.openAccessibilitySettings()
                    refresh++
                },
            )
        }

        // ---------- Storage legacy (Android 9-) ----------
        item {
            val sdkBelow30 = android.os.Build.VERSION.SDK_INT < 30
            val summary = com.flop.airdrop.data.FileGateway.publicStorageSummary(context)
            FlopListRow(
                leading = Icons.Filled.SdStorage,
                title = "Penyimpanan",
                subtitle = if (sdkBelow30) {
                    "Legacy WRITE/READ_EXTERNAL_STORAGE — status: $summary"
                } else {
                    "Scoped storage: export via MediaStore/SAF — status: $summary"
                },
                trailing = {
                    FlopBadge(
                        if (summary.startsWith("Akses penuh") || sdkBelow30) "OK" else "TERBATAS",
                        ok = summary.startsWith("Akses penuh") || sdkBelow30,
                    )
                },
                onClick = {
                    com.flop.airdrop.data.FileGateway.manageStorageIntent(context)?.let {
                        runCatching { context.startActivity(it) }
                    }
                    refresh++
                },
            )
        }

        // ---------- Dialog rationale inline ----------
        if (rationaleFor != null) {
            item {
                SectionCardRationale(
                    text = rationaleFor ?: "",
                    onRequest = {
                        rationaleFor = null
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                    onDismiss = { rationaleFor = null },
                )
            }
        }
    }
}

/** Kartu rationale: alasan izin + tombol "Minta izin" / "Batal". */
@Composable
private fun SectionCardRationale(text: String, onRequest: () -> Unit, onDismiss: () -> Unit) {
    com.flop.airdrop.ui.components.SectionCard("Mengapa izin ini dibutuhkan?") {
        StatusBanner(BannerKind.INFO, text)
        Spacer(Modifier.height(6.dp))
        androidx.compose.foundation.layout.Row(
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.material3.OutlinedButton(onClick = onRequest) {
                Text("Minta izin", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
            }
            androidx.compose.material3.OutlinedButton(onClick = onDismiss) {
                Text("Batal", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
            }
        }
    }
}
