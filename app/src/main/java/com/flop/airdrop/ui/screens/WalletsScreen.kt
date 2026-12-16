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
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.data.VoucherWalletEntry
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.ui.WalletDetailActivity
import com.flop.airdrop.ui.WalletExportActivity
import com.flop.airdrop.ui.WalletImportActivity
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.formatFlopShort
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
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
 *
 * v1.14.3: export/import & kartu "Penyimpanan & Izin" DIPINDAH ke activity
 * khusus (WalletExportActivity / WalletImportActivity) yang dibuka lewat
 * kebab menu (MoreVert) pojok kanan atas — tab ini kini fokus daftar &
 * aksi wallet. Tombol Generate kini DIGUARD: bila sudah ada wallet, dialog
 * Timpa (wajib backup dulu via WalletExportActivity flow "overwrite-backup")
 * / Tambahkan (perilaku lama) / Batal. Reload daftar saat kembali dari
 * activity import tetap via ON_RESUME (DisposableEffect v1.12 di bawah).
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
    // v1.14.3 (inkremental cek saldo): progres teks "12/40 wallet • 3.21 FLOP"
    // + log hasil terbaru (max 6 baris terakhir ditampilkan). String kosong =
    // belum pernah dicek sesi ini (tampilan ringkasan disembunyikan).
    var checkProgress by remember { mutableStateOf("") }
    var checkLog by remember { mutableStateOf(listOf<String>()) }
    // v1.14.3 (inkremental): counter numerik done/total — dipakai FlopProgress
    // determinate di panel progres (teks saja tak bisa dihitung persentasenya).
    var checkDone by remember { mutableStateOf(0) }
    var checkTotal by remember { mutableStateOf(0) }
    // v1.14.3 (inkremental cek voucher): pola sama — progres teks
    // "12/40 wallet • 1.75 FLOP voucher" + log per wallet.
    var voucherProgress by remember { mutableStateOf("") }
    var voucherLog by remember { mutableStateOf(listOf<String>()) }
    var voucherDone by remember { mutableStateOf(0) }
    var voucherTotal by remember { mutableStateOf(0) }
    // v1.14.3: state import (importText/showImport/legacyKey) & konfirmasi
    // export seed polos (pendingPlainMode) DIPINDAH ke WalletImportActivity /
    // WalletExportActivity — deklarasinya dihapus dari sini.
    var fullAccess by remember { mutableStateOf(FileGateway.isFullStorageAccess(context)) }
    // v1.14.3 (guard generate): dialog Timpa/Tambahkan/Batal saat klik Generate
    // padahal sudah ada wallet — sebelumnya satu tap langsung menjalankan
    // ensureWallets (menambah) tanpa konfirmasi apa pun.
    var showGenerateDialog by remember { mutableStateOf(false) }
    // v1.14.3: state cache balances.json & vouchers.json — sumber tampilan
    // saldo + voucher per wallet di baris daftar (mengganti FlopBadge status
    // faucet yang ambigu). Di-refresh oleh reload() bersama wallets.
    // Pola remember{} + reload() v1.12: jangan disk read di body komposisi
    // pada setiap recomposisi — initial value kosong, isi pertama datang
    // dari reload() (LaunchedEffect/ON_RESUME) di Dispatchers.IO.
    var balances by remember { mutableStateOf<Map<String, BalanceEntry>>(emptyMap()) }
    var vouchers by remember { mutableStateOf<Map<String, VoucherWalletEntry>>(emptyMap()) }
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
            // v1.14.3: muat ulang cache saldo & voucher bersama wallets —
            // cek cepat / sesi agent menulis balances.json & vouchers.json
            // lewat jalur engine, UI baris wallet ikut memperbarui.
            val b = engine.store.loadBalances()
            val v = engine.store.loadVouchers()
            withContext(Dispatchers.Main) {
                wallets = w
                balances = b
                vouchers = v
            }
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

    // v1.14.3: fungsi exportJson + launcher SAF importFileLauncher dihapus —
    // seluruh logika export/import kini di WalletExportActivity /
    // WalletImportActivity (dibuka via kebab menu atas). Reload daftar saat
    // kembali dari activity import tetap berjalan lewat ON_RESUME di atas.

    // v1.14.3 (guard generate): operasi TIMPA — buat daftar wallet baru
    // (walletCount buah) menggantikan seluruh wallets.json. Pola meniru
    // WalletManager.ensureWallets (createWallet + attachDid per wallet,
    // id mulai 0, UA dari useragents.txt) tapi mulai dari daftar KOSONG
    // lalu store.saveWallets — ensureWallets lama hanya MENAMBAH (tidak
    // pernah mengganti daftar existing), jadi overwrite diimplementasi
    // di sini secara eksplisit. Deklarasi sebelum launcher (v1.13: local
    // function Kotlin tidak mendukung forward reference).
    fun performOverwriteGenerate() {
        busy = true
        scope.launch(Dispatchers.IO) {
            try {
                val cfgSnap = engine.settings.snapshot()
                val userAgents = if (engine.store.userAgentsFile.exists())
                    engine.store.userAgentsFile.readLines().filter { it.isNotBlank() }.take(1000)
                else emptyList()
                val usedUa: MutableSet<String> = mutableSetOf()
                val fresh = mutableListOf<Wallet>()
                var nextId = 0
                while (fresh.size < cfgSnap.walletCount) {
                    val w = engine.walletManager.createWallet(
                        nextId,
                        cfgSnap.masterMnemonic.ifBlank { null },
                        cfgSnap.oneSeedPerWallet,
                        null,
                        userAgents,
                        usedUa,
                    )
                    if (cfgSnap.didAutogen) engine.walletManager.attachDid(
                        w, cfgSnap.didStorePrivateKey,
                    )
                    fresh.add(w)
                    nextId++
                }
                // Backup file lama (backup=true → .bak + timestamped) lalu
                // daftar baru MENGGANTIKAN wallets.json seluruhnya.
                engine.store.saveWallets(fresh, backup = true)
                // v1.13 (pola import): refresh set alamat own-wallet recovery.
                engine.recovery.ownWalletAddresses = fresh.map { it.address }.toSet()
                withContext(Dispatchers.Main) {
                    banner = BannerKind.SUCCESS to
                        "Wallet tertimpa: ${fresh.size} wallet baru dibuat (backup lama tersimpan)"
                    reload()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to "Gagal timpa wallet: ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { busy = false }
            }
        }
    }

    /**
     * v1.14.3 (guard generate): perilaku Generate LAMA (dipakai saat belum ada
     * wallet, atau pilihan "Tambahkan" di dialog) — ensureWallets mengisi
     * sampai walletCount (menambah, tidak pernah mengganti existing).
     */
    fun runLegacyGenerate() {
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
    }

    // v1.14.3 (guard generate): launcher backup wajib untuk operasi TIMPA —
    // membuka WalletExportActivity dengan flow "overwrite-backup"; bila user
    // menyelesaikan export (EXTRA_EXPORT_DONE), operasi timpa dilanjutkan.
    val exportBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val done = result.data?.getBooleanExtra(WalletExportActivity.EXTRA_EXPORT_DONE, false) == true
        if (result.resultCode == android.app.Activity.RESULT_OK && done) {
            performOverwriteGenerate()
        } else {
            // Backup tidak selesai (batal/pulang tanpa export) — jangan timpa.
            banner = BannerKind.WARN to "Timpa dibatalkan — backup export belum selesai"
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            // v1.14.3: kebab menu pojok kanan atas — export/import/penyimpanan
            // dipindah ke activity khusus; FlopHeaderBar sudah punya slot
            // `actions` (dipakai ProxyEditorActivity/WalletDetailScreen) jadi
            // ini perubahan paling minim invasif (tidak perlu parameter baru).
            var menuOpen by remember { mutableStateOf(false) }
            FlopHeaderBar(
                title = "Dompet",
                subtitle = if (density.isCompact) null else "Kelola wallet, export/import, dan DID",
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(
                            Icons.Filled.MoreVert,
                            contentDescription = "Menu lainnya (export, import, penyimpanan)",
                        )
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Export Wallet") },
                            onClick = {
                                menuOpen = false
                                context.startActivity(Intent(context, WalletExportActivity::class.java))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Import Wallet") },
                            onClick = {
                                menuOpen = false
                                // v1.14.3: setResult(RESULT_OK) dari activity saat
                                // import sukses; reload daftar tetap via ON_RESUME.
                                context.startActivity(Intent(context, WalletImportActivity::class.java))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Penyimpanan & Izin") },
                            onClick = {
                                menuOpen = false
                                // Kartu izin pindah ke activity export (satu tempat
                                // urusan penyimpanan publik).
                                context.startActivity(
                                    Intent(context, WalletExportActivity::class.java)
                                )
                            },
                        )
                    }
                },
            )
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
            }
        }

        // -------------------------------------------------------------
        // v1.14.3: section "Penyimpanan & Izin", "Export Wallet ke File",
        // dan "Import Wallet dari File" DIHAPUS dari tab ini — seluruhnya
        // dipindah ke WalletExportActivity / WalletImportActivity (dibuka
        // via kebab menu pojok kanan atas).
        // -------------------------------------------------------------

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
                        contentDesc = "Batalkan semua pilihan wallet",
                        enabled = !busy && selected.isNotEmpty(),
                    ) {
                        scope.launch { engine.settings.setSelectedWalletAddresses(emptySet()) }
                    }
                    IconActionButton(
                        icon = Icons.Filled.FlipCameraAndroid,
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
                    // v1.14.3 (guard generate): saat sudah ada wallet, klik
                    // Generate TIDAK langsung menjalankan apa pun — dialog
                    // Timpa (ganti semua, wajib backup dulu) / Tambahkan
                    // (perilaku ensureWallets lama) / Batal. Tanpa wallet
                    // existing, langsung generate (perilaku lama).
                    Button(onClick = {
                        if (wallets.isNotEmpty()) showGenerateDialog = true
                        else runLegacyGenerate()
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
        // v1.14.3 (guard generate): dialog Timpa/Tambahkan/Batal — tampil
        // bila Generate diklik saat sudah ada wallet. "Timpa" mewajibkan
        // backup dulu (launcher ke WalletExportActivity flow overwrite-
        // backup, operasi timpa jalan hanya bila export selesai);
        // "Tambahkan" = perilaku ensureWallets lama; "Batal" menutup.
        // -------------------------------------------------------------
        if (showGenerateDialog) {
            item {
                AlertDialog(
                    onDismissRequest = { showGenerateDialog = false },
                    title = { Text("Generate Wallet") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MonoText(
                                "Sudah ada ${wallets.size} wallet di daftar. " +
                                    "Timpa mengganti SEMUA wallet (wajib backup dulu); " +
                                    "Tambahkan melanjutkan perilaku lama (menambah hingga jumlah target).",
                                maxLines = 4,
                            )
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            showGenerateDialog = false
                            // Timpa = wajib backup: buka activity export dengan
                            // flow overwrite-backup; operasi timpa hanya berjalan
                            // bila user benar-benar menyelesaikan export di sana.
                            exportBackupLauncher.launch(
                                Intent(context, WalletExportActivity::class.java)
                                    .putExtra(
                                        WalletExportActivity.EXTRA_FLOW,
                                        WalletExportActivity.FLOW_OVERWRITE_BACKUP,
                                    )
                            )
                        }) { Text("Timpa (ganti semua)") }
                    },
                    dismissButton = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { showGenerateDialog = false }) {
                                Text("Batal")
                            }
                            OutlinedButton(onClick = {
                                showGenerateDialog = false
                                runLegacyGenerate()
                            }) { Text("Tambahkan") }
                        }
                    },
                )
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
                            // v1.14.3 (inkremental): snapshot wallet dibaca di thread
                            // utama SEBELUM masuk coroutine IO — idByAddress untuk
                            // baris log "#<id>" tidak membaca state Compose dari
                            // thread belakang.
                            val walletsSnap = wallets
                            // v1.14.3 (inkremental): reset progres + log tiap mulai
                            // cek — log hanya berisi hasil run terbaru. onClick bukan
                            // suspend, jadi reset berjalan di dalam coroutine IO di
                            // bawah (Main hop pertama sebelum cek dimulai).
                            scope.launch(Dispatchers.IO) {
                                withContext(Dispatchers.Main) {
                                    checkProgress = "0/0 wallet"
                                    checkLog = emptyList()
                                    checkDone = 0
                                    checkTotal = 0
                                }
                                try {
                                    // v1.14.3 (inkremental): snapshot id wallet dari
                                    // address — dipakai baris log "#<id>".
                                    val idByAddress = walletsSnap.associate { it.address to it.id }
                                    // v1.14.3 (inkremental): counter & akumulator lokal —
                                    // callback engine paralel per batch, tapi onProgress/
                                    // onEntry selalu datang dari mutex engine untuk saldo
                                    // (serial), jadi penjumlahan sederhana aman.
                                    var accFlop = 0.0
                                    val result = engine.faucet.checkAllBalances(
                                        onProgress = { d, t ->
                                            withContext(Dispatchers.Main) {
                                                checkDone = d
                                                checkTotal = t
                                                checkProgress =
                                                    "$d/${if (t > 0) t else "?"} wallet • " +
                                                        "%.2f FLOP".format(accFlop)
                                            }
                                        },
                                        shouldStop = null,
                                        onEntry = { addr, entry ->
                                            withContext(Dispatchers.Main) {
                                                // v1.14.3: state balances diupdate per
                                                // address SEGERA (copy map baru supaya
                                                // Compose recompose) — baris wallet di
                                                // bawah menampilkan saldo baru begitu ada
                                                // hasil, satu per satu, tanpa nunggu selesai.
                                                balances = balances + (addr to entry)
                                                val flop = entry.flop?.toDoubleOrNull()
                                                if (flop != null) accFlop += flop
                                                val id = idByAddress[addr] ?: "?"
                                                val line =
                                                    if (flop != null)
                                                        "#$id %.4f FLOP ✓".format(flop)
                                                    else
                                                        "#$id gagal: ${(entry.error ?: "?").take(40)}"
                                                // v1.14.3: baris log ringkas, max 6 terakhir.
                                                checkLog = (checkLog + line).takeLast(6)
                                                checkProgress =
                                                    "$checkDone/${if (checkTotal > 0) checkTotal else "?"} wallet • " +
                                                        "%.2f FLOP".format(accFlop)
                                            }
                                        },
                                    )
                                    engine.refreshBalanceSummary()
                                    withContext(Dispatchers.Main) {
                                        // v1.14.3: progres final = ringkasan terakhir
                                        // (tetap tampil setelah selesai sebagai "terakhir
                                        // dicek"), banner total dipertahankan (perilaku lama).
                                        checkProgress =
                                            "selesai: %.4f FLOP (${result.size} wallet)"
                                                .format(result.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum())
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
                // v1.14.3 (inkremental): LoadingRow saldo diganti panel progres —
                // MonoText progres (dari callback onProgress/onEntry) + FlopProgress
                // determinate (done/total dari state) bila total sudah diketahui; log
                // mono menampilkan 6 baris hasil terakhir. Saat tidak berjalan: baris
                // ringkasan terakhir dicek (teks progres final tetap tampil).
                if (checkProgress.isNotEmpty()) {
                    MonoText(
                        if (busyBalance) "cek saldo: $checkProgress" else "terakhir dicek (saldo): $checkProgress",
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (busyBalance && checkTotal > 0) {
                    FlopProgress(checkDone.toFloat() / checkTotal)
                }
                if (busyBalance && checkLog.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth()) {
                        checkLog.forEach { line ->
                            MonoText(line, maxLines = 1, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
                FlopListRow(
                    leading = Icons.Filled.WaterDrop,
                    title = "Cek voucher wallet terpilih",
                    // v1.8.0: Minimalis — subjudul hint disembunyikan.
                    subtitle = if (density.isCompact) null else "Voucher live semua wallet sesuai mode akun",
                    trailing = { FlopBadge(if (busyVoucher) "Jalan" else "Siap", ok = !busyVoucher) },
                    onClick = {
                        if (!busyVoucher) {
                            busyVoucher = true
                            // v1.14.3 (inkremental): snapshot wallet di thread utama
                            // sebelum coroutine IO — pola cek saldo di atas.
                            val walletsSnap = wallets
                            // v1.14.3 (inkremental): reset progres + log voucher tiap
                            // mulai cek — onClick bukan suspend, reset berjalan sebagai
                            // hop pertama coroutine IO di bawah (pola cek saldo).
                            scope.launch(Dispatchers.IO) {
                                withContext(Dispatchers.Main) {
                                    voucherProgress = "0/0 wallet"
                                    voucherLog = emptyList()
                                    voucherDone = 0
                                    voucherTotal = 0
                                }
                                try {
                                    // v1.14.3 (inkremental): snapshot id wallet — pola sama
                                    // dengan cek saldo di atas.
                                    val idByAddress = walletsSnap.associate { it.address to it.id }
                                    var accVoucher = 0.0
                                    val v = engine.faucet.checkAllVouchers(
                                        onProgress = { d, t ->
                                            withContext(Dispatchers.Main) {
                                                voucherDone = d
                                                voucherTotal = t
                                                voucherProgress =
                                                    "$d/${if (t > 0) t else "?"} wallet • " +
                                                        "%.2f FLOP voucher".format(accVoucher)
                                            }
                                        },
                                        shouldStop = null,
                                        onEntry = { addr, voucher ->
                                            withContext(Dispatchers.Main) {
                                                // v1.14.3: state vouchers diupdate per address
                                                // SEGERA (copy map baru supaya Compose
                                                // recompose) — chip voucher "V: x" di baris
                                                // wallet langsung ter-update realtime. Pola
                                                // entry meniru AgentEngine.voucherFlop:
                                                // pertahankan id/streams/lastGoodAt lama bila
                                                // ada, null voucher dicatat sebagai lastError.
                                                val old = vouchers[addr]
                                                val entry = VoucherWalletEntry(
                                                    id = old?.id ?: idByAddress[addr],
                                                    voucherFlop = voucher,
                                                    checkedAt = java.time.Instant.now().toString(),
                                                    lastGoodAt = if (voucher != null)
                                                        java.time.Instant.now().toString() else old?.lastGoodAt,
                                                    lastError = if (voucher == null) "gagal semua retry" else null,
                                                    streams = old?.streams,
                                                    head = old?.head,
                                                )
                                                vouchers = vouchers + (addr to entry)
                                                if (voucher != null) accVoucher += voucher
                                                val id = idByAddress[addr] ?: "?"
                                                val line =
                                                    if (voucher != null)
                                                        "#$id V %.4f ✓".format(voucher)
                                                    else
                                                        "#$id voucher gagal"
                                                voucherLog = (voucherLog + line).takeLast(6)
                                                voucherProgress =
                                                    "$voucherDone/${if (voucherTotal > 0) voucherTotal else "?"} wallet • " +
                                                        "%.2f FLOP voucher".format(accVoucher)
                                            }
                                        },
                                    )
                                    if (v.isEmpty()) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.WARN to "Tidak ada voucher ditemukan"
                                        }
                                    } else {
                                        val total = v.values.sum()
                                        withContext(Dispatchers.Main) {
                                            // v1.14.3: progres final = ringkasan terakhir
                                            // (tetap tampil setelah selesai sebagai "terakhir
                                            // dicek"); banner total dipertahankan (perilaku lama).
                                            voucherProgress =
                                                "selesai: %.4f FLOP voucher (${v.size} wallet)"
                                                    .format(total)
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
                // v1.14.3 (inkremental): LoadingRow voucher diganti panel progres —
                // pola sama dengan saldo di atas (MonoText + FlopProgress + log 6
                // baris terakhir); ringkasan final tetap tampil setelah selesai.
                if (voucherProgress.isNotEmpty()) {
                    MonoText(
                        if (busyVoucher) "cek voucher: $voucherProgress"
                        else "terakhir dicek (voucher): $voucherProgress",
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (busyVoucher && voucherTotal > 0) {
                    FlopProgress(voucherDone.toFloat() / voucherTotal)
                }
                if (busyVoucher && voucherLog.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth()) {
                        voucherLog.forEach { line ->
                            MonoText(line, maxLines = 1, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // Daftar wallet — FlopListRow per wallet.
        // v1.5.4: radio (mode Satu) / checkbox (mode Pilih Sendiri) kini
        // REACTIVE — state dari cfg snapshotFlow, klik widget menulis ke
        // DataStore dan UI langsung memperbarui centang.
        // v1.6.0: klik BARIS kini selalu membuka WalletDetailActivity
        // (bukan toggle pilihan) — pemilihan tetap lewat checkbox/radio
        // di trailing yang punya handler sendiri.
        // v1.14.3: trailing kini DUA chip indikator (saldo + voucher) dari
        // cache balances.json / vouchers.json — mengganti FlopBadge status
        // faucet v1.3.0 (blocked/success/pending ambigu; status faucet tetap
        // tampil di tab Logs).
        // -------------------------------------------------------------
        val selectMode = cfg.accountMode == AccountMode.SELECTED
        val manualMode = cfg.accountMode == AccountMode.MANUAL
        items(wallets, key = { it.id }) { w ->
            val checked = w.address in selected
            // v1.8.0: Detail — hash tx tampil penuh (tanpa take(10)).
            val txHash =
                if (density.showRaw) (w.faucetTxHash ?: "-")
                else (w.faucetTxHash?.take(10) ?: "-")
            // v1.14.3: indikator saldo + voucher dari cache balances.json /
            // vouchers.json mengganti FlopBadge(w.faucetStatus) — status
            // faucet (blocked/success/pending) ambigu di daftar (blocked
            // wallet tetap punya saldo & voucher); status faucet relevan
            // penuh hanya di tab Logs. flop null → "—" (belum dicek).
            val bal = balances[w.address]?.flop?.toDoubleOrNull()
            val voucher = vouchers[w.address]?.voucherFlop
            // Jumlah voucher: streams (ukuran array summary.vouchers dari
            // response flopmesh) bila tersedia; fallback nilai FLOP voucher.
            val voucherStreams = vouchers[w.address]?.streams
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
                        // v1.14.3: dua chip ringkas pengganti badge faucet —
                        // (a) saldo (hijau bila > 0), (b) voucher "V: x"
                        // (jumlah stream bila ada, kalau tidak nilai FLOP).
                        // Dalam Column agar dua chip tidak melebihi lebar
                        // baris di layar sempit (ellipsis aman).
                        Column(horizontalAlignment = Alignment.End) {
                            FlopBadge(
                                // v1.17: formatFlopShort presisi adaptif; "—"
                                // hanya bila saldo belum ada (null).
                                if (bal != null) formatFlopShort(bal) + " FLOP" else "—",
                                ok = (bal ?: 0.0) > 0.0,
                            )
                            Spacer(Modifier.height(2.dp))
                            FlopBadge(
                                when {
                                    voucherStreams != null -> "V: $voucherStreams"
                                    voucher == null -> "V: —"
                                    else -> "V: " + formatFlopShort(voucher)
                                },
                                ok = (voucher ?: 0.0) > 0.0,
                            )
                        }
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
 * Tombol ikon + label kecil opsional (v1.5.1) — dipakai bar aksi wallet:
 * pilih semua / kosongkan / balik pilihan. Outlined agar ringan di daftar.
 * v1.14.3: label kini NULLABLE — tombol bar aksi jadi ikon-saja (teks
 * label dihapus demi ringkas); contentDescription tetap ada untuk
 * aksesibilitas (talkback membaca aksi tiap tombol).
 */
@Composable
private fun IconActionButton(
    icon: ImageVector,
    label: String? = null,
    contentDesc: String?,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(onClick = onClick, enabled = enabled) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, contentDescription = contentDesc, modifier = Modifier.size(20.dp))
            if (label != null) {
                Spacer(Modifier.height(2.dp))
                Text(label, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
