package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.network.ProxyParser
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Proxy Manager: editor teks full-screen untuk proxy.txt — statistik baris live
 * (valid/invalid/duplikat via ProxyParser) + Simpan / Reload Pool / Muat Ulang /
 * Import File / Export File. Semua feedback INLINE lewat StatusBanner
 * (BannerKind), tanpa Snackbar/Toast/AlertDialog sama sekali.
 */
class ProxyEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Urutan sama persis dengan MainActivity: enableEdgeToEdge wajib
        // sebelum super.onCreate + setContent agar konten tidak menabrak
        // status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            FlopTheme {
                ProxyEditorScreen(onBack = { finish() })
            }
        }
    }
}

@Composable
private fun ProxyEditorScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val engine = (context.applicationContext as FlopApp).engine
    val scope = rememberCoroutineScope()

    // Isi editor awal dibaca sekali dari store (proxy.txt kecil, file lokal).
    var text by remember { mutableStateOf(engine.store.loadProxyLines().joinToString("\n")) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }

    // Statistik live — dihitung ulang hanya saat isi editor berubah.
    val stats = remember(text) { computeProxyLineStats(text) }

    // Import via SAF (OpenDocument): baca isi file, isi editor TANPA menyimpan.
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch(Dispatchers.IO) {
                try {
                    FileGateway.readTextFromUri(context, uri)
                        .onSuccess { txt ->
                            val read = txt.lines().count { it.isNotBlank() }
                            withContext(Dispatchers.Main) {
                                text = txt
                                banner = BannerKind.INFO to
                                    "import: $read baris dibaca (belum tersimpan — tekan Simpan)"
                            }
                        }
                        .onFailure { e ->
                            withContext(Dispatchers.Main) {
                                banner = BannerKind.ERROR to "import gagal: ${e.message}"
                            }
                        }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        banner = BannerKind.ERROR to "import gagal: ${e.message}"
                    }
                } finally {
                    withContext(Dispatchers.Main) { busy = false }
                }
            }
        }
    }

    // Scaffold tanpa bottomBar: innerPadding tetap membawa inset system bars
    // (pola edge-to-edge yang aman) untuk dipakai Column di dalamnya.
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Header + tombol kembali
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali")
                }
                Spacer(Modifier.width(4.dp))
                Column {
                    Text("Proxy Manager", style = MaterialTheme.typography.titleLarge)
                    MonoText(
                        "proxy.txt • ${stats.valid} baris valid • ${stats.invalid} invalid",
                        maxLines = 1,
                    )
                }
            }

            // 2. Banner feedback inline
            StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)

            // 3. Editor teks multiline
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Daftar proxy (satu per baris)") },
                minLines = 10,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )

            // 4. Statistik live dari isi editor
            SectionCard(title = "Ringkasan Baris") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StatValue("Total", stats.total.toString(), Modifier.weight(1f))
                    StatValue("Valid", stats.valid.toString(), Modifier.weight(1f))
                    StatValue(
                        "Invalid", stats.invalid.toString(), Modifier.weight(1f),
                        if (stats.invalid > 0) MaterialTheme.colorScheme.error else Color.Unspecified,
                    )
                    StatValue(
                        "Duplikat", stats.duplicates.toString(), Modifier.weight(1f),
                        if (stats.duplicates > 0) MaterialTheme.colorScheme.tertiary else Color.Unspecified,
                    )
                }
                if (stats.invalidLines.isEmpty()) {
                    Text(
                        "Semua baris valid — tidak ada yang perlu diperbaiki.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        stats.invalidLines.take(5).forEach { (num, line) ->
                            MonoText(
                                "baris $num: $line",
                                maxLines = 2,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (stats.invalidLines.size > 5) {
                            Text(
                                "+${stats.invalidLines.size - 5} baris invalid lainnya",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 5. Aksi pool: Simpan / Reload Pool / Muat Ulang
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val toSave = text.lines().filter { it.isNotBlank() }
                                engine.store.saveProxyLines(toSave)
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.SUCCESS to "tersimpan ${toSave.size} baris"
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "gagal simpan: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("Simpan", style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                engine.faucet.reloadProxies()
                                val alive = engine.faucet.activeProxyCount
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.SUCCESS to "pool di-reload: $alive proxy hidup"
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "gagal reload: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("Reload Pool", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val loaded = engine.store.loadProxyLines()
                                withContext(Dispatchers.Main) {
                                    text = loaded.joinToString("\n")
                                    banner = BannerKind.INFO to
                                        "dimuat ulang: ${loaded.size} baris dari proxy.txt"
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "gagal memuat: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("Muat Ulang", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (busy) LoadingRow("Memproses…")

            // 6. Aksi file: Import File / Export File
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("Import File", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val fileName = "proxy-" +
                                    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) +
                                    ".txt"
                                FileGateway.writePublicFile(context, fileName, text)
                                    .onSuccess { path ->
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to "terexport ke $path"
                                        }
                                    }
                                    .onFailure { e ->
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.ERROR to "export gagal: ${e.message}"
                                        }
                                    }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "export gagal: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("Export File", style = MaterialTheme.typography.bodySmall)
                }
            }

            // 7. Spacer bawah
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Satu kotak angka kecil di kartu Ringkasan Baris. */
@Composable
private fun StatValue(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    Column(modifier) {
        Text(
            label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
    }
}

/** Hasil hitung baris editor proxy. */
private data class ProxyLineStats(
    val total: Int,
    val valid: Int,
    val invalid: Int,
    val duplicates: Int,
    /** Nomor baris (1-based) + isi baris yang invalid. */
    val invalidLines: List<Pair<Int, String>>,
)

/**
 * Hitung statistik dari isi editor: total baris entri (non-kosong, non-komentar
 * — sama seperti filter JsonStore.loadProxyLines), valid (ProxyParser.normalize
 * != null), invalid, dan duplikat (raw trimmed).
 */
private fun computeProxyLineStats(text: String): ProxyLineStats {
    val entries = text.lines().withIndex().filter { (_, line) ->
        val t = line.trim()
        t.isNotEmpty() && !t.startsWith("#")
    }
    var valid = 0
    var duplicates = 0
    val seen = mutableSetOf<String>()
    val invalidLines = mutableListOf<Pair<Int, String>>()
    for ((index, line) in entries) {
        if (ProxyParser.normalize(line) != null) valid++
        else invalidLines.add(index + 1 to line.trim())
        if (!seen.add(line.trim())) duplicates++
    }
    return ProxyLineStats(entries.size, valid, invalidLines.size, duplicates, invalidLines)
}
