package com.flop.airdrop.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.data.WalletIo
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WalletImportActivity (v1.14.3) — activity standalone "Import Wallet dari
 * File", dipindahkan UTUH dari tab Wallets (kini kebab menu pojok kanan atas
 * → "Import Wallet"). Pola onCreate sama dengan SettingsItemActivity /
 * WalletDetailActivity. Isi:
 *  1. Pilih file via SAF OpenDocument → parse WalletIo.importFromText.
 *  2. Import dari teks (textarea JSON/CSV/mnemonic,address).
 *  3. Kunci legacy FLOP_SECRETS_KEY (file Node LAMA enc:v1) — tetap di LUAR
 *     if(showImport) (komentar v1.14) supaya alur import FILE juga bisa
 *     mengisinya (file picker tidak lewat field teks).
 *
 * Setelah import SUKSES (ada wallet baru tersimpan): setResult(RESULT_OK)
 * lalu tampilkan ringkasan — tab Wallets me-reload daftar via ON_RESUME
 * (DisposableEffect v1.12 yang sudah ada di sana). Semua feedback inline via
 * StatusBanner (tanpa snackbar/toast); file IO di Dispatchers.IO.
 */
class WalletImportActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum super.onCreate + setContent (pola MainActivity) agar
        // konten tidak menabrak status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            FlopTheme {
                WalletImportScreen(onBack = { finish() })
            }
        }
    }
}

/**
 * Screen import (v1.14.3) — dipindahkan utuh dari section "Import Wallet
 * dari File" tab Wallets. setResult dipanggil lewat [context] activity saat
 * import sukses (ada wallet baru yang tersimpan).
 */
@Composable
fun WalletImportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    // v1.14 (spec main.js §3): kunci legacy FLOP_SECRETS_KEY — hanya perlu untuk
    // file Node LAMA yang field rahasianya masih enc:v1 (key = master key env,
    // BUKAN keystorePassword). Berlaku untuk import file maupun import teks.
    var legacyKey by remember { mutableStateOf("") }

    /**
     * Simpan hasil import bila ada wallet baru + refresh set alamat
     * own-wallet recovery (komentar v1.13 pindahan dari tab Wallets: import
     * runtime tidak lagi membuat false-confirm). Return true bila ada yang
     * diimpor (untuk setResult).
     */
    fun commitImport(baru: List<com.flop.airdrop.data.Wallet>, imported: Int): Boolean {
        if (imported > 0) {
            engine.store.saveWallets(baru)
            engine.recovery.ownWalletAddresses = baru.map { it.address }.toSet()
            return true
        }
        return false
    }

    // Import dari file via SAF (OpenDocument). Baca teks, parse lewat
    // WalletIo.importFromText (dedup konsisten dengan import teks), lalu
    // simpan bila ada wallet baru. Pindahan utuh dari tab Wallets.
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
                            val saved = commitImport(baru, res.imported)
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
                                // v1.14.3: kabari pemanggil (tab Wallets reload
                                // daftar via ON_RESUME) hanya bila benar-benar
                                // ada wallet baru tersimpan.
                                if (saved) (context as? WalletImportActivity)?.setResult(Activity.RESULT_OK)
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

    // v1.17.2 FIX insets: FlopHeaderBar keluar dari slot topBar Scaffold —
    // slot topBar TIDAK diberi padding system-bar oleh Scaffold (kontrak M3),
    // dan FlopHeaderBar adalah Row polos tanpa insets internal, sehingga header
    // tergambar di y=0 DI BELAKANG STATUS BAR (keluhan: "menabrak notification
    // bar"). Header kini item pertama di dalam content yang sudah menerima
    // innerPadding — pola identik 19 pane settings (PaneScaffold).
    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                FlopHeaderBar(
                    title = "Import Wallet",
                    subtitle = "Baca wallet dari file atau teks (JSON/CSV)",
                    onBack = onBack,
                )
            }
            // ---------- Banner hasil ----------
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
                }
            }

            // -------------------------------------------------------------
            // Import wallet dari file / teks (pindahan utuh dari tab Wallets).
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
                                    val saved = commitImport(baru, res.imported)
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
                                        importText = ""; showImport = false
                                        // v1.14.3: hasil OK hanya bila ada wallet baru
                                        // tersimpan (tab Wallets reload via ON_RESUME).
                                        if (saved) (context as? WalletImportActivity)?.setResult(Activity.RESULT_OK)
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
                    if (busy) LoadingRow("Memproses import…")
                }
            }

            // ---------- Ringkasan ----------
            // v1.14.3: catatan penutup — banner di atas membawa ringkasan hasil
            // (jumlah baru/dilewati); wallet tersimpan ke wallets.json dan
            // daftar di tab Dompet ter-refresh otomatis saat kembali (ON_RESUME).
            item {
                SectionCard("Status Import") {
                    Text(
                        "Hasil import terakhir tampil di banner atas — wallet tersimpan ke wallets.json " +
                            "dan daftar di tab Dompet ter-refresh otomatis saat kembali.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
