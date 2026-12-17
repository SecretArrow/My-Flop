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
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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

    // v1.17: feedback inline via StatusBanner (semua aksi chip/refresh).
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Status live: state pesawat sekarang (sumber: Settings.Global via rotator).
    val airplaneNow = rotatorState.airplaneNow
    val a11yEnabledNow = remember(refresh, rotatorState.phase) { rotator.isA11yAvailable() }
    // v1.12: probe root (`su -c true`) HANYA sekali per pembukaan pane —
    // dulu dieksekusi tiap 2 detik oleh LaunchedEffect(refresh), mem-spawn
    // binary su berulang di perangkat non-root. Refresh eksplisit tetap
    // bisa lewat tombol "Refresh status" di bawah.
    // v1.19.2: varian Lite TIDAK pernah mem-probe (tidak ada eksekusi `su`).
    var rootAvailable by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        rootAvailable = if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) false else rotator.isRootAvailable()
    }

    // Auto-refresh tiap 2s selama pane terbuka (state pesawat bisa berubah
    // oleh user/sistem kapan saja; jangan tampilkan stale).
    LaunchedEffect(Unit) {
        while (true) {
            refresh++
            delay(2000)
        }
    }

    // v1.17: refresh status saat user PULANG dari Settings Android (grant
    // root Magisk / aktifkan a11y) — pola PermissionsPane ON_RESUME:
    // window re-focus → refresh++ → root/a11y dibaca ulang (a11y lewat
    // remember(refresh); root lewat probe di bawah).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
                        // v1.19.2: varian LITE — chip "Root (su)" tidak ditawarkan
                        // (transport root selalu unavailable; pilih a11y/manual).
                        listOfNotNull(
                            "auto" to "Otomatis",
                            if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) null
                            else "adb_root" to "Root (su)",
                            "accessibility" to "Accessibility",
                            "manual" to "Manual",
                        ).forEach { (value, label) ->
                            FilterChip(
                                selected = cfg.airplaneMethod == value,
                                onClick = {
                                    state.edit { setAirplaneMethod(value) }
                                    // v1.17: feedback inline per chip (kontrak
                                    // "tanpa Toast" — banner StatusBanner).
                                    // v1.19.2: chip Root tidak ada di varian
                                    // Lite → branch ini tak terjangkau, tapi
                                    // tetap di-guard dari eksekusi probe `su`.
                                    if (value == "adb_root" && !com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
                                        // v1.17: DENIED ber-TTL — grant Magisk
                                        // belakangan tidak menunggu TTL: RESET
                                        // probe lalu probe ulang SEKARANG.
                                        scope.launch {
                                            rotator.resetRootProbe()
                                            rootAvailable = rotator.isRootAvailable()
                                            banner = if (rootAvailable == true) {
                                                BannerKind.SUCCESS to
                                                    "Metode Root (su) aktif — grant su terbaca tersedia."
                                            } else {
                                                BannerKind.WARN to
                                                    "Root (su) tetap tidak tersedia — grant root belum " +
                                                        "diberikan (buka Magisk → Superuser → izinkan app), " +
                                                        "lalu Refresh status."
                                            }
                                        }
                                    } else if (value == "accessibility" && !rotator.isA11yAvailable()) {
                                        banner = BannerKind.WARN to
                                            "Service Accessibility belum aktif — ketuk baris " +
                                                "\"Accessibility\" di Status di bawah (atau tombol " +
                                                "\"Buka Settings > Accessibility\") untuk membuka " +
                                                "pengaturannya."
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                    HintText(
                        if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
                            // v1.19.2: varian Lite — tanpa root.
                            "Otomatis: accessibility bila aktif → manual. " +
                                "Varian Lite tidak memakai root/su (varian Full punya opsi Root)."
                        } else {
                            "Otomatis: root bila tersedia → accessibility bila aktif → manual. " +
                                "Metode eksplisit gagal jujur (tidak diam-diam pindah metode)."
                        },
                    )
                }
            }
        }

        // ================= STATUS REAL-TIME =================
        item {
            SectionCard("Status perangkat") {
                // v1.17: feedback inline semua aksi pane (chip / refresh).
                banner?.let { (kind, msg) -> StatusBanner(kind, msg) }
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
                // v1.19.2: status Root hanya di varian Full — di Lite transport
                // root tidak pernah di-probe (tidak ada eksekusi `su` sama sekali).
                if (!com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
                    Text(
                        "Root: ${when (rootAvailable) { null -> "memeriksa…"; true -> "tersedia"; false -> "tidak" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = when (rootAvailable) {
                            true -> MaterialTheme.colorScheme.primary
                            false -> MaterialTheme.colorScheme.error
                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    // v1.17: root belum grant → WARN + petunjuk (bukan diam).
                    if (rootAvailable == false) {
                        StatusBanner(
                            BannerKind.WARN,
                            "Root belum di-grant — metode Root (su) tidak akan bekerja sampai " +
                                "Magisk/superuser mengizinkan app. Setelah grant, ketuk Refresh status " +
                                "(probe cache di-reset otomatis) atau pilih ulang chip Root (su).",
                        )
                    }
                } else {
                    Text(
                        "Root: tidak tersedia (varian Lite)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "Accessibility: ${if (a11yEnabledNow) "aktif & terhubung" else "belum aktif"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (a11yEnabledNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.clickable { rotator.openAccessibilitySettings() },
                )
                // v1.17: a11y off → WARN + akses cepat ke Settings a11y.
                if (!a11yEnabledNow) {
                    StatusBanner(
                        BannerKind.WARN,
                        "Service Accessibility belum aktif — metode Accessibility tidak bisa " +
                            "men-toggle pesawat. Buka Settings Android > Accessibility > " +
                            "\"My Flop (Mode Pesawat)\" lalu aktifkan.",
                    )
                    OutlinedButton(onClick = { rotator.openAccessibilitySettings() }) {
                        Text("Buka Settings > Accessibility")
                    }
                }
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
                        // v1.17: RESET probe cache dulu supaya DENIED
                        // berumur tidak menahan hasil (grant Magisk baru
                        // langsung terlihat tanpa menunggu TTL 30s).
                        // v1.19.2: varian Lite — jangan sentuh probe root.
                        scope.launch {
                            if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
                                rootAvailable = false
                            } else {
                                rotator.resetRootProbe()
                                rootAvailable = rotator.isRootAvailable()
                            }
                        }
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
