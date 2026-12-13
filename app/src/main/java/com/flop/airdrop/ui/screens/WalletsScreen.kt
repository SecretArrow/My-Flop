@file:OptIn(ExperimentalLayoutApi::class)

package com.flop.airdrop.ui.screens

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
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletIo
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wallets: daftar wallet + generate + import (teks & file) + generate DID +
 * export/import ke penyimpanan lokal (Downloads/FLOP-Airdrop) + kartu status
 * izin penyimpanan. Semua feedback inline via StatusBanner (tanpa
 * snackbar/toast/dialog); semua file IO di Dispatchers.IO.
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
    var importText by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    var fullAccess by remember { mutableStateOf(FileGateway.isFullStorageAccess(context)) }

    // Refresh status izin setiap kali screen jadi aktif lagi (kembali dari
    // Settings "All files access" tidak memicu recompose apa pun).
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

    fun reload() {
        scope.launch(Dispatchers.IO) {
            val w = engine.store.loadWallets()
            withContext(Dispatchers.Main) { wallets = w }
        }
    }
    reload()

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
                            val (baru, res) = WalletIo.importFromText(txt, engine.store.loadWallets())
                            if (res.imported > 0) {
                                engine.store.saveWallets(baru)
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
            FlopHeaderBar("Wallets", "Kelola wallet, export/import, dan DID")
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
            }
        }

        // -------------------------------------------------------------
        // Kartu status penyimpanan & izin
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
                    OutlinedButton(onClick = { exportJson(WalletIo.ExportMode.PLAINTEXT) }, enabled = !busy) {
                        Text("JSON plaintext")
                    }
                    OutlinedButton(onClick = { exportJson(WalletIo.ExportMode.CSV) }, enabled = !busy) {
                        Text("CSV")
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
                                val (baru, res) = WalletIo.importFromText(importText, existing)
                                if (res.imported > 0) {
                                    engine.store.saveWallets(baru)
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
        // Bar aksi cepat wallet (v1.5.1) — ikon: pilih semua / kosongkan /
        // balik pilihan untuk mode "Pilih Sendiri", + generate & DID.
        // -------------------------------------------------------------
        item {
            SectionCard("Aksi Wallet") {
                val cfgNow = app.engine.settings.let { s ->
                    // baca ringan via snapshotFlow terakhir — cukup mode + set terpilih
                    runCatching { kotlinx.coroutines.runBlocking { s.snapshot() } }.getOrNull()
                }
                val selected: Set<String> = cfgNow?.selectedWalletAddresses ?: emptySet()
                val inSelectedMode = cfgNow?.accountMode == com.flop.airdrop.data.AccountMode.SELECTED

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconActionButton(
                        icon = Icons.Filled.SelectAll,
                        label = "Pilih semua",
                        contentDesc = "Pilih semua wallet untuk diproses",
                        enabled = !busy && wallets.isNotEmpty() && inSelectedMode,
                    ) {
                        scope.launch {
                            engine.settings.setAccountMode(com.flop.airdrop.data.AccountMode.SELECTED)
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
                if (!inSelectedMode) {
                    MonoText(
                        "Tombol pilihan aktif setelah mode \"Pilih Sendiri\" dipilih di Dashboard " +
                            "(mode saat ini: ${cfgNow?.accountMode ?: "?"}).",
                        maxLines = 2,
                    )
                } else {
                    MonoText("${selected.size}/${wallets.size} wallet terpilih untuk diproses", maxLines = 1)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val cfg = engine.settings.snapshot()
                                engine.walletManager.ensureWallets(
                                    targetCount = cfg.walletCount,
                                    oneSeedPerWallet = cfg.oneSeedPerWallet,
                                    masterMnemonic = cfg.masterMnemonic.ifBlank { null },
                                    didAutogen = cfg.didAutogen,
                                    didStorePrivateKey = cfg.didStorePrivateKey,
                                    backup = cfg.backupOnOverwrite,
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
        // Daftar wallet — FlopListRow + FlopBadge status faucet v1.3.0
        // v1.5.1: baris bisa diketuk untuk toggle pilihan (mode Pilih Sendiri)
        // + checkbox di trailing.
        // -------------------------------------------------------------
        val cfgNow = runCatching { kotlinx.coroutines.runBlocking { app.engine.settings.snapshot() } }.getOrNull()
        val selectedSet: Set<String> = cfgNow?.selectedWalletAddresses ?: emptySet()
        val selectMode = cfgNow?.accountMode == com.flop.airdrop.data.AccountMode.SELECTED
        items(wallets, key = { it.id }) { w ->
            val okStatus = w.faucetStatus == "success"
            val checked = w.address in selectedSet
            FlopListRow(
                leading = Icons.Filled.AccountBalanceWallet,
                title = "#${w.id} ${w.address}",
                subtitle = "DID: ${w.did?.let { "ada" } ?: "belum"} • tx: ${w.faucetTxHash?.take(10) ?: "-"} • attempts: ${w.faucetAttempts ?: 0}",
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (selectMode) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { want ->
                                    scope.launch {
                                        val cur = app.engine.settings.snapshot().selectedWalletAddresses
                                        val next = if (want) cur + w.address else cur - w.address
                                        app.engine.settings.setSelectedWalletAddresses(next)
                                    }
                                },
                            )
                        }
                        FlopBadge(w.faucetStatus ?: "-", ok = okStatus)
                    }
                },
                onClick = if (selectMode) {
                    {
                        scope.launch {
                            val cur = app.engine.settings.snapshot().selectedWalletAddresses
                            val next = if (checked) cur - w.address else cur + w.address
                            app.engine.settings.setSelectedWalletAddresses(next)
                        }
                    }
                } else null,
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
