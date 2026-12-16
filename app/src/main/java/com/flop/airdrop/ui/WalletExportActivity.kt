package com.flop.airdrop.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.data.WalletIo
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WalletExportActivity (v1.14.3) — activity standalone "Export Wallet ke
 * File", dipindahkan dari tab Wallets (kini kebab menu pojok kanan atas →
 * "Export Wallet"). Pola onCreate sama dengan SettingsItemActivity /
 * WalletDetailActivity (enableEdgeToEdge wajib sebelum super.onCreate +
 * setContent). Isi:
 *  1. Section "Export Wallet ke File": tombol per mode — FULL_ENCRYPTED
 *     (JSON terenkripsi), PLAINTEXT & CSV (digated konfirmasi bahaya v1.12
 *     security R1 — seed phrase polos di Downloads publik), plus dua mode
 *     baru v1.14.3: WITH_BALANCE (hanya wallet bersaldo) & MINER_SPEND_FLOP
 *     (wallet yang berhasil belanja miner) — enum ditambahkan di WalletIo
 *     secara paralel (koordinator menggabungkan sebelum build).
 *  2. Section "Penyimpanan & Izin" (pindahan utuh dari tab Wallets): status
 *     akses file + tombol All files access.
 *  3. Flow backup wajib (extra EXTRA_FLOW == FLOW_OVERWRITE_BACKUP): banner
 *     WARN di atas section export; setelah export SUKSES (mode apa pun),
 *     setResult(RESULT_OK, EXTRA_EXPORT_DONE=true) lalu finish() — pemanggil
 *     (guard generate WalletsScreen) melanjutkan operasi timpa wallet.
 *
 * Semua feedback inline via StatusBanner (tanpa snackbar/toast); semua file
 * IO di Dispatchers.IO (pola exportJson lama tab Wallets).
 */
class WalletExportActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum super.onCreate + setContent (pola MainActivity) agar
        // konten tidak menabrak status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val flow = intent?.getStringExtra(EXTRA_FLOW)
        setContent {
            FlopTheme {
                WalletExportScreen(
                    requireBackup = flow == FLOW_OVERWRITE_BACKUP,
                    onBack = { finish() },
                    onBackupDone = {
                        // Kontrak flow backup: export sukses = backup selesai —
                        // pulangkan hasil ke pemanggil lalu tutup activity.
                        setResult(
                            RESULT_OK,
                            Intent().putExtra(EXTRA_EXPORT_DONE, true),
                        )
                        finish()
                    },
                )
            }
        }
    }

    companion object {
        /** Extra Intent: alur khusus activity ini (nilai FLOW_*). */
        const val EXTRA_FLOW = "flow"

        /** Flow: export sebagai backup WAJIB sebelum menimpa wallet. */
        const val FLOW_OVERWRITE_BACKUP = "overwrite-backup"

        /** Extra result: true bila export backup berhasil (hasil OK saja). */
        const val EXTRA_EXPORT_DONE = "exportDone"
    }
}

/**
 * Screen export (v1.14.3) — dipakai WalletExportActivity. [onBackupDone]
 * dipanggil HANYA pada flow backup wajib, setelah export sukses mode apa pun.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WalletExportScreen(
    requireBackup: Boolean,
    onBack: () -> Unit,
    onBackupDone: () -> Unit,
) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var fullAccess by remember { mutableStateOf(FileGateway.isFullStorageAccess(context)) }
    // v1.12 (security R1) — pindahan dari tab Wallets: export PLAINTEXT/CSV
    // menulis seed phrase polos ke Downloads publik — digated konfirmasi
    // bahaya dua langkah (pola danger-zone AccountPane).
    var pendingPlainMode by remember { mutableStateOf<WalletIo.ExportMode?>(null) }

    // v1.14.3: refresh status izin saat kembali dari Settings "All files
    // access" (pola ON_RESUME tab Wallets lama — kembali dari pengaturan
    // tidak memicu recompose apa pun).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                fullAccess = FileGateway.isFullStorageAccess(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /**
     * Export semua wallet ke Downloads/FLOP-Airdrop sesuai mode — pindahan
     * utuh exportJson lama dari tab Wallets (banner sukses/gagal + path
     * file hasil + reload tidak perlu di sini: daftar wallet ada di tab
     * Wallets yang reload sendiri saat ON_RESUME).
     */
    fun exportJson(mode: WalletIo.ExportMode) {
        busy = true
        scope.launch(Dispatchers.IO) {
            try {
                val current = engine.store.loadWallets()
                if (current.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        banner = BannerKind.ERROR to "Tidak ada wallet untuk diexport"
                    }
                    return@launch
                }
                val fileName = WalletIo.exportFileName(mode, System.currentTimeMillis())
                val content = WalletIo.export(current, mode)
                FileGateway.writePublicFile(context, fileName, content)
                    .onSuccess { path ->
                        withContext(Dispatchers.Main) {
                            banner = BannerKind.SUCCESS to "Export ${current.size} wallet → $path"
                            // v1.14.3: flow backup wajib — export sukses mode
                            // APA PUN = backup selesai; pulangkan OK ke pemanggil
                            // (guard generate) lalu tutup activity ini.
                            if (requireBackup) onBackupDone()
                        }
                    }
                    .onFailure { e ->
                        withContext(Dispatchers.Main) {
                            banner = BannerKind.ERROR to "Export gagal: ${e.message}"
                        }
                    }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to "Export gagal: ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { busy = false }
            }
        }
    }

    // v1.17.2 FIX insets: header keluar dari slot topBar Scaffold (slot topBar
    // tanpa padding system-bar; FlopHeaderBar Row polos → header tadinya
    // tergambar DI BELAKANG STATUS BAR). Kini item pertama di content
    // ber-innerPadding — pola PaneScaffold.
    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                FlopHeaderBar(
                    title = "Export Wallet",
                    subtitle = "Tulis daftar wallet ke Downloads/FLOP-Airdrop",
                    onBack = onBack,
                )
            }

            // ---------- Banner status ----------
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
                }
            }

            // -------------------------------------------------------------
            // Export wallet ke file lokal (pindahan dari tab Wallets).
            // -------------------------------------------------------------
            item {
                SectionCard("Export Wallet ke File") {
                    // v1.14.3: flow backup wajib (guard generate "Timpa") —
                    // banner peringatan di atas tombol mode supaya user tahu
                    // export ini syarat sebelum wallet lama ditimpa.
                    if (requireBackup) {
                        StatusBanner(
                            BannerKind.WARN,
                            "Backup wajib sebelum menimpa wallet. Export dulu, lalu kembali.",
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(onClick = { exportJson(WalletIo.ExportMode.FULL_ENCRYPTED) }, enabled = !busy) {
                            Text("JSON terenkripsi")
                        }
                        OutlinedButton(
                            onClick = { pendingPlainMode = WalletIo.ExportMode.PLAINTEXT },
                            enabled = !busy,
                        ) {
                            Text("JSON plaintext")
                        }
                        OutlinedButton(
                            onClick = { pendingPlainMode = WalletIo.ExportMode.CSV },
                            enabled = !busy,
                        ) {
                            Text("CSV")
                        }
                        // v1.14.3: dua mode export baru (enum WITH_BALANCE /
                        // MINER_SPEND_FLOP ditambahkan di WalletIo oleh task
                        // paralel — koordinator memastikan tergabung sebelum
                        // build; jangan menambah enum sendiri di sini).
                        OutlinedButton(
                            onClick = { exportJson(WalletIo.ExportMode.WITH_BALANCE) },
                            enabled = !busy,
                        ) {
                            Text("Hanya wallet bersaldo")
                        }
                        OutlinedButton(
                            onClick = { exportJson(WalletIo.ExportMode.MINER_SPEND_FLOP) },
                            enabled = !busy,
                        ) {
                            Text("Wallet yang berhasil belanja miner")
                        }
                    }
                    // v1.12 (security R1) — pindahan dari tab Wallets:
                    // konfirmasi bahaya untuk export seed polos (PLAINTEXT/CSV)
                    // — sebelumnya satu tap langsung menulis seed semua wallet
                    // ke Downloads publik tanpa konfirmasi apa pun.
                    pendingPlainMode?.let { mode ->
                        StatusBanner(
                            BannerKind.WARN,
                            "Export ${mode.name.lowercase()} menulis SEED PHRASE POLOS semua wallet " +
                                "ke Downloads/FLOP-Airdrop — bisa dibaca app lain dan terkirim ke cloud. " +
                                "Hapus file-nya setelah dipindah. Yakin lanjut?",
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OutlinedButton(onClick = { pendingPlainMode = null }) {
                                Text("Batal")
                            }
                            Button(onClick = {
                                val m = mode
                                pendingPlainMode = null
                                exportJson(m)
                            }) {
                                Text("Ya, export seed polos")
                            }
                        }
                    }
                    if (busy) LoadingRow("Menulis file…")
                }
            }

            // -------------------------------------------------------------
            // Kartu status penyimpanan & izin (pindahan dari tab Wallets,
            // v1.8.0 Minimalis tidak berlaku di sini — activity khusus).
            // -------------------------------------------------------------
            item {
                SectionCard("Penyimpanan & Izin") {
                    MonoText(
                        "Downloads/${FileGateway.PUBLIC_DIR_NAME} • ${FileGateway.publicStorageSummary(context)}",
                        maxLines = 2,
                    )
                    if (!fullAccess) {
                        StatusBanner(
                            BannerKind.WARN,
                            "Izin penuh belum diberikan — export tetap bisa via MediaStore",
                        )
                        OutlinedButton(onClick = {
                            try {
                                val intent = FileGateway.manageStorageIntent(context)
                                if (intent != null) {
                                    context.startActivity(intent)
                                } else {
                                    banner = BannerKind.WARN to
                                        "Android versi ini memakai izin penyimpanan biasa (tidak perlu All files access)"
                                }
                            } catch (e: Exception) {
                                banner = BannerKind.ERROR to "Tidak bisa membuka pengaturan: ${e.message}"
                            }
                        }) {
                            Text("Berikan akses file (All files access)")
                        }
                    }
                }
            }
        }
    }
}
