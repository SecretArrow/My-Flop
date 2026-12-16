package com.flop.airdrop.ui.screens.panes

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.service.AirplaneAccessibilityService
import com.flop.airdrop.service.Notifications
import com.flop.airdrop.ui.SettingsItemActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * PermissionsPane (v1.5) — Pusat Perizinan: status granted/diminta untuk
 * POST_NOTIFICATIONS, ignore battery optimization, accessibility (mode
 * pesawat), dan storage (All files access / legacy WRITE). Tanpa dependency
 * eksternal: launcher ActivityResultContracts + checkSelfPermission ditulis
 * sendiri di sini.
 *
 * Perbaikan v1.5 (bug "pusat perizinan tidak berfungsi"):
 *  - Status dibaca ulang OTOMATIS saat kembali dari Settings Android
 *    (observer lifecycle ON_RESUME menaikkan counter refresh).
 *  - Notifikasi: tombol tes saat sudah granted, deteksi tolak permanen
 *    (2x ditolak) → tawarkan buka Pengaturan Aplikasi, plus tombol kecil
 *    "Buka pengaturan" sebagai aksi sekunder.
 *  - Accessibility: pakai kelas di paket `service` (pindahan dari engine)
 *    + tombol "Panduan" ke pane panduan a11y.
 *  - Baterai: fallback saat halaman per-app tidak ada + hint Autostart
 *    (MIUI/EMUI) saat sudah dikecualikan.
 *  - Penyimpanan: badge OK/TERBATAS mencerminkan status nyata, tombol
 *    membuka "All files access" di Android 11+ / minta WRITE di bawahnya.
 *  - Banner ringkasan "N/4 izin siap" (SUCCESS bila semua OK).
 */
@Composable
fun PermissionsPane(onExit: () -> Unit) {
    val context = LocalContext.current

    // Dialog rationale: teks yang sedang diminta (null = tertutup).
    var rationaleFor by remember { mutableStateOf<String?>(null) }

    // v1.12: feedback inline via StatusBanner (kontrak app "tanpa Toast") —
    // dulu 10+ Toast.makeText di pane ini; Toast hilang saat user pindah
    // layar dan tidak bisa dibaca ulang.
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Berapa kali permintaan POST_NOTIFICATIONS ditolak user. Setelah 2x
    // Android menganggap permanen — dialog sistem tidak muncul lagi.
    var notifDeniedCount by remember { mutableStateOf(0) }

    // Counter refresh: naik saat status harus dibaca ulang (aksi klik, hasil
    // launcher, dan ON_RESUME). Semua snapshot status di bawah memakai
    // remember(refresh) sehingga benar-benar dihitung ulang tiap perubahan.
    var refresh by remember { mutableStateOf(0) }

    // Refresh otomatis: user pulang dari Settings → window re-focus →
    // ON_RESUME → refresh++ → semua status stale langsung diperbarui.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Helper status sederhana (pengganti accompanist — DILARANG dependency baru).
    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // ---------- Snapshot status — semuanya remember(refresh) ----------
    val sdkBelow33 = Build.VERSION.SDK_INT < 33
    val notifGranted = remember(refresh) { granted(Manifest.permission.POST_NOTIFICATIONS) }
    val notifOk = sdkBelow33 || notifGranted // Android < 13: izin otomatis
    val notifPermDenied = !sdkBelow33 && !notifGranted && notifDeniedCount >= 2
    val batteryIgnoring = remember(refresh) {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }
    val a11yOn = remember(refresh) { AirplaneAccessibilityService.isEnabled(context) }
    // Status nyata penyimpanan: API 30+ → All files access; API 29- → WRITE granted.
    val storageFull = remember(refresh) { FileGateway.isFullStorageAccess(context) }
    val storageSummary = remember(refresh) { FileGateway.publicStorageSummary(context) }

    // ---------- Launcher permission runtime ----------
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        if (!ok) notifDeniedCount++ // akumulasi untuk deteksi tolak permanen
        refresh++
    }
    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        banner = if (ok) {
            BannerKind.SUCCESS to "Izin penyimpanan diberikan"
        } else {
            BannerKind.WARN to "Izin penyimpanan ditolak — atur via Pengaturan Aplikasi bila perlu"
        }
        refresh++
    }

    // ---------- Aksi bersama ----------
    // Buka halaman detail app (Pengaturan Aplikasi) — jalan keluar satu-satunya
    // saat izin ditolak permanen (dialog runtime tidak akan muncul lagi).
    fun openAppDetails() {
        val i = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(i) }
            .onSuccess { banner = BannerKind.INFO to "Membuka Pengaturan Aplikasi…" }
            .onFailure { banner = BannerKind.ERROR to "Gagal membuka Pengaturan Aplikasi" }
    }

    // Kirim notifikasi tes (channel status) supaya user bisa memverifikasi
    // izin notifikasi benar-benar berfungsi.
    fun sendTestNotification() {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                9901,
                Notifications.statusNotification(context, "Tes notifikasi FLOP", "Notifikasi berfungsi ✓"),
            )
        }
        banner = BannerKind.SUCCESS to "Notifikasi tes terkirim"
    }

    // Ringkasan banner: jumlah izin OK dari total 4 baris.
    val okCount = listOf(notifOk, batteryIgnoring, a11yOn, storageFull).count { it }

    PaneScaffold(
        header = "Pusat Perizinan",
        subtitle = "Status izin runtime & layanan yang dibutuhkan app",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                if (okCount == 4) BannerKind.SUCCESS else BannerKind.INFO,
                if (okCount == 4) {
                    "4/4 izin siap — semua izin berfungsi. Status diperiksa ulang otomatis setelah kembali dari Settings."
                } else {
                    "$okCount/4 izin siap — sebagian izin (baterai, accessibility, penyimpanan) diatur lewat Settings Android. Status diperiksa ulang otomatis setelah kembali."
                },
            )
            // v1.12: banner feedback aksi izin (pengganti Toast).
            banner?.let { StatusBanner(it.first, it.second) }
        }

        // ---------- Notifikasi (POST_NOTIFICATIONS, Android 13+) ----------
        item {
            FlopListRow(
                leading = Icons.Filled.Notifications,
                title = "Notifikasi",
                subtitle = when {
                    sdkBelow33 -> "Android < 13: izin otomatis diberikan — ketuk untuk mengirim notifikasi tes."
                    notifGranted -> "Izin diberikan — ketuk untuk mengirim notifikasi tes."
                    else -> "POST_NOTIFICATIONS — wajib agar status worker & alert kritis tampil."
                },
                trailing = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlopBadge(
                            when {
                                sdkBelow33 -> "OTOMATIS"
                                notifGranted -> "GRANTED"
                                else -> "DIMINTA"
                            },
                            ok = notifOk,
                        )
                        MiniOutlinedButton("Buka pengaturan") { openAppDetails() }
                    }
                },
                onClick = {
                    when {
                        // Sudah granted (atau < 13): verifikasi dengan notifikasi tes.
                        notifOk -> sendTestNotification()
                        // Ditolak permanen: dialog sistem tak akan muncul lagi —
                        // langsung arahkan ke Pengaturan Aplikasi.
                        notifPermDenied -> openAppDetails()
                        else -> rationaleFor =
                            "Notifikasi dipakai untuk status worker faucet, ringkasan batch, dan alert kritis (crash). " +
                                "Tanpa izin ini kamu tidak akan melihat notifikasi app."
                    }
                },
            )
        }

        // Kartu peringatan tolak permanen (muncul setelah 2x ditolak).
        if (notifPermDenied) {
            item {
                SectionCard("Izin notifikasi ditolak permanen") {
                    StatusBanner(
                        BannerKind.WARN,
                        "Izin ditolak permanen — buka Pengaturan Aplikasi, lalu izinkan Notifikasi. Dialog izin sistem tidak akan muncul lagi.",
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = { openAppDetails() }) {
                        Text("Buka Pengaturan Aplikasi", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // ---------- Baterai (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) ----------
        item {
            FlopListRow(
                leading = Icons.Filled.BatteryFull,
                title = "Baterai tanpa optimasi",
                subtitle = if (batteryIgnoring) {
                    "App dikecualikan dari Doze — worker latar belakang lebih stabil."
                } else {
                    "Lepaskan optimasi baterai agar worker tidak dibunuh sistem."
                },
                trailing = { FlopBadge(if (batteryIgnoring) "GRANTED" else "DIMINTA", ok = batteryIgnoring) },
                onClick = {
                    val i = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}"),
                    )
                    try {
                        context.startActivity(i)
                        banner = BannerKind.INFO to "Membuka pengaturan baterai…"
                    } catch (e: ActivityNotFoundException) {
                        // OEM tanpa dialog per-app: coba daftar umum, lalu beri tahu manual.
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                        banner = BannerKind.WARN to "Buka Pengaturan > Baterai manual"
                    }
                    refresh++
                },
            )
        }

        // Hint tambahan saat sudah dikecualikan: sebagian ROM punya pengaturan lain.
        if (batteryIgnoring) {
            item {
                HintText(
                    "Catatan: sebagian MIUI/EMUI juga memerlukan izin \"Autostart\" di Pengaturan Aplikasi " +
                        "agar worker tetap hidup setelah reboot."
                )
            }
        }

        // ---------- Accessibility (mode pesawat) ----------
        item {
            FlopListRow(
                leading = Icons.Filled.Accessibility,
                title = "Accessibility (Mode Pesawat)",
                subtitle = if (a11yOn) {
                    "Service \"My Flop (Mode Pesawat)\" aktif — rotasi via gesture siap."
                } else {
                    "Aktifkan service \"My Flop (Mode Pesawat)\" di Settings Android > Accessibility."
                },
                trailing = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlopBadge(if (a11yOn) "AKTIF" else "DIMINTA", ok = a11yOn)
                        MiniOutlinedButton("Panduan") {
                            context.startActivity(
                                Intent(context, SettingsItemActivity::class.java)
                                    .putExtra(SettingsItemActivity.EXTRA_PANE, SettingsItemActivity.PANE_A11Y_GUIDE)
                            )
                        }
                    }
                },
                onClick = {
                    banner = BannerKind.INFO to "Membuka pengaturan Accessibility…"
                    com.flop.airdrop.FlopApp.instance.engine.airplane.openAccessibilitySettings()
                    refresh++
                },
            )
        }

        // ---------- Penyimpanan (All files access / legacy WRITE) ----------
        item {
            FlopListRow(
                leading = Icons.Filled.SdStorage,
                title = "Penyimpanan",
                subtitle = if (storageFull) {
                    "Export siap — $storageSummary."
                } else if (Build.VERSION.SDK_INT >= 30) {
                    "Belum ada akses penuh — export lewat MediaStore. Ketuk untuk membuka pengaturan \"All files access\". Status: $storageSummary."
                } else {
                    "Izin WRITE belum diberikan — ketuk untuk meminta. Status: $storageSummary."
                },
                trailing = { FlopBadge(if (storageFull) "OK" else "TERBATAS", ok = storageFull) },
                onClick = {
                    when {
                        storageFull ->
                            banner = BannerKind.INFO to "Akses penyimpanan sudah OK — tidak perlu diatur lagi"
                        Build.VERSION.SDK_INT >= 30 -> {
                            // API 30+: halaman "All files access" per-app.
                            // FileGateway sudah fallback ke daftar semua app bila OEM
                            // tidak punya halaman per-app; jaga-jaga tetap sediakan intent manual.
                            val i = FileGateway.manageStorageIntent(context) ?: Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.fromParts("package", context.packageName, null),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(i) }
                                .onSuccess { banner = BannerKind.INFO to "Membuka pengaturan penyimpanan…" }
                                .onFailure { banner = BannerKind.ERROR to "Gagal membuka — atur via Pengaturan Aplikasi > Izin" }
                        }
                        else -> {
                            // API 29-: manageStorageIntent null — minta WRITE runtime.
                            banner = BannerKind.INFO to "Meminta izin penyimpanan…"
                            storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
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
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                    onDismiss = { rationaleFor = null },
                )
            }
        }
    }
}

/** Tombol outline kecil untuk aksi sekunder di slot trailing baris (hemat ruang). */
@Composable
private fun MiniOutlinedButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        modifier = Modifier.height(32.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

/** Kartu rationale: alasan izin + tombol "Minta izin" / "Batal". */
@Composable
private fun SectionCardRationale(text: String, onRequest: () -> Unit, onDismiss: () -> Unit) {
    SectionCard("Mengapa izin ini dibutuhkan?") {
        StatusBanner(BannerKind.INFO, text)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRequest) {
                Text("Minta izin", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = onDismiss) {
                Text("Batal", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
