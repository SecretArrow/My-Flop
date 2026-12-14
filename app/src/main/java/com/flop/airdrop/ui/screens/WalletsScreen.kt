@file:OptIn(ExperimentalLayoutApi::class)

package com.flop.airdrop.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletIo
import com.flop.airdrop.ui.WalletDetailActivity
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wallets: daftar wallet + generate + import (teks & file) + generate DID +
 * export/import ke penyimpanan lokal (Downloads/FLOP-Airdrop) + kartu status
 * izin penyimpanan. Semua feedback inline via StatusBanner (tanpa
 * snackbar/toast/dialog); semua file IO di Dispatchers.IO.
 *
 * v1.5.4: pusat pemilihan wallet yang diproses (mode akun + centang /
 * radio) kini DI SINI — sebelumnya di Dashboard. Config reactive via
 * snapshotFlow (centang langsung terlihat), tombol aksi FlowRow agar
 * tidak terpotong di layar sempit.
 *
 * v1.6.0: (1) section baru "Cek Cepat" (SectionCard "Cek Saldo &
 * Voucher") — tombol cek saldo & voucher wallet terpilih sesuai mode
 * akun (pola konsisten dengan tab Worker); (2) klik baris wallet kini
 * SELALU membuka WalletDetailActivity (extra address) — pemilihan via
 * checkbox/radioButton di trailing yang punya handler sendiri.
 */
@Composable
fun WalletsScreen() {
    val context = LocalContext.current
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    var wallets by remember { mutableStateOf<List<Wallet>>(emptyList()) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    // v1.6.0: state sibuk untuk dua tombol "Cek Cepat" (saldo & voucher)
    // wallet terpilih — pola sama dengan tab Worker.
    var busyBalance by remember { mutableStateOf(false) }
    var busyVoucher by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    // v1.14 (spec main.js §3): kunci legacy FLOP_SECRETS_KEY — hanya perlu untuk
    // file Node LAMA yang field rahasianya masih enc:v1 (key = master key env,
    // BUKAN keystorePassword). Berlaku untuk import file maupun import teks.
    var legacyKey by remember { mutableStateOf("") }
    // v1.12 (security R1): export PLAINTEXT/CSV menulis seed phrase polos ke
    // Downloads publik — kini digated dialog konfirmasi bahaya dua langkah.
    // FITUR TETAP ADA, hanya digated konfirmasi (pola danger-zone AccountPane).
    var pendingPlainMode by remember { mutableStateOf<WalletIo.ExportMode?>(null) }
    var fullAccess by remember { mutableStateOf(FileGateway.isFullStorageAccess(context)) }
    // v1.8.0: density UI — Minimalis menyembunyikan hint/kartu sekunder,
    // Detail menampilkan alamat penuh & hash tx tanpa elipsis.
    val density = LocalUiDensity.current

    // v1.5.4: config REACTIVE — snapshotFlow dari DataStore, bukan
    // runBlocking{snapshot()} sekali di composition (penyebab utama fitur
    // pilih wallet "tidak berfungsi": klik checkbox menulis ke DataStore
    // tapi UI tak pernah recompose, jadi centang tak muncul & tombol
    // terlihat mati). Sekarang setiap set*() langsung tercermin di UI.
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }
    val selected: Set<String> = cfg.selectedWalletAddresses

    // v1.13: deklarasi harus di atas pemanggil — local function Kotlin tidak
    // mendukung forward reference (DisposableEffect di bawah memanggil ini).
    fun reload() {
        scope.launch(Dispatchers.IO) {
            val w = engine.store.loadWallets()
            withContext(Dispatchers.Main) { wallets = w }
        }
    }

    // Refresh status izin setiap kali screen jadi aktif lagi (kembali dari
    // Settings "All files access" tidak memicu recompose apa pun).
    // v1.12: reload() juga dipanggil di sini — WalletDetailActivity bisa
    // mengubah data wallet (mis. rename/faucet); sebelumnya disk read
    // dijalankan langsung di body komposisi pada SETIAP recomposisi.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                fullAccess = FileGateway.isFullStorageAccess(context)
                reload()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // v1.12: side-effect dipindah keluar dari body komposisi — dulu
    // reload() dieksekusi tiap recomposisi (disk read berulang).
    LaunchedEffect(Unit) { reload() }

    /** Export semua wallet ke Downloads/FLOP-Airdrop sesuai mode. */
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
                            reload()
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

    // Import dari file via SAF (OpenDocument). Baca teks, parse lewat
    // WalletIo.importFromText (dedup konsisten dengan import teks), lalu
    // simpan bila ada wallet baru.
    val importFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch(Dispatchers.IO) {
                try {
                    FileGateway.readTextFromUri(context, uri)
                        .onSuccess { txt ->
                            val (baru, res) = WalletIo.importFromText(
                                txt, engine.store.loadWallets(), legacyKey.ifBlank { null },
                            )
                            if (res.imported > 0) {
                                engine.store.saveWallets(baru)
                                // v1.13: refresh set alamat own-wallet recovery —
                                // import runtime tidak lagi membuat false-confirm.
                                engine.recovery.ownWalletAddresses = baru.map { it.address }.toSet()
                            }
                            val base = when {
                                res.imported > 0 ->
                                    BannerKind.SUCCESS to "Import: ${res.imported} baru, ${res.skipped} dilewati"
                                else ->
                                    BannerKind.WARN to "Tidak ada wallet baru (${res.skipped} dilewati)"
                            }
                            val msg = if (res.errors.isNotEmpty()) {
                                base.first to "${base.second} — ${res.errors.first()}"
                            } else {
                                base
                            }
                            withContext(Dispatchers.Main) {
                                banner = msg
                                reload()
                            }
                        }
                        .onFailure { e ->
                            withContext(Dispatchers.Main) {
                                banner = BannerKind.ERROR to "Baca file gagal: ${e.message}"
                            }
                        }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        banner = BannerKind.ERROR to "Import gagal: ${e.message}"
                    }
                } finally {
                    withContext(Dispatchers.Main) { busy = false }
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            // v1.8.0: Minimalis — subjudul header disembunyikan.
            FlopHeaderBar("Dompet", if (density.isCompact) null else "Kelola wallet, export/import, dan DID")
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
            }
        }

        // -------------------------------------------------------------
        // Kartu status penyimpanan & izin
        // -------------------------------------------------------------
        // v1.8.0: Minimalis — kartu konfigurasi sekunder disembunyikan
        // (aksi export/import utama di bawah tetap tampil).
        if (!density.isCompact) {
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

        // -------------------------------------------------------------
        // Export wallet ke file lokal
        // -------------------------------------------------------------
        item {
            SectionCard("Export Wallet ke File") {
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
                }
                // v1.12 (security R1): konfirmasi bahaya untuk export seed
                // polos — sebelumnya satu tap langsung menulis seed semua
                // wallet ke Downloads publik tanpa konfirmasi apa pun.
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
        // Import wallet dari file / teks
        // -------------------------------------------------------------
        item {
            SectionCard("Import Wallet dari File") {
                OutlinedButton(
                    onClick = { importFileLauncher.launch(arrayOf("*/*")) },
                    enabled = !busy,
                ) {
                    Text("Pilih File (JSON/CSV)")
                }
                // v1.14: kunci legacy di LUAR if(showImport) — supaya alur import
                // FILE juga bisa mengisinya (file picker tidak lewat field teks).
                OutlinedTextField(
                    value = legacyKey,
                    onValueChange = { legacyKey = it },
                    label = { Text("FLOP_SECRETS_KEY legacy (opsional — file enc:v1)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                OutlinedButton(onClick = { showImport = !showImport }, enabled = !busy) {
                    Text(if (showImport) "Tutup Import dari teks" else "Import dari teks")
                }
                if (showImport) {
                    OutlinedTextField(
                        value = importText,
                        onValueChange = { importText = it },
                        label = { Text("JSON / CSV / mnemonic,address per baris") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    Button(onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val existing = engine.store.loadWallets()
                                val (baru, res) = WalletIo.importFromText(
                                    importText, existing, legacyKey.ifBlank { null },
                                )
                                if (res.imported > 0) {
                                    engine.store.saveWallets(baru)
                                    // v1.13: refresh set alamat own-wallet recovery.
                                    engine.recovery.ownWalletAddresses = baru.map { it.address }.toSet()
                                }
                                val base = when {
                                    res.imported > 0 ->
                                        BannerKind.SUCCESS to "Import: ${res.imported} wallet baru, ${res.skipped} dilewati"
                                    else ->
                                        BannerKind.WARN to "Tidak ada yang diimpor (${res.skipped} dilewati)"
                                }
                                val msg = if (res.errors.isNotEmpty()) {
                                    base.first to "${base.second} — ${res.errors.first()}"
                                } else {
                                    base
                                }
                                withContext(Dispatchers.Main) {
                                    banner = msg
                                    importText = ""; showImport = false; reload()
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "Import gagal: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    }, enabled = !busy && importText.isNotBlank()) { Text("Import sekarang") }
                }
            }
        }

        // -------------------------------------------------------------
        // Kartu kontrol wallet lama (Generate + DID) — v1.5.1 dipindah ke
        // "Aksi Wallet" (dengan ikon) di atas daftar; kartu ini dihapus.
        // -------------------------------------------------------------

        // -------------------------------------------------------------
        // Mode akun & pilihan wallet (v1.5.4 — dipindah dari Dashboard ke
        // sini sesuai permintaan user: fitur menandai wallet milik tab
        // Wallets). Config kini reactive (snapshotFlow), jadi centang /
        // radio / chips langsung tercermin tanpa reload.
        // -------------------------------------------------------------
        item {
            SectionCard("Wallet yang Diproses") {
                // v1.8.0: Minimalis — hint penjelasan disembunyikan (chips
                // mode tetap tampil); Detail — alamat aktif tanpa elipsis.
                if (!density.isCompact) {
                    MonoText(
                        "Pilih wallet mana yang boleh diproses faucet, belanja, refill, " +
                            "dan worker — semua fitur mengikuti mode ini.",
                        maxLines = 2,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        AccountMode.AUTOMATIC to "Semua Wallet",
                        AccountMode.MANUAL to "Satu Wallet",
                        AccountMode.SELECTED to "Pilih Sendiri",
                    ).forEach { (value, label) ->
                        FilterChip(
                            selected = cfg.accountMode == value,
                            onClick = { scope.launch { engine.settings.setAccountMode(value) } },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                // v1.8.0: Minimalis — teks penjelasan mode disembunyikan.
                if (!density.isCompact) {
                    when (cfg.accountMode) {
                        AccountMode.AUTOMATIC ->
                            MonoText("Mode Automatic — semua wallet diproses.", maxLines = 2)
                        AccountMode.MANUAL -> {
                            if (wallets.isEmpty()) {
                                MonoText("Belum ada wallet — generate di bawah dulu.", maxLines = 2)
                            } else {
                                // v1.8.0: Detail — alamat wallet aktif ditampilkan penuh.
                                val aktif = when {
                                    cfg.activeWalletAddress.isBlank() -> "belum dipilih"
                                    density.showRaw -> cfg.activeWalletAddress
                                    else -> cfg.activeWalletAddress.take(16) + "…"
                                }
                                MonoText(
                                    // v1.12: klik baris membuka detail (v1.6.0)
                                    // — satu-satunya cara set aktif adalah
                                    // radio di kanan baris; hint lama mengajarkan
                                    // aksi yang salah.
                                    "Mode Satu Wallet — ketuk tombol radio di kanan baris untuk menjadikannya aktif ($aktif):",
                                    maxLines = 2,
                                )
                            }
                        }
                        AccountMode.SELECTED -> {
                            if (wallets.isEmpty()) {
                                MonoText("Belum ada wallet — generate di bawah dulu.", maxLines = 2)
                            } else {
                                MonoText(
                                    "Mode Pilih Sendiri — centang wallet yang ingin diproses " +
                                        "(${selected.size}/${wallets.size} terpilih):",
                                    maxLines = 2,
                                )
                            }
                        }
                        else -> MonoText("mode tidak dikenal: ${cfg.accountMode}", maxLines = 2)
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // Bar aksi cepat wallet — ikon: pilih semua / kosongkan / balik
        // pilihan (aktif saat mode "Pilih Sendiri") + generate & DID.
        // v1.5.4: FlowRow (bukan Row) agar tombol tidak terpotong di layar
        // sempit — perbaikan layout "Kosongkan" yang clamp di kanan.
        // -------------------------------------------------------------
        item {
            SectionCard("Aksi Wallet") {
                val inSelectedMode = cfg.accountMode == AccountMode.SELECTED
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconActionButton(
                        icon = Icons.Filled.SelectAll,
                        label = "Pilih semua",
                        contentDesc = "Pilih semua wallet untuk diproses",
                        enabled = !busy && wallets.isNotEmpty() && inSelectedMode,
                    ) {
                        scope.launch {
                            engine.settings.setAccountMode(AccountMode.SELECTED)
                            engine.settings.setSelectedWalletAddresses(wallets.map { it.address }.toSet())
                        }
                    }
                    IconActionButton(
                        icon = Icons.Filled.Deselect,
                        label = "Kosongkan",
                        contentDesc = "Batalkan semua pilihan wallet",
                        enabled = !busy && selected.isNotEmpty(),
                    ) {
                        scope.launch { engine.settings.setSelectedWalletAddresses(emptySet()) }
                    }
                    IconActionButton(
                        icon = Icons.Filled.FlipCameraAndroid,
                        label = "Balik",
                        contentDesc = "Balik pilihan wallet (yang terpilih jadi tidak, sebaliknya)",
                        enabled = !busy && wallets.isNotEmpty() && inSelectedMode,
                    ) {
                        scope.launch {
                            val inverted = wallets.map { it.address }.filter { it !in selected }.toSet()
                            engine.settings.setSelectedWalletAddresses(inverted)
                        }
                    }
                }
                // v1.8.0: Minimalis — hint status pilihan disembunyikan.
                if (!density.isCompact) {
                    if (!inSelectedMode && cfg.accountMode != AccountMode.MANUAL) {
                        MonoText(
                            "Tombol pilihan aktif setelah mode \"Pilih Sendiri\" dipilih di atas.",
                            maxLines = 2,
                        )
                    } else if (inSelectedMode) {
                        MonoText("${selected.size}/${wallets.size} wallet terpilih untuk diproses", maxLines = 1)
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val cfgSnap = engine.settings.snapshot()
                                engine.walletManager.ensureWallets(
                                    targetCount = cfgSnap.walletCount,
                                    oneSeedPerWallet = cfgSnap.oneSeedPerWallet,
                                    masterMnemonic = cfgSnap.masterMnemonic.ifBlank { null },
                                    didAutogen = cfgSnap.didAutogen,
                                    didStorePrivateKey = cfgSnap.didStorePrivateKey,
                                    backup = cfgSnap.backupOnOverwrite,
                                )
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.SUCCESS to "Wallet siap (${engine.store.loadWallets().size} total)"
                                    reload()
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "Gagal generate: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    }, enabled = !busy) {
                        Icon(Icons.Filled.Add, contentDescription = "Generate wallet baru")
                        Spacer(Modifier.width(4.dp)); Text("Generate")
                    }
                    OutlinedButton(onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val res = engine.walletManager.generateMissingDids(
                                    engine.store.loadWallets().toMutableList(),
                                    engine.settings.snapshot().didStorePrivateKey,
                                )
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.SUCCESS to "DID: ${res.first} generated, ${res.second} sudah ada, ${res.third} gagal"
                                    reload()
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "Gagal generate DID: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    }, enabled = !busy) {
                        Icon(Icons.Filled.Key, contentDescription = "Generate DID")
                        Spacer(Modifier.width(4.dp)); Text("DID")
                    }
                }
                if (busy) LoadingRow("Menjalankan operasi wallet…")
            }
        }

        // -------------------------------------------------------------
        // Cek Cepat (v1.6.0) — cek saldo & voucher hanya untuk wallet
        // terpilih sesuai mode akun: FaucetEngine.checkAll* memakai
        // AccountMode.select(cfg, store), jadi cakupannya sama dengan
        // tab "Wallet yang Diproses" di atas. Pola konsisten dengan
        // section "Cek Saldo & Voucher" di tab Worker.
        // -------------------------------------------------------------
        item {
            SectionCard("Cek Saldo & Voucher") {
                FlopListRow(
                    leading = Icons.Filled.Bolt,
                    title = "Cek saldo wallet terpilih",
                    // v1.8.0: Minimalis — subjudul hint disembunyikan.
                    subtitle = if (density.isCompact) null else "Saldo live semua wallet sesuai mode akun",
                    trailing = { FlopBadge(if (busyBalance) "Jalan" else "Siap", ok = !busyBalance) },
                    onClick = {
                        if (!busyBalance) {
                            busyBalance = true
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val result = engine.faucet.checkAllBalances(
                                        onProgress = { _, _ -> },
                                        shouldStop = null,
                                    )
                                    engine.refreshBalanceSummary()
                                    withContext(Dispatchers.Main) {
                                        banner = BannerKind.SUCCESS to
                                            "Saldo ${result.size} wallet diperbarui — total %.4f FLOP"
                                                .format(engine.balanceFlow.value.totalFlop)
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        banner = BannerKind.ERROR to "Cek saldo gagal: ${e.message}"
                                    }
                                } finally {
                                    withContext(Dispatchers.Main) { busyBalance = false }
                                }
                            }
                        }
                    },
                )
                if (busyBalance) LoadingRow("Cek saldo berjalan…")
                FlopListRow(
                    leading = Icons.Filled.WaterDrop,
                    title = "Cek voucher wallet terpilih",
                    // v1.8.0: Minimalis — subjudul hint disembunyikan.
                    subtitle = if (density.isCompact) null else "Voucher live semua wallet sesuai mode akun",
                    trailing = { FlopBadge(if (busyVoucher) "Jalan" else "Siap", ok = !busyVoucher) },
                    onClick = {
                        if (!busyVoucher) {
                            busyVoucher = true
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val v = engine.faucet.checkAllVouchers(
                                        onProgress = { _, _ -> },
                                        shouldStop = null,
                                    )
                                    if (v.isEmpty()) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.WARN to "Tidak ada voucher ditemukan"
                                        }
                                    } else {
                                        val total = v.values.sum()
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to
                                                "Voucher ${v.size} wallet terakhir: %.4f FLOP total"
                                                    .format(total)
                                        }
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        banner = BannerKind.ERROR to "Cek voucher gagal: ${e.message}"
                                    }
                                } finally {
                                    withContext(Dispatchers.Main) { busyVoucher = false }
                                }
                            }
                        }
                    },
                )
                if (busyVoucher) LoadingRow("Cek voucher berjalan…")
            }
        }

        // -------------------------------------------------------------
        // Daftar wallet — FlopListRow + FlopBadge status faucet v1.3.0.
        // v1.5.4: radio (mode Satu) / checkbox (mode Pilih Sendiri) kini
        // REACTIVE — state dari cfg snapshotFlow, klik widget menulis ke
        // DataStore dan UI langsung memperbarui centang.
        // v1.6.0: klik BARIS kini selalu membuka WalletDetailActivity
        // (bukan toggle pilihan) — pemilihan tetap lewat checkbox/radio
        // di trailing yang punya handler sendiri.
        // -------------------------------------------------------------
        val selectMode = cfg.accountMode == AccountMode.SELECTED
        val manualMode = cfg.accountMode == AccountMode.MANUAL
        items(wallets, key = { it.id }) { w ->
            val okStatus = w.faucetStatus == "success"
            val checked = w.address in selected
            // v1.8.0: Detail — hash tx tampil penuh (tanpa take(10)).
            val txHash =
                if (density.showRaw) (w.faucetTxHash ?: "-")
                else (w.faucetTxHash?.take(10) ?: "-")
            FlopListRow(
                leading = Icons.Filled.AccountBalanceWallet,
                // v1.12: alamat SS58 ±48 char membuat baris 2-3 baris teks di
                // layar sempit — Standart ringkas (take(10)…takeLast(4)),
                // Detail tetap penuh (kontrak density v1.8.0).
                title = "#${w.id} " + (if (density.showRaw) w.address else "${w.address.take(10)}…${w.address.takeLast(4)}"),
                // v1.8.0: Minimalis — subjudul metadata wallet disembunyikan.
                subtitle = if (density.isCompact) null else
                    "DID: ${w.did?.let { "ada" } ?: "belum"} • tx: $txHash • attempts: ${w.faucetAttempts ?: 0}",
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (selectMode) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { want ->
                                    scope.launch {
                                        val next = if (want) selected + w.address else selected - w.address
                                        engine.settings.setSelectedWalletAddresses(next)
                                    }
                                },
                            )
                        }
                        if (manualMode) {
                            RadioButton(
                                selected = w.address == cfg.activeWalletAddress,
                                onClick = {
                                    scope.launch { engine.settings.setActiveWalletAddress(w.address) }
                                },
                            )
                        }
                        FlopBadge(w.faucetStatus ?: "-", ok = okStatus)
                    }
                },
                // v1.6.0: klik baris SELALU membuka detail wallet. Toggle
                // pilihan lama (checkbox selectMode / radio manualMode)
                // dihapus dari row — Checkbox & RadioButton di trailing
                // sudah punya handler sendiri, jadi pemilihan wallet
                // tetap berfungsi penuh lewat widget-nya.
                onClick = {
                    context.startActivity(
                        Intent(context, WalletDetailActivity::class.java)
                            .putExtra(WalletDetailActivity.EXTRA_ADDRESS, w.address)
                    )
                },
            )
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}

/**
 * Tombol ikon + label kecil (v1.5.1) — dipakai bar aksi wallet:
 * pilih semua / kosongkan / balik pilihan. Outlined agar ringan di daftar.
 */
@Composable
private fun IconActionButton(
    icon: ImageVector,
    label: String,
    contentDesc: String?,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(onClick = onClick, enabled = enabled) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, contentDescription = contentDesc, modifier = Modifier.size(20.dp))
            Spacer(Modifier.height(2.dp))
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}
