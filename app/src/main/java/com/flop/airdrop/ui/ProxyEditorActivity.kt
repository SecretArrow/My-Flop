package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyParser
import com.flop.airdrop.network.ProxySpec
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * PROXY MANAGER v1.10 — pengelola daftar proxy per-aktivitas.
 *
 * Tab: Faucet | Belanja | Recovery | Refill (masing-masing punya file list
 * sendiri; Faucet = proxy.txt lama — kompatibel). Per tab:
 *  - daftar proxy terindeks (FlopListRow): edit / hapus per baris.
 *  - bulk paste multi-baris (validasi + deteksi duplikat sebelum masuk list).
 *  - Clear / Reload / Simpan.
 *  - Import TXT+JSON (SAF) & Export TXT+JSON (Downloads/FLOP-Airdrop).
 *  - Statistik valid/invalid/duplikat + preview assignment wallet.
 *
 * Semua feedback INLINE via StatusBanner — tanpa Snackbar/Toast/AlertDialog.
 * Kredensial TIDAK PERNAH ditampilkan: baris list memakai scheme://host:port
 * (redaksi), password hanya ada di file (tidak dirender).
 */
class ProxyEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Urutan sama persis dengan MainActivity: enableEdgeToEdge wajib
        // sebelum super.onCreate + setContent agar konten tidak menabrak
        // status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val activityParam = intent?.getStringExtra(EXTRA_ACTIVITY)
        setContent {
            FlopTheme {
                ProxyManagerScreen(onBack = { finish() }, initialActivity = activityParam)
            }
        }
    }

    companion object {
        /** Extra opsional: buka langsung tab aktivitas ("faucet"|"spend"|…). */
        const val EXTRA_ACTIVITY = "activity"
    }
}

// ============================================================
// State per-tab
// ============================================================

/** Data list proxy satu aktivitas di memori editor (belum tentu tersimpan). */
private data class TabState(
    /** Baris mentah (seperti file) — urutan dipertahankan. */
    var lines: List<String>,
    /** Baris yang sedang diedit (index ke list); null = tidak mengedit. */
    var editingIndex: Int? = null,
    /** Nilai field edit/hapus. */
    var editText: String = "",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProxyManagerScreen(onBack: () -> Unit, initialActivity: String?) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val store = engine.store
    val scope = rememberCoroutineScope()

    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    // v1.12 (security R1): export TXT/JSON menulis baris proxy MENTAH
    // (termasuk user:pass) ke Downloads publik tanpa konfirmasi — kini
    // digated konfirmasi bahaya. FITUR TETAP ADA, hanya digated.
    var pendingExport by remember { mutableStateOf<(() -> Unit)?>(null) }
    var activityKey by remember {
        mutableStateOf(
            initialActivity?.lowercase()?.takeIf { k -> ProxyActivity.values().any { it.name.lowercase() == k } }
                ?: "faucet")
    }

    // State list per aktivitas — map key = aktivitas lowercase.
    var tabs by remember {
        mutableStateOf(ProxyActivity.values().associate {
            it.name.lowercase() to TabState(store.loadProxyLinesFor(it.name).toMutableList())
        })
    }

    fun cur(): TabState = tabs.getValue(activityKey)
    fun curActivity(): ProxyActivity = ProxyActivity.valueOf(activityKey.uppercase())
    fun updateTab(transform: (TabState) -> TabState) {
        tabs = tabs.toMutableMap().apply { put(activityKey, transform(getValue(activityKey))) }
    }

    val stats = remember(activityKey, tabs) { computeProxyLineStats(cur().lines) }

    // Simpan: tulis file aktivitas aktif (list lain tidak tersentuh).
    fun saveCurrent() {
        busy = true
        scope.launch(Dispatchers.IO) {
            try {
                val act = curActivity()
                store.saveProxyLinesFor(act.name, cur().lines)
                engine.proxyCoordinator.reload(act)
                engine.faucet.reloadProxies() // pool legacy ikut refresh
                withContext(Dispatchers.Main) {
                    banner = BannerKind.SUCCESS to
                        "tersimpan: ${cur().lines.size} baris untuk ${act.label()} (file proxy_${activityKey}.txt)"
                    busy = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to "gagal simpan: ${e.message}"
                    busy = false
                }
            }
        }
    }

    // Import: SAF OpenDocument — TXT (satu proxy per baris) atau JSON
    // (format export: {"activity":…,"mode":…,"proxies":[…]}).
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch(Dispatchers.IO) {
                try {
                    FileGateway.readTextFromUri(context, uri)
                        .onSuccess { txt ->
                            val (lines, note) = parseImported(
                                txt,
                                uri.toString().substringAfterLast('.').lowercase(),
                                activityKey,
                            )
                            withContext(Dispatchers.Main) {
                                if (lines != null) {
                                    updateTab { it.copy(lines = lines.toMutableList()) }
                                    banner = BannerKind.INFO to "import: $note — tekan Simpan untuk menerapkan"
                                } else {
                                    banner = BannerKind.ERROR to "import gagal: $note"
                                }
                            }
                        }
                        .onFailure { e ->
                            withContext(Dispatchers.Main) {
                                banner = BannerKind.ERROR to "import gagal: ${e.message}"
                            }
                        }
                } finally {
                    withContext(Dispatchers.Main) { busy = false }
                }
            }
        }
    }

    // Export: TXT (list aktivitas aktif) — nama proxy_<aktivitas>_<ts>.txt
    fun exportCurrentTxt() {
        busy = true
        scope.launch(Dispatchers.IO) {
            try {
                val name = "proxy_${activityKey}_${ts()}.txt"
                val body = cur().lines.joinToString("\n") + "\n"
                val r = FileGateway.writePublicFile(context, name, body)
                withContext(Dispatchers.Main) {
                    banner = if (r.isSuccess) {
                        BannerKind.SUCCESS to "export TXT: ${r.getOrDefault("?")}"
                    } else {
                        BannerKind.ERROR to "export gagal: ${r.exceptionOrNull()?.message}"
                    }
                    busy = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to "export gagal: ${e.message}"
                    busy = false
                }
            }
        }
    }

    // Export JSON: SATU aktivitas (list+mode+toggle) atau SEMUA aktivitas.
    fun exportJson(all: Boolean) {
        busy = true
        scope.launch(Dispatchers.IO) {
            try {
                val name = if (all) "proxies_all_${ts()}.json" else "proxy_${activityKey}_${ts()}.json"
                val body = if (all) buildAllJson(store, tabs) else buildOneJson(store, engine, activityKey, cur().lines)
                val r = FileGateway.writePublicFile(context, name, body)
                withContext(Dispatchers.Main) {
                    banner = if (r.isSuccess) {
                        BannerKind.SUCCESS to "export JSON: ${r.getOrDefault("?")}"
                    } else {
                        BannerKind.ERROR to "export gagal: ${r.exceptionOrNull()?.message}"
                    }
                    busy = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to "export gagal: ${e.message}"
                    busy = false
                }
            }
        }
    }

    // v1.17.2 FIX insets: header keluar dari slot topBar Scaffold — slot
    // topBar TIDAK menerima padding system-bar dan FlopHeaderBar Row polos,
    // sehingga header tadinya tergambar DI BELAKANG STATUS BAR. Kini header
    // item pertama di dalam Column ber-innerPadding (pola PaneScaffold).
    Scaffold { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            FlopHeaderBar(
                title = "Proxy Manager",
                subtitle = "Daftar proxy per aktivitas — ${cur().lines.size} baris di ${curActivity().label()}",
                onBack = onBack,
                actions = { FlopBadge("${cur().lines.size}", ok = cur().lines.isNotEmpty()) },
            )
            if (banner != null) {
                StatusBanner(banner!!.first, banner!!.second)
            }
            if (busy) LoadingRow("Memproses…")
            pendingExport?.let { runExport ->
                StatusBanner(
                    BannerKind.WARN,
                    "Export menulis baris proxy MENTAH (termasuk user:pass) ke " +
                        "Downloads/FLOP-Airdrop — bisa dibaca app lain dan mudah tersinkron ke cloud. " +
                        "Hapus file-nya setelah dipindah. Yakin lanjut?",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pendingExport = null }) { Text("Batal") }
                    Button(onClick = {
                        pendingExport = null
                        runExport()
                    }) { Text("Ya, export (termasuk kredensial)") }
                }
            }

            ProxyManagerBody(
                activityKey = activityKey,
                tabs = tabs,
                stats = stats,
                onSelectTab = { activityKey = it },
                onSave = { saveCurrent() },
                onReload = {
                    scope.launch(Dispatchers.IO) {
                        val fresh = store.loadProxyLinesFor(curActivity().name).toMutableList()
                        withContext(Dispatchers.Main) {
                            updateTab { it.copy(lines = fresh, editingIndex = null, editText = "") }
                            banner = BannerKind.INFO to "muat ulang: ${fresh.size} baris (dari file)"
                        }
                    }
                },
                onClear = {
                    updateTab { it.copy(lines = mutableListOf(), editingIndex = null, editText = "") }
                    banner = BannerKind.WARN to "list dikosongkan (belum tersimpan — Simpan untuk menerapkan)"
                },
                onAdd = { raw ->
                    val (ok, msg) = validateAndDedup(raw, cur().lines)
                    if (ok) {
                        updateTab { it.copy(lines = (it.lines + raw.trim()).toMutableList()) }
                        banner = BannerKind.SUCCESS to "ditambahkan (total ${cur().lines.size + 1})"
                    } else banner = BannerKind.ERROR to msg
                },
                onBulk = { bulkText ->
                    val raws = bulkText.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                    var added = 0
                    var skippedDup = 0
                    var skippedInvalid = 0
                    val target = cur().lines.toMutableList()
                    for (r in raws) {
                        val (ok, _) = validateAndDedup(r, target)
                        if (ok) { target.add(r); added++ }
                        else if (ProxyParser.normalize(r) == null) skippedInvalid++
                        else skippedDup++
                    }
                    updateTab { it.copy(lines = target) }
                    banner = BannerKind.INFO to
                        "bulk: +$added baris; duplikat $skippedDup, invalid $skippedInvalid (tidak masuk list)"
                },
                onEdit = { idx, newRaw ->
                    val t = cur()
                    if (idx !in t.lines.indices) return@ProxyManagerBody
                    val (ok, msg) = validateAndDedup(newRaw, t.lines, ignoreIndex = idx)
                    if (ok) {
                        updateTab { it.copy(lines = it.lines.toMutableList().also { l -> l[idx] = newRaw.trim() }) }
                        banner = BannerKind.SUCCESS to "baris #${idx + 1} diubah"
                    } else banner = BannerKind.ERROR to msg
                },
                onDelete = { idx ->
                    // v1.12: guard indeks — dua hapus beruntun sebelum frame
                    // berikutnya memakai indeks stale -> removeAt OOB crash.
                    val t = cur()
                    if (idx !in t.lines.indices) return@ProxyManagerBody
                    updateTab { it.copy(lines = it.lines.toMutableList().also { l -> l.removeAt(idx) }) }
                    banner = BannerKind.INFO to "baris #${idx + 1} dihapus (belum tersimpan — Simpan)"
                },
                onImport = { importLauncher.launch(arrayOf("*/*")) },
                // v1.12 (security R1): ketiga export digated konfirmasi
                // bahaya (kredensial proxy plaintext ke Downloads publik).
                onExportTxt = { pendingExport = { exportCurrentTxt() } },
                onExportJson = { pendingExport = { exportJson(all = false) } },
                onExportJsonAll = { pendingExport = { exportJson(all = true) } },
                onDismissBanner = { banner = null },
            )
        }
    }
}

private fun ts(): String =
    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

// ============================================================
// Body — dipanggil ProxyManagerScreen
// ============================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProxyManagerBody(
    activityKey: String,
    tabs: Map<String, TabState>,
    stats: ProxyLineStats,
    onSelectTab: (String) -> Unit,
    onSave: () -> Unit,
    onReload: () -> Unit,
    onClear: () -> Unit,
    onAdd: (String) -> Unit,
    onBulk: (String) -> Unit,
    onEdit: (Int, String) -> Unit,
    onDelete: (Int) -> Unit,
    onImport: () -> Unit,
    onExportTxt: () -> Unit,
    onExportJson: () -> Unit,
    onExportJsonAll: () -> Unit,
    onDismissBanner: () -> Unit,
) {
    val tab = tabs.getValue(activityKey)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
    ) {
        // ---------- Tab aktivitas ----------
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ProxyActivity.values().forEach { a ->
                    val key = a.name.lowercase()
                    FilterChip(
                        selected = activityKey == key,
                        onClick = { onSelectTab(key) },
                        label = { Text(a.label()) },
                    )
                }
            }
        }

        // ---------- Daftar proxy + aksi ----------
        item {
            SectionCard("Daftar proxy — ${labelOf(activityKey)} (urutan = index)") {
                if (tab.lines.isEmpty()) {
                    MonoText("(kosong — tambah lewat form di bawah, bulk paste, atau import)", maxLines = 2)
                } else {
                    tab.lines.forEachIndexed { idx, raw ->
                        val spec = ProxyParser.normalize(raw)
                        ProxyRow(
                            index = idx + 1,
                            initial = raw,
                            // v1.12 (security R1): masking tampilan — baris berkredensial
                            // tampil "scheme://user:•••@host:port" (username ikut terlihat,
                            // password disamarkan) alih-alih scheme://host:port polos yang
                            // membuat user lupa baris itu membawa kredensial.
                            display = spec?.let { s ->
                                s.toString() + if (s.username != null) {
                                    // sisipkan user:•••@ setelah scheme://
                                    s.toString().replaceFirst(
                                        "://",
                                        "://${s.username}:•••@",
                                    )
                                } else ""
                            } ?: "INVALID: ${raw.take(40)}",
                            valid = spec != null,
                            onCommit = { v -> onEdit(idx, v) },
                            onDelete = { onDelete(idx) },
                        )
                    }
                }
            }
        }

        // ---------- Tambah satu ----------
        item {
            SectionCard("Tambah / Edit") {
                AddProxyForm(onAdd = onAdd)
            }
        }

        // ---------- Bulk paste ----------
        item {
            SectionCard("Bulk paste (satu proxy per baris)") {
                BulkPasteForm(onBulk = onBulk)
            }
        }

        // ---------- Aksi file ----------
        item {
            SectionCard("Aksi") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onSave) { Icon(Icons.Filled.Save, null); Spacer(Modifier.width(4.dp)); Text("Simpan") }
                    OutlinedButton(onClick = onReload) { Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(4.dp)); Text("Muat ulang") }
                    OutlinedButton(onClick = onClear) { Icon(Icons.Filled.Delete, null); Spacer(Modifier.width(4.dp)); Text("Kosongkan") }
                }
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onImport) { Icon(Icons.Filled.Upload, null); Spacer(Modifier.width(4.dp)); Text("Import TXT/JSON") }
                    OutlinedButton(onClick = onExportTxt) { Icon(Icons.Filled.Download, null); Spacer(Modifier.width(4.dp)); Text("Export TXT") }
                    OutlinedButton(onClick = onExportJson) { Icon(Icons.Filled.Download, null); Spacer(Modifier.width(4.dp)); Text("Export JSON") }
                    OutlinedButton(onClick = onExportJsonAll) { Icon(Icons.Filled.Download, null); Spacer(Modifier.width(4.dp)); Text("Export SEMUA (JSON)") }
                }
            }
        }

        // ---------- Statistik ----------
        item {
            SectionCard("Statistik validasi") {
                StatsGrid(stats)
            }
        }

        // ---------- Preview assignment ----------
        item {
            SectionCard("Preview assignment (wallet → proxy)") {
                PreviewAssignment(activityKey, tabs)
            }
        }
    }
}

@Composable
private fun ProxyRow(
    index: Int,
    initial: String,
    display: String,
    valid: Boolean,
    onCommit: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    var value by remember(initial) { mutableStateOf(initial) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("#$index", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(34.dp))
        if (editing) {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                modifier = Modifier.weight(1f),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
            IconButton(onClick = { onCommit(value); editing = false }) {
                Icon(Icons.Filled.Save, contentDescription = "Simpan baris proxy")
            }
        } else {
            MonoText(
                display,
                maxLines = 1,
                modifier = Modifier.weight(1f),
                color = if (valid) Color.Unspecified else MaterialTheme.colorScheme.error,
            )
            IconButton(onClick = { editing = true }) {
                Icon(Icons.Filled.Edit, contentDescription = "Edit baris proxy")
            }
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Filled.Delete, contentDescription = "Hapus baris proxy")
        }
    }
}

@Composable
private fun AddProxyForm(onAdd: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        label = { Text("scheme://[user:pass@]host:port") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
    )
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onAdd(value); value = "" }) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(4.dp)); Text("Tambah") }
    }
    Text(
        "Format didukung: http:// https:// socks4:// socks5:// — dengan/ tanpa user:pass@.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun BulkPasteForm(onBulk: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        label = { Text("Tempel banyak baris di sini") },
        minLines = 4,
        modifier = Modifier.fillMaxWidth(),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
    )
    Spacer(Modifier.height(6.dp))
    Button(onClick = { onBulk(value); value = "" }) { Text("Proses bulk") }
    Text(
        "Duplikat & format invalid otomatis dilewati (dilaporkan di banner) — tidak masuk list.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun StatsGrid(stats: ProxyLineStats) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        StatValue("Total", stats.total)
        StatValue("Valid", stats.valid)
        StatValue("Invalid", stats.invalid)
        StatValue("Duplikat", stats.duplicates)
    }
    if (stats.invalidLines.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        stats.invalidLines.take(5).forEach { l ->
            MonoText("✗ $l", color = MaterialTheme.colorScheme.error, maxLines = 1)
        }
    }
}

@Composable
private fun StatValue(label: String, value: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$value", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PreviewAssignment(activityKey: String, tabs: Map<String, TabState>) {
    val engine = FlopApp.instance.engine
    var text by remember { mutableStateOf("") }
    // Hitung preview saat tab dibuka; tombol refresh memakai state.
    LaunchedEffect(activityKey, tabs) {
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            text = buildPreview(engine, activityKey, tabs.getValue(activityKey).lines)
        }
    }
    MonoText(text, maxLines = 12)
}

// ============================================================
// Helpers murni
// ============================================================

private fun labelOf(key: String): String = ProxyActivity.valueOf(key.uppercase()).label()

/** Validasi + dedup: return (ok, pesan). */
private fun validateAndDedup(raw: String, existing: List<String>, ignoreIndex: Int = -1): Pair<Boolean, String> {
    val t = raw.trim()
    if (t.isEmpty()) return false to "baris kosong"
    val spec = ProxyParser.normalize(t) ?: return false to "format tidak valid: ${t.take(40)}"
    // Duplikat = scheme+host+port sama (bukan string mentah — user:pass beda
    // masih duplikat layanan yang sama).
    val dup = existing.withIndex().any { (i, l) ->
        i != ignoreIndex && ProxyParser.normalize(l)?.let { s ->
            s.scheme == spec.scheme && s.host == spec.host && s.port == spec.port
        } == true
    }
    if (dup) return false to "duplikat: ${spec.scheme}://${spec.host}:${spec.port} sudah ada di list"
    return true to "ok"
}

/** Statistik baris list (dipakai StatsGrid). */
data class ProxyLineStats(
    val total: Int,
    val valid: Int,
    val invalid: Int,
    val duplicates: Int,
    val invalidLines: List<String>,
)

fun computeProxyLineStats(lines: List<String>): ProxyLineStats {
    val seen = HashSet<Triple<String, String, Int>>()
    var valid = 0
    var invalid = 0
    var dup = 0
    val bad = ArrayList<String>()
    for (l in lines) {
        val s = ProxyParser.normalize(l)
        if (s == null) { invalid++; bad.add(l); continue }
        val key = Triple(s.scheme, s.host, s.port)
        if (key in seen) { dup++; continue }
        seen.add(key)
        valid++
    }
    return ProxyLineStats(lines.size, valid, invalid, dup, bad)
}

/** Parse hasil import: TXT → list mentah; JSON → list + catatan mode/toggle.
 *  v1.12: cek kecocokan field "activity" — file export tab lain tidak lagi
 *  diam-diam mengganti list tab aktif. */
private fun parseImported(txt: String, ext: String, activityKey: String): Pair<List<String>?, String> {
    return try {
        if (ext == "json") {
            val obj = Json.parseToJsonElement(txt).jsonObject
            val arr = obj["proxies"] as? kotlinx.serialization.json.JsonArray
                ?: return null to "JSON tidak punya field \"proxies\" (array)"
            val fileActivity = (obj["activity"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (fileActivity != null && fileActivity.lowercase() != activityKey) {
                return null to "file milik aktivitas \"$fileActivity\" — buka tab ${fileActivity.lowercase()} dulu (aktif: $activityKey)"
            }
            val lines = arr.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                .ifEmpty { return null to "array proxies kosong" }
            lines to "JSON: ${lines.size} proxy (assignment mode ikut tombol Settings — JSON hanya list)"
        } else {
            val lines = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (lines.isEmpty()) return null to "file kosong / tidak ada baris proxy"
            lines to "TXT: ${lines.size} baris"
        }
    } catch (e: Exception) {
        null to "gagal parse: ${e.message}"
    }
}

/** JSON satu aktivitas — list + mode + toggle (round-trip lengkap).
 *  (implementasi asli ada di bagian 3 — buildOneJson(store, engine, key, lines)) */

// ============================================================
// JSON export (round-trip: list + mode + toggle per aktivitas)
// ============================================================

/** Snapshot setting proxy satu aktivitas dari DataStore (suspend) — snapshot SEKALI. */
private suspend fun proxySettingsSnapshot(engine: com.flop.airdrop.engine.FlopEngine): AppSettingsForProxy {
    val snap = engine.settings.snapshot()
    return AppSettingsForProxy(
        useProxy = snap.useProxy,
        faucetEnabled = snap.proxyFaucetEnabled,
        spendEnabled = snap.proxySpendEnabled,
        recoveryEnabled = snap.proxyRecoveryEnabled,
        refillEnabled = snap.proxyRefillEnabled,
        faucetMode = snap.proxyFaucetMode,
        spendMode = snap.proxySpendMode,
        recoveryMode = snap.proxyRecoveryMode,
        refillMode = snap.proxyRefillMode,
    )
}

private data class AppSettingsForProxy(
    val useProxy: Boolean,
    val faucetEnabled: Boolean, val spendEnabled: Boolean,
    val recoveryEnabled: Boolean, val refillEnabled: Boolean,
    val faucetMode: String, val spendMode: String,
    val recoveryMode: String, val refillMode: String,
)

private fun buildOneJson(
    store: com.flop.airdrop.data.JsonStore,
    engine: com.flop.airdrop.engine.FlopEngine,
    key: String,
    lines: List<String>,
): String {
    val s = kotlinx.coroutines.runBlocking { proxySettingsSnapshot(engine) }
    val enabled = when (key) {
        "faucet" -> s.faucetEnabled; "spend" -> s.spendEnabled
        "recovery" -> s.recoveryEnabled; else -> s.refillEnabled
    }
    val mode = when (key) {
        "faucet" -> s.faucetMode; "spend" -> s.spendMode
        "recovery" -> s.recoveryMode; else -> s.refillMode
    }
    return Json.encodeToString(
        kotlinx.serialization.json.JsonObject.serializer(),
        buildJsonObject {
            put("version", 1)
            put("activity", key)
            put("global_use_proxy", s.useProxy)
            put("enabled", enabled)
            put("mode", mode)
            put("proxies", kotlinx.serialization.json.JsonArray(
                lines.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        })
}

private fun buildAllJson(
    store: com.flop.airdrop.data.JsonStore,
    tabs: Map<String, TabState>,
): String {
    val s = kotlinx.coroutines.runBlocking { proxySettingsSnapshot(FlopApp.instance.engine) }
    return Json.encodeToString(
        kotlinx.serialization.json.JsonObject.serializer(),
        buildJsonObject {
            put("version", 1)
            put("global_use_proxy", s.useProxy)
            put("activities", kotlinx.serialization.json.JsonArray(
                ProxyActivity.values().map { a ->
                    val key = a.name.lowercase()
                    buildJsonObject {
                        put("activity", key)
                        put("enabled", when (key) {
                            "faucet" -> s.faucetEnabled; "spend" -> s.spendEnabled
                            "recovery" -> s.recoveryEnabled; else -> s.refillEnabled
                        })
                        put("mode", when (key) {
                            "faucet" -> s.faucetMode; "spend" -> s.spendMode
                            "recovery" -> s.recoveryMode; else -> s.refillMode
                        })
                        put("proxies", kotlinx.serialization.json.JsonArray(
                            tabs.getValue(key).lines.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    }
                }))
        })
}

// ============================================================
// Preview assignment wallet → proxy (redaksi kredensial)
// ============================================================

private fun buildPreview(
    engine: com.flop.airdrop.engine.FlopEngine,
    activityKey: String,
    lines: List<String>,
): String {
    val act = ProxyActivity.valueOf(activityKey.uppercase())
    val cfg = kotlinx.coroutines.runBlocking { engine.settings.snapshot() }
    val enabled = engine.proxyCoordinator.activityEnabled(cfg, act)
    val mode = engine.proxyCoordinator.modeFor(cfg, act)
    if (!enabled) {
        return "Proxy ${act.label()} NONAKTIF — semua request ${act.label()} lewat koneksi langsung."
    }
    val specs = lines.mapNotNull { ProxyParser.normalize(it) }
    if (specs.isEmpty()) {
        return "Proxy ${act.label()} AKTIF tapi list kosong — request akan GAGAL (tidak diam-diam direct). Tambah proxy!"
    }
    val wallets = try { engine.store.loadWallets().sortedBy { it.id } } catch (e: Exception) { emptyList() }
    if (wallets.isEmpty()) return "List ${specs.size} proxy — belum ada wallet untuk preview."
    val sb = StringBuilder()
    sb.appendLine("Mode ${mode.label()} — ${specs.size} proxy — ${wallets.size} wallet:")
    wallets.take(10).forEach { w ->
        val idx = wallets.indexOfFirst { it.id == w.id }
        val p = when (mode) {
            com.flop.airdrop.network.ProxyAssignMode.WALLET_INDEX ->
                com.flop.airdrop.network.ProxyAssigner.forWalletIndex(specs, idx)
            com.flop.airdrop.network.ProxyAssignMode.SEQUENTIAL ->
                com.flop.airdrop.network.ProxyAssigner.forCursor(specs, idx) // preview statis by posisi
            else -> com.flop.airdrop.network.ProxyAssigner.forWalletIndex(specs, idx)
        }
        sb.appendLine("  #${w.id} ${w.address.take(10)}… → ${p ?: "TIDAK ADA (gagal)"}")
    }
    if (wallets.size > 10) sb.appendLine("  … +${wallets.size - 10} wallet lainnya (urut index)")
    sb.append("Kredensial proxy tidak pernah ditampilkan (redaksi).")
    return sb.toString()
}
