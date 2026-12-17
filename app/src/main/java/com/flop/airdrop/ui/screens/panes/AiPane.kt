package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ai.AiModelCatalog
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch

/**
 * AiPane (v1.4) — migrasi penuh section "AI Provider" SettingsScreen v1.3.0:
 * toggle aktif, radio provider (opencode/openrouter), URL (set flag
 * aiUrlUserSet saat diedit — kunci baru v1.4), password masked, katalog model
 * (read-only fetch + pilih), dan max tool steps.
 */
@Composable
fun AiPane(onExit: () -> Unit) {
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()
    val state = rememberPaneState()
    val cfg = state.cfg ?: return
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Katalog model AI (fetch dari provider aktif + filter live).
    val catalog = engine.aiModelCatalog
    val catalogState by catalog.state.collectAsState()

    // Bila provider ganti (opencode <-> openrouter) -> fetch ulang (force).
    LaunchedEffect(cfg.aiProvider) {
        if (cfg.aiProvider.isNotBlank()) {
            catalog.fetch(force = true)
        }
    }

    PaneScaffold(
        header = "AI Provider",
        subtitle = "OpenCode Serve / OpenRouter — asisten yang bisa menjalankan aksi app",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Aktivasi & Provider") {
                FlopSwitchRow(
                    title = "Aktifkan AI Assistant",
                    subtitle = "Chat AI di tab AI bisa menjalankan aksi nyata app.",
                    checked = cfg.aiEnabled,
                ) { state.edit { setAiEnabled(it) } }

                listOf("opencode" to "OpenCode Serve (Recommended)").forEach { (value, label) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = cfg.aiProvider == value,
                            onClick = { state.edit { setAiProvider(value) } },
                        )
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.aiProvider == "openrouter",
                        onClick = { state.edit { setAiProvider("openrouter") } },
                    )
                    Text("OpenRouter", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        item {
            SectionCard("Kredensial Provider") {
                banner?.let { StatusBanner(it.first, it.second) }
                if (cfg.aiProvider == "opencode") {
                    OutlinedTextField(
                        value = cfg.aiOpenCodeUrl,
                        onValueChange = {
                            // Flag user-set agar update otomatis tidak menimpa URL ini.
                            state.edit {
                                setAiOpenCodeUrl(it)
                                setAiUrlUserSet(true)
                            }
                        },
                        label = { Text("OpenCode Serve URL (mis. http://192.168.1.5:4096)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = cfg.aiOpenCodePassword,
                        onValueChange = { state.edit { setAiOpenCodePassword(it) } },
                        label = { Text("Password / Token (kosong bila tanpa auth)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = cfg.aiOpenRouterKey,
                        onValueChange = { state.edit { setAiOpenRouterKey(it) } },
                        label = { Text("OpenRouter API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (cfg.aiUrlUserSet) {
                    HintText("URL ditandai \"diedit user\" — normalisasi otomatis tidak akan menimpanya.")
                }
            }
        }

        // ===== v1.18: MULTI API KEY OPENROUTER =====
        if (cfg.aiProvider == "openrouter") {
            item {
                SectionCard("API Keys OpenRouter (multi)") {
                    val ring = FlopApp.instance.aiKeyRing
                    val ringState by ring.state.collectAsState()
                    HintText(
                        "Simpan beberapa key — saat satu kehabisan kuota harian (429), saldo (402), " +
                            "atau mati (401), permintaan OTOMATIS pindah ke key lain. Key disimpan terenkripsi (enc:v2).",
                    )
                    // daftar key + status
                    val entries = remember(cfg.aiOpenRouterKeys, cfg.aiOpenRouterKey) {
                        ring.usableEntries(cfg)
                    }
                    LaunchedEffect(entries) {
                        ring.syncFrom(cfg); ring.syncEntries(cfg)
                    }
                    entries.forEachIndexed { i, e ->
                        val ks = ringState.states.getOrNull(i)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        ) {
                            Text(
                                "${e.label} (${ring.mask(e.key)})",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when (ks?.status?.name) {
                                    "ACTIVE" -> "● aktif"
                                    "COOLDOWN" -> "◌ cooldown"
                                    "DEAD" -> "✕ mati"
                                    else -> "…"
                                } + (ks?.let { " gratis ${it.freeUsedToday}/${it.freeDailyLimit}" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = when (ks?.status?.name) {
                                    "ACTIVE" -> MaterialTheme.colorScheme.primary
                                    "COOLDOWN" -> MaterialTheme.colorScheme.tertiary
                                    "DEAD" -> MaterialTheme.colorScheme.error
                                    else -> Color.Unspecified
                                },
                            )
                            IconButton(onClick = {
                                state.edit {
                                    setAiOpenRouterKeys(cfg.aiOpenRouterKeys.filterIndexed { idx, _ -> idx != i })
                                }
                            }) { Icon(Icons.Filled.Close, "Hapus key", modifier = Modifier.size(16.dp)) }
                        }
                    }
                    // form tambah key
                    var newLabel by remember { mutableStateOf("") }
                    var newKey by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = newLabel, onValueChange = { newLabel = it },
                        label = { Text("Label key baru (mis. Key-2)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newKey, onValueChange = { newKey = it },
                        label = { Text("sk-or-v1-…") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (newKey.isNotBlank()) {
                                    val label = newLabel.ifBlank { "Key ${cfg.aiOpenRouterKeys.size + 2}" }
                                    state.edit {
                                        setAiOpenRouterKeys(
                                            cfg.aiOpenRouterKeys +
                                                com.flop.airdrop.data.AppSettings.OpenRouterKeyEntry(
                                                    label = label, key = newKey.trim(),
                                                )
                                        )
                                    }
                                    newLabel = ""; newKey = ""
                                }
                            },
                            enabled = newKey.isNotBlank(),
                        ) { Text("Tambah key") }
                        // refresh kuota semua key
                        OutlinedButton(onClick = {
                            scope.launch {
                                val entriesNow = ring.usableEntries(FlopApp.instance.engine.settings.snapshot())
                                entriesNow.forEachIndexed { idx, e ->
                                    ring.refreshKeyInfo(idx, e.key)
                                }
                                banner = BannerKind.SUCCESS to "Kuota key diperbarui dari openrouter.ai"
                            }
                        }) { Text("Cek kuota") }
                    }
                    FlopSwitchRow(
                        title = "Auto-switch key",
                        subtitle = "Pindah key otomatis saat kuota/saldo habis atau key mati.",
                        checked = cfg.aiKeyAutoSwitch,
                    ) { state.edit { setAiKeyAutoSwitch(it) } }
                }
            }

            // ===== v1.18: MODEL POLICY =====
            item {
                SectionCard("Kebijakan Model") {
                    HintText(
                        "Manual: pakai model pilihan di atas. Selalu gratis: otomatis pakai model :free " +
                            "hanya. Favorit: pakai daftar model yang Anda tandai (urutan = prioritas, " +
                            "jatuh ke model lain bila sibuk).",
                    )
                    listOf(
                        "manual" to "Manual (model pilihan di atas)",
                        "always_free" to "Selalu pakai model gratis",
                        "favorites" to "Favorit saya (multi, berurutan)",
                    ).forEach { (value, label) ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            RadioButton(
                                selected = cfg.aiModelPolicy == value,
                                onClick = { state.edit { setAiModelPolicy(value) } },
                            )
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    // tandai favorit dari katalog
                    if (cfg.aiModelPolicy == "favorites" || cfg.aiModelPolicy == "always_free") {
                        HintText("Tandai favorit (bisa beberapa):")
                        catalogState.filtered.take(30).forEach { m ->
                            val isFav = cfg.aiFavoriteModels.contains(m.id)
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                androidx.compose.material3.Checkbox(
                                    checked = isFav,
                                    onCheckedChange = { checked ->
                                        state.edit {
                                            setAiFavoriteModels(
                                                if (checked) cfg.aiFavoriteModels + m.id
                                                else cfg.aiFavoriteModels - m.id
                                            )
                                        }
                                    },
                                )
                                Text(
                                    "${m.id}${if (m.isFree) " 🆓" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ===== v1.18: ASISTEN REALTIME (SCHEDULER + WATCHDOG) =====
        item {
            SectionCard("Asisten Realtime") {
                FlopSwitchRow(
                    title = "Tugas terjadwal AI (paralel)",
                    subtitle = "Jalankan prompt AI berkala tanpa membuka tab AI — tiap tugas paralel, hasil via notifikasi.",
                    checked = cfg.aiSchedulerEnabled,
                ) { state.edit { setAiSchedulerEnabled(it) } }

                // daftar tugas
                cfg.aiScheduledTasks.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(t.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                "tiap ${t.intervalMin} mnt — ${t.prompt.take(60)}…",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { FlopApp.instance.aiScheduler.runOnce(t.id) }) { Text("▶") }
                        TextButton(onClick = {
                            state.edit { setAiScheduledTasks(cfg.aiScheduledTasks.filter { it.id != t.id }) }
                        }) { Text("✕") }
                    }
                }
                // form tugas baru
                var tName by remember { mutableStateOf("") }
                var tPrompt by remember { mutableStateOf("") }
                var tInterval by remember { mutableStateOf("360") }
                OutlinedTextField(value = tName, onValueChange = { tName = it },
                    label = { Text("Nama tugas (mis. Laporan saldo)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = tPrompt, onValueChange = { tPrompt = it },
                    label = { Text("Prompt (mis. Cek saldo semua wallet & ringkas)") },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = tInterval, onValueChange = { tInterval = it },
                    label = { Text("Interval (menit)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth())
                OutlinedButton(
                    onClick = {
                        val iv = tInterval.toIntOrNull()?.coerceIn(1, 10080) ?: return@OutlinedButton
                        if (tPrompt.isNotBlank()) {
                            state.edit {
                                setAiScheduledTasks(
                                    cfg.aiScheduledTasks + com.flop.airdrop.data.AppSettings.AiScheduledTask(
                                        id = "task-${System.currentTimeMillis()}",
                                        name = tName.ifBlank { "Tugas ${cfg.aiScheduledTasks.size + 1}" },
                                        prompt = tPrompt.trim(),
                                        intervalMin = iv,
                                    )
                                )
                            }
                            tName = ""; tPrompt = ""; tInterval = "360"
                        }
                    },
                    enabled = tPrompt.isNotBlank(),
                ) { Text("Tambah tugas") }

                Spacer(Modifier.height(8.dp))
                FlopSwitchRow(
                    title = "Watchdog ekosistem Flop Labs",
                    subtitle = "Pantau SDK/CLI baru (npm), upgrade runtime chain, perubahan genesis — notifikasi + AI menganalisa dampak.",
                    checked = cfg.aiWatchdogEnabled,
                ) { state.edit { setAiWatchdogEnabled(it) } }
                if (cfg.aiWatchdogEnabled) {
                    DebouncedNumberField("Interval watchdog (menit)", cfg.aiWatchdogIntervalMin.toString()) {
                        it.toIntOrNull()?.let { v -> state.edit { setAiWatchdogIntervalMin(v.coerceIn(30, 10080)) } }
                    }
                    val wState by FlopApp.instance.flopWatchdog.state.collectAsState()
                    TextButton(onClick = {
                        scope.launch { FlopApp.instance.flopWatchdog.checkOnce(FlopApp.instance.engine.settings.snapshot()) }
                    }) { Text("Cek sekarang") }
                    if (wState.lastReport.isNotBlank()) {
                        Text(wState.lastReport, style = MaterialTheme.typography.labelSmall,
                            maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        item {
            SectionCard("Pilih Model") {
                AiModelPicker(
                    catalogState = catalogState,
                    currentModel = if (cfg.aiProvider == "opencode") cfg.aiOpenCodeModel else cfg.aiOpenRouterModel,
                    sourceLabel = if (cfg.aiProvider == "opencode") "OpenCode Serve" else "OpenRouter",
                    onSearch = { catalog.setSearch(it) },
                    onFreeOnly = { catalog.setFreeOnly(it) },
                    onFetch = { scope.launch { catalog.fetch(force = true) } },
                    onSelect = { id ->
                        state.edit {
                            if (cfg.aiProvider == "opencode") setAiOpenCodeModel(id)
                            else setAiOpenRouterModel(id)
                        }
                    },
                    onManual = { id ->
                        state.edit {
                            if (cfg.aiProvider == "opencode") setAiOpenCodeModel(id)
                            else setAiOpenRouterModel(id)
                        }
                    },
                )
            }
        }

        item {
            SectionCard("Batasan Orkestrator") {
                DebouncedNumberField("Maks langkah tool AI", cfg.aiMaxToolSteps.toString()) {
                    it.toIntOrNull()?.let { v -> state.edit { setAiMaxToolSteps(v.coerceIn(1, 30)) } }
                }
                HintText(
                    "AI Assistant bisa menjalankan aksi app (klaim faucet, belanja FLOP, refill) " +
                        "langsung dari tab AI — dibatasi jumlah langkah tool di atas.",
                )
            }
        }
    }
}

/**
 * "Pilih Model AI": tombol Fetch Models + chip "Free only" + search box +
 * daftar model (klik pilih), plus fallback input manual via ikon Edit.
 * (Migrasi verbatim dari SettingsScreen v1.3.0.)
 */
@Composable
private fun AiModelPicker(
    catalogState: AiModelCatalog.CatalogState,
    currentModel: String,
    sourceLabel: String,
    onSearch: (String) -> Unit,
    onFreeOnly: (Boolean) -> Unit,
    onFetch: () -> Unit,
    onSelect: (String) -> Unit,
    onManual: (String) -> Unit,
) {
    Column {
        // --- Baris kontrol: [Fetch Models] [Free only] + sumber/error ---
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(onClick = onFetch, enabled = !catalogState.loading) {
                Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Fetch Models")
            }
            FilterChip(
                selected = catalogState.freeOnly,
                onClick = { onFreeOnly(!catalogState.freeOnly) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.FilterAlt,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                },
                label = { Text("Free only") },
            )
        }
        when {
            catalogState.loading -> CircularProgressIndicator(Modifier.size(18.dp))
            catalogState.error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    catalogState.error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onFetch) { Text("Retry") }
            }
            else -> Text(
                if (catalogState.source.isBlank()) {
                    "Belum ada daftar — ketuk Fetch Models."
                } else {
                    "$sourceLabel • ${catalogState.filtered.size} model tampil"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- Search box (filter live) ---
        OutlinedTextField(
            value = catalogState.search,
            onValueChange = onSearch,
            singleLine = true,
            placeholder = { Text("cari model…") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (catalogState.search.isNotEmpty()) {
                    IconButton(onClick = { onSearch("") }) {
                        Icon(Icons.Filled.Close, contentDescription = "Hapus pencarian")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )

        // --- Daftar model ---
        ModelListBox(
            state = catalogState,
            currentModel = currentModel,
            onSelect = onSelect,
        )

        // --- Fallback input manual ---
        var manualMode by remember { mutableStateOf(false) }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!manualMode) {
                Text(
                    "atau ketik manual",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable { manualMode = true },
                )
                // v1.12: tanpa Modifier.size(24.dp) — touch target minimum 48dp
                // (dulu 24dp, di bawah standar Material).
                IconButton(onClick = { manualMode = true }) {
                    Icon(
                        Icons.Filled.Edit,
                        contentDescription = "Ketik model manual",
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                IconButton(onClick = { manualMode = false }) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Tutup input manual",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (manualMode) {
            // v1.12: state lokal stabil (key hanya manualMode) + commit
            // eksplisit — dulu tiap ketikan menulis DataStore dan remember
            // keyed currentModel me-reset text (loop tulis-baca rapat).
            var manualText by remember(manualMode) { mutableStateOf(currentModel) }
            OutlinedTextField(
                value = manualText,
                onValueChange = { manualText = it },
                label = { Text("Model ID (mis. qwen/qwen3-14b)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            androidx.compose.material3.Button(
                onClick = { onManual(manualText.trim()) },
                enabled = manualText.isNotBlank(),
            ) { Text("Simpan model") }
        }
    }
}

/**
 * Daftar hasil katalog: LazyColumn ~240dp dengan scrollbar, klik item = pilih.
 * (Migrasi verbatim dari SettingsScreen v1.3.0.)
 */
@Composable
private fun ModelListBox(
    state: AiModelCatalog.CatalogState,
    currentModel: String,
    onSelect: (String) -> Unit,
) {
    if (state.models.isEmpty() && state.lastFetchMs == 0L && state.error == null && !state.loading) {
        // Belum pernah fetch: hint.
        Text(
            "Ketuk Fetch Models untuk memuat daftar model dari provider.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        return
    }

    val listState = rememberLazyListState()
    // Scrollbar sederhana di kanan: tampil bila item lebih banyak daripada yang terlihat.
    val needScrollbar by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount > 0 && info.visibleItemsInfo.size < info.totalItemsCount
        }
    }
    val thumbInfo by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo.size
            val total = info.totalItemsCount
            if (total == 0 || visible <= 0 || visible >= total) {
                Triple(0f, 0f, false)
            } else {
                val viewPort = info.viewportEndOffset - info.viewportStartOffset
                val contentHeight = info.visibleItemsInfo.sumOf { it.size }.toFloat()
                val fullHeight = contentHeight * total / visible
                val ratio = (viewPort.toFloat() / fullHeight).coerceIn(0.08f, 1f)
                val denom = (total - visible).coerceAtLeast(1)
                val progress = listState.firstVisibleItemIndex.toFloat() / denom
                Triple(ratio, progress, true)
            }
        }
    }

    Box(Modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp),
        ) {
            if (state.filtered.isEmpty()) {
                item {
                    Text(
                        if (state.error != null) {
                            state.error
                        } else {
                            "Tidak ada model yang cocok dengan pencarian/filter."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.error != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            items(state.filtered, key = { it.id }) { m ->
                ModelRow(m, selected = m.id == currentModel, onClick = { onSelect(m.id) })
            }
        }
        if (needScrollbar && thumbInfo.third) {
            val (ratio, progress, _) = thumbInfo
            val trackHeightPx = with(LocalDensity.current) { 240.dp.toPx() }
            val thumbPx = trackHeightPx * ratio
            val maxOffsetPx = trackHeightPx - thumbPx
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-4).dp, y = with(LocalDensity.current) { (maxOffsetPx * progress).toDp() })
                    .width(3.dp)
                    .height(with(LocalDensity.current) { thumbPx.toDp() })
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        RoundedCornerShape(2.dp),
                    )
            )
        }
    }
}

/** Satu baris model: RadioButton + id (bold) + name + badge FREE + konteks + harga. */
@Composable
private fun ModelRow(model: AiModelCatalog.CatalogModel, selected: Boolean, onClick: () -> Unit) {
    val bgColor =
        if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            Color.Transparent
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 6.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    model.id,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (model.isFree) {
                    // v1.12: token tema (primary) — dulu hijau hardcoded 0xFF2E7D32,
                    // kontras <2:1 di tema gelap.
                    Text(
                        "FREE",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            if (model.name.isNotBlank() && model.name != model.id) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val meta = buildList {
                model.contextWindow?.let { add("konteks $it") }
                model.promptPrice?.let { p ->
                    if (p.isNotBlank() && !model.isFree) add("$$p/1M token")
                }
            }
            if (meta.isNotEmpty()) {
                MonoText(
                    meta.joinToString(" • "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
