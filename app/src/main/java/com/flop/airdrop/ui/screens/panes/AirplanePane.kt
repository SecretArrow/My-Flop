package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.clickable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.AirplaneMethod
import com.flop.airdrop.engine.AirplaneState
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.SettingsItemActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * AirplanePane (v1.9) — pusat kontrol otomasi Mode Pesawat:
 *  - toggle aktifkan otomasi + pilihan metode (auto/root/a11y/manual).
 *  - status real-time: state pesawat (Settings.Global), fase rotator,
 *    ketersediaan tiap metode (hanya tawarkan yang benar-benar didukung).
 *  - tombol tes ON/OFF (test cycle ringan via transport, bukan full rotasi),
 *    tes service a11y (buka Accessibility Settings), diagnostik lengkap.
 *  - knob: retry, timeout operasi, settle ON/OFF, timeout manual, auto-recover.
 *  - status rotasi terakhir + error detail.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AirplanePane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val rotator = engine.airplane
    val scope = rememberCoroutineScope()
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    val rotatorState by rotator.state.collectAsState()
    var refresh by remember { mutableStateOf(0) }

    // Status live: state pesawat sekarang (sumber: Settings.Global via rotator).
    val airplaneNow = rotatorState.airplaneNow
    val a11yEnabledNow = remember(refresh, rotatorState.phase) { rotator.isA11yAvailable() }
    // v1.12: probe root (`su -c true`) HANYA sekali per pembukaan pane —
    // dulu dieksekusi tiap 2 detik oleh LaunchedEffect(refresh), mem-spawn
    // binary su berulang di perangkat non-root. Refresh eksplisit tetap
    // bisa lewat tombol "Refresh status" di bawah.
    var rootAvailable by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) { rootAvailable = rotator.isRootAvailable() }

    // Auto-refresh tiap 2s selama pane terbuka (state pesawat bisa berubah
    // oleh user/sistem kapan saja; jangan tampilkan stale).
    LaunchedEffect(Unit) {
        while (true) {
            refresh++
            delay(2000)
        }
    }

    PaneScaffold(
        header = "Mode Pesawat",
        subtitle = "Otomasi ON/OFF untuk rotasi IP — koordinasi penuh dengan tugas network",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Semua metode memverifikasi state NYATA (Settings.Global) — tidak ada sukses palsu. " +
                    "Rotasi menunggu tugas network aktif selesai dulu (lease).",
            )
        }

        // ================= AKTIVASI =================
        item {
            SectionCard("Otomasi") {
                FlopSwitchRow(
                    title = "Aktifkan otomasi Mode Pesawat",
                    subtitle = "Saat IP perlu berganti: tunggu tugas network selesai → ON → tunggu → OFF → verifikasi IP.",
                    checked = cfg.airplaneEnabled,
                ) { state.edit { setAirplaneEnabled(it) } }

                if (cfg.airplaneEnabled) {
                    Text("Metode toggle:", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(
                            "auto" to "Otomatis",
                            "adb_root" to "Root (su)",
                            "accessibility" to "Accessibility",
                            "manual" to "Manual",
                        ).forEach { (value, label) ->
                            FilterChip(
                                selected = cfg.airplaneMethod == value,
                                onClick = { state.edit { setAirplaneMethod(value) } },
                                label = { Text(label) },
                            )
                        }
                    }
                    HintText(
                        "Otomatis: root bila tersedia → accessibility bila aktif → manual. " +
                            "Metode eksplisit gagal jujur (tidak diam-diam pindah metode).",
                    )
                }
            }
        }

        // ================= STATUS REAL-TIME =================
        item {
            SectionCard("Status perangkat") {
                FlopBadge(
                    when (airplaneNow) {
                        AirplaneState.ON -> "MODE PESAWAT: ON"
                        AirplaneState.OFF -> "MODE PESAWAT: OFF"
                        else -> "STATE TIDAK TERBACA"
                    },
                    ok = airplaneNow != AirplaneState.ON,
                )
                Spacer(Modifier.height(6.dp))
                Text("Fase rotator: ${rotatorState.phase.name}", style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Root: ${when (rootAvailable) { null -> "memeriksa…"; true -> "tersedia"; false -> "tidak" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = when (rootAvailable) {
                        true -> MaterialTheme.colorScheme.primary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    "Accessibility: ${if (a11yEnabledNow) "aktif & terhubung" else "belum aktif"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (a11yEnabledNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.clickable { rotator.openAccessibilitySettings() },
                )
                Text(
                    "Manual: selalu tersedia",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (rotatorState.rotating) {
                    StatusBanner(BannerKind.WARN, "Rotasi sedang berjalan — fase ${rotatorState.phase.name}. Jangan matikan app.")
                }
                rotatorState.lastError?.let {
                    StatusBanner(BannerKind.WARN, "Kegagalan terakhir: $it")
                }
            }
        }

        // ================= TES =================
        item {
            SectionCard("Tes & Diagnostik") {
                val busy = rotatorState.rotating || rotatorState.waitingManual
                if (busy) {
                    StatusBanner(BannerKind.WARN, "Operasi sedang berjalan — tombol tes nonaktif sampai selesai.")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        scope.launch {
                            val r = rotator.rotateOnce("tes dari Settings (pane Mode Pesawat)")
                            refresh++
                            if (!r.ok) LogHub.fail("tes rotasi gagal: ${r.error}")
                        }
                    }) { Text("Tes rotasi penuh") }
                    OutlinedButton(enabled = !busy, onClick = {
                        scope.launch { rotator.testToggle("pane-tes") ; refresh++ }
                    }) { Text("Tes ON/OFF ringan") }
                    OutlinedButton(onClick = {
                        // v1.12: root + a11y di-probe ulang di sini (bukan
                        // otomatis tiap 2s) — refresh eksplisit oleh user.
                        scope.launch { rootAvailable = rotator.isRootAvailable() }
                        refresh++
                    }) { Text("Refresh status") }
                }
                Spacer(Modifier.height(4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { rotator.openAccessibilitySettings() }) {
                        Text("Buka Settings > Accessibility")
                    }
                    OutlinedButton(onClick = { rotator.openAirplaneSettings() }) {
                        Text("Buka pengaturan pesawat")
                    }
                    OutlinedButton(onClick = {
                        context.startActivity(
                            android.content.Intent(context, SettingsItemActivity::class.java)
                                .putExtra(SettingsItemActivity.EXTRA_PANE, SettingsItemActivity.PANE_DIAGNOSTICS)
                        )
                    }) { Text("Diagnostik lengkap") }
                }
            }
        }

        // ================= KNOB =================
        item {
            SectionCard("Kontrol operasi") {
                DebouncedNumberField("Retry per toggle (0-5)", cfg.airplaneRetryMax.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneRetryMax(v.coerceIn(0, 5)) } }
                }
                DebouncedNumberField("Timeout operasi (detik, 30-600)", cfg.airplaneOpTimeoutSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneOpTimeoutSec(v.coerceIn(30, 600)) } }
                }
                DebouncedNumberField("Tahan ON / settle ON (detik, 2-60)", cfg.airplaneSettleOnSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneSettleOnSec(v.coerceIn(2, 60)) } }
                }
                DebouncedNumberField("Settle OFF / tunggu online (detik, 5-120)", cfg.airplaneSettleOffSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneSettleOffSec(v.coerceIn(5, 120)) } }
                }
                DebouncedNumberField("Timeout manual user (detik, 30-600)", cfg.airplaneManualTimeoutSec.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneManualTimeoutSec(v.coerceIn(30, 600)) } }
                }
                FlopSwitchRow(
                    title = "Auto-recover (paksa OFF saat gagal)",
                    subtitle = "Bila operasi gagal saat pesawat ON: best-effort mengembalikan OFF agar network tidak tertinggal putus.",
                    checked = cfg.airplaneAutoRecover,
                ) { state.edit { setAirplaneAutoRecover(it) } }
                DebouncedNumberField("Batas rotasi per jam (0 = tanpa batas)", cfg.airplaneMaxRotationsPerHour.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAirplaneMaxRotationsPerHour(v.coerceIn(0, 60)) } }
                }
                HintText(
                    "Kalibrasi koordinat tidak diperlukan lagi (v1.9): service a11y mencari tile pesawat " +
                        "berdasarkan label multi-bahasa, bukan koordinat buta.",
                )
            }
        }

        // ================= RIWAYAT =================
        item {
            SectionCard("Rotasi terakhir") {
                val last = rotatorState.lastRotation
                if (last == null) {
                    HintText("Belum ada rotasi tercatat.")
                } else {
                    MonoText(
                        "#${last.seq} ${last.methodUsed} — ${if (last.ok) "OK" else "GAGAL"}\n" +
                            "IP ${last.ipBefore ?: "?"} → ${last.ipAfter ?: "?"}",
                        maxLines = 4,
                    )
                    last.error?.let { e ->
                        MonoText("error: $e", maxLines = 4, color = MaterialTheme.colorScheme.error)
                    }
                    if (last.phases.isNotEmpty()) {
                        MonoText("fase: ${last.phases.joinToString(" → ")}", maxLines = 3)
                    }
                }
            }
        }
    }
}
