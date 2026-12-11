@file:OptIn(ExperimentalMaterial3Api::class)

package com.flop.airdrop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ai.AiModelCatalog
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch

/**
 * Settings: semua knob .env + notifikasi + background + autorun + AI Provider.
 * Urutan section: Multi-Account Mode, AUTORUN, AI Provider, Wallet, Worker
 * Faucet, Sesi Agent, Notifikasi, Pemantau Miner, Endpoint.
 */
@Composable
fun SettingsScreen() {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Katalog model AI (fetch dari provider aktif + filter live).
    val catalog = engine.aiModelCatalog
    val catalogState by catalog.state.collectAsState()

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    // Bila provider AI ganti (opencode <-> openrouter) -> fetch ulang daftar model (force).
    LaunchedEffect(cfg.aiProvider) {
        if (cfg.aiProvider.isNotBlank()) {
            catalog.fetch(force = true)
        }
    }

    fun edit(block: suspend AppSettings.() -> Unit) {
        scope.launch {
            engine.settings.block()
            cfg = engine.settings.snapshot()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.") }

        // ================= #1 MULTI-ACCOUNT MODE =================
        item {
            SectionCard("Multi-Account Mode") {
                MonoText("Automatic: seluruh wallet diproses. Manual: hanya wallet terpilih di Home.")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.accountMode == AccountMode.AUTOMATIC,
                        onClick = { edit { setAccountMode(AccountMode.AUTOMATIC) } },
                    )
                    Text("Automatic Mode", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.accountMode == AccountMode.MANUAL,
                        onClick = { edit { setAccountMode(AccountMode.MANUAL) } },
                    )
                    Text("Manual Mode", style = MaterialTheme.typography.bodyMedium)
                }
                if (cfg.accountMode == AccountMode.MANUAL) {
                    MonoText("Wallet aktif: ${cfg.activeWalletAddress.ifBlank { "(belum dipilih)" }}")
                    Text(
                        "Pilih akun di halaman Home (Dashboard).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ================= #2 AUTORUN =================
        item {
            SectionCard("AUTORUN (Otomatis Penuh)") {
                ToggleRow("AUTORUN — jalankan semua otomatis (faucet, spend, refill)", cfg.autorun) {
                    edit { setAutorun(it) }
                }
                NumberField("Interval siklus AUTORUN (detik)", cfg.autorunIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setAutorunIntervalSec(v.coerceIn(15, 86400)) } }
                }
                MonoText(
                    "Saat aktif: sistem otomatis klaim faucet, belanja FLOP di miner, refill, dan tugas lain untuk seluruh wallet yang memenuhi syarat — segera setelah ada wallet. Log lengkap tersedia di tab Logs.",
                    maxLines = 8,
                )
                ToggleRow("Pemantauan miner & spending otomatis", cfg.autoMinerWatch) {
                    edit { setAutoMinerWatch(it) }
                }
            }
        }

        // ================= IP-GUARD & MODE PESAWAT =================
        item {
            SectionCard("IP-Guard & Mode Pesawat") {
                ToggleRow("IP-Guard — 1 IP = 1 wallet (hindari IP sama untuk wallet berbeda)", cfg.ipGuardEnabled) {
                    edit { setIpGuardEnabled(it) }
                }
                if (cfg.ipGuardEnabled) {
                    MonoText(
                        "Saat IP sedang dipakai wallet A, tugas wallet B di-SKIP dengan peringatan (tidak dikerjakan) sampai IP bebas atau dirotasi.",
                        maxLines = 4,
                    )
                    ToggleRow(
                        "Hindari IP sama hanya saat Mode Pesawat aktif",
                        cfg.airplaneOnlyForGuard,
                    ) {
                        edit { setAirplaneOnlyForGuard(it) }
                    }
                    ToggleRow(
                        "Rotasi otomatis via on/off Mode Pesawat",
                        cfg.airplaneEnabled,
                    ) {
                        edit { setAirplaneEnabled(it) }
                    }
                    if (cfg.airplaneEnabled) {
                        Text(
                            "Metode toggle Mode Pesawat:",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            listOf(
                                "manual" to "Manual",
                                "accessibility" to "Accessibility",
                                "adb_root" to "ADB Root",
                            ).forEach { (value, label) ->
                                androidx.compose.material3.FilterChip(
                                    selected = cfg.airplaneMethod == value,
                                    onClick = { edit { setAirplaneMethod(value) } },
                                    label = { Text(label) },
                                    modifier = androidx.compose.ui.Modifier.padding(end = 8.dp),
                                )
                            }
                        }
                        when (cfg.airplaneMethod) {
                            "manual" -> MonoText(
                                "Manual: saat rotasi dibutuhkan, app menampilkan notifikasi + banner — ON-kan Mode Pesawat, tunggu ±5 detik, OFF-kan; app mendeteksi otomatis dan lanjut.",
                                maxLines = 5,
                            )
                            "accessibility" -> {
                                MonoText(
                                    "Accessibility: app membuka quick settings lalu tap otomatis ikon pesawat. Aktifkan service \"FLOP Airplane Toggle\" di Settings Android > Accessibility dulu.",
                                    maxLines = 5,
                                )
                                val a11yOn = androidx.compose.runtime.remember {
                                    com.flop.airdrop.engine.AirplaneAccessibilityService.isEnabled(
                                        context
                                    )
                                }
                                Text(
                                    if (a11yOn) "Service accessibility: AKTIF ✓"
                                    else "Service accessibility: BELUM AKTIF — tap untuk membuka pengaturan",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (a11yOn) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.clickable {
                                        engine.airplane.openAccessibilitySettings()
                                    },
                                )
                            }
                            "adb_root" -> MonoText(
                                "ADB Root: butuh ponsel root — app menjalankan settings put global airplane_mode_on via su. Untuk non-root, pilih Manual/Accessibility.",
                                maxLines = 4,
                            )
                        }
                        NumberField("Kalibrasi ikon pesawat — X (px)", cfg.airplaneTileX.toInt().toString()) {
                            it.toIntOrNull()?.let { v -> edit { setAirplaneTileX(v.toDouble().coerceIn(0.0, 4000.0)) } }
                        }
                        NumberField("Kalibrasi ikon pesawat — Y (px)", cfg.airplaneTileY.toInt().toString()) {
                            it.toIntOrNull()?.let { v -> edit { setAirplaneTileY(v.toDouble().coerceIn(0.0, 4000.0)) } }
                        }
                        NumberField("Batas rotasi per jam", cfg.airplaneMaxRotationsPerHour.toString()) {
                            it.toIntOrNull()?.let { v -> edit { setAirplaneMaxRotationsPerHour(v.coerceIn(0, 60)) } }
                        }
                        // status live IP guard
                        val guardState by engine.ipGuard.state.collectAsState()
                        MonoText(
                            "IP sekarang: ${guardState.currentIp ?: "?"} — pemilik: ${guardState.currentWallet?.let { it.take(10) + "…" } ?: "bebas"}" +
                                (guardState.lastBlockedReason?.let { "\nTerakhir di-SKIP: $it" } ?: ""),
                            maxLines = 6,
                        )
                        androidx.compose.material3.OutlinedButton(onClick = {
                            scope.launch { engine.airplane.rotateOnce("tes manual dari Settings") }
                        }) {
                            Text("Tes rotasi sekarang")
                        }
                    }
                }
            }
        }

        // ================= #3 AI PROVIDER =================
        item {
            SectionCard("AI Provider") {
                ToggleRow("Aktifkan AI Assistant", cfg.aiEnabled) {
                    edit { setAiEnabled(it) }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.aiProvider == "opencode",
                        onClick = { edit { setAiProvider("opencode") } },
                    )
                    Text("OpenCode Serve (Recommended)", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RadioButton(
                        selected = cfg.aiProvider == "openrouter",
                        onClick = { edit { setAiProvider("openrouter") } },
                    )
                    Text("OpenRouter", style = MaterialTheme.typography.bodyMedium)
                }

                banner?.let { StatusBanner(it.first, it.second) }

                if (cfg.aiProvider == "opencode") {
                    OutlinedTextField(
                        value = cfg.aiOpenCodeUrl,
                        onValueChange = { edit { setAiOpenCodeUrl(it) } },
                        label = { Text("OpenCode Serve URL (mis. http://192.168.1.5:4096)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = cfg.aiOpenCodePassword,
                        onValueChange = { edit { setAiOpenCodePassword(it) } },
                        label = { Text("Password / Token (kosong bila tanpa auth)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AiModelPicker(
                        catalogState = catalogState,
                        currentModel = cfg.aiOpenCodeModel,
                        sourceLabel = "OpenCode Serve",
                        onSearch = { catalog.setSearch(it) },
                        onFreeOnly = { catalog.setFreeOnly(it) },
                        onFetch = { scope.launch { catalog.fetch(force = true) } },
                        onSelect = { id -> edit { setAiOpenCodeModel(id) } },
                        onManual = { id -> edit { setAiOpenCodeModel(id) } },
                    )
                } else {
                    OutlinedTextField(
                        value = cfg.aiOpenRouterKey,
                        onValueChange = { edit { setAiOpenRouterKey(it) } },
                        label = { Text("OpenRouter API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AiModelPicker(
                        catalogState = catalogState,
                        currentModel = cfg.aiOpenRouterModel,
                        sourceLabel = "OpenRouter",
                        onSearch = { catalog.setSearch(it) },
                        onFreeOnly = { catalog.setFreeOnly(it) },
                        onFetch = { scope.launch { catalog.fetch(force = true) } },
                        onSelect = { id -> edit { setAiOpenRouterModel(id) } },
                        onManual = { id -> edit { setAiOpenRouterModel(id) } },
                    )
                }

                NumberField("Maks langkah tool AI", cfg.aiMaxToolSteps.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setAiMaxToolSteps(v.coerceIn(1, 30)) } }
                }
                MonoText(
                    "AI Assistant bisa menjalankan aksi app (klaim faucet, belanja FLOP, refill) langsung dari tab AI.",
                    maxLines = 4,
                )
            }
        }

        // ================= WALLET =================
        item {
            SectionCard("Wallet") {
                NumberField("Jumlah wallet (WALLET_COUNT)", cfg.walletCount.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setWalletCount(v.coerceIn(1, 100000)) } }
                }
                ToggleRow("Satu mnemonic per wallet", cfg.oneSeedPerWallet) {
                    edit { setOneSeedPerWallet(it) }
                }
                ToggleRow("Auto-generate DID", cfg.didAutogen) { } // didAutogen edit
                OutlinedTextField(
                    value = cfg.masterMnemonic,
                    onValueChange = { edit { setMasterMnemonic(it) } },
                    label = { Text("Master mnemonic (kosong = satu seed per wallet)") },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 1,
                )
            }
        }

        // ================= WORKER FAUCET =================
        item {
            SectionCard("Worker Faucet") {
                NumberField("Batch size", cfg.batchSize.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setBatchSize(v.coerceIn(1, 1000)) } }
                }
                NumberField("Concurrency (paralel)", cfg.concurrency.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setConcurrency(v.coerceIn(1, 64)) } }
                }
                NumberField("Delay antar request (detik)", cfg.requestDelaySec.toString()) {
                    it.toDoubleOrNull()?.let { v -> edit { setRequestDelaySec(v.coerceIn(0.0, 60.0)) } }
                }
                NumberField("Rounds per wallet (0 = cap harian)", cfg.faucetMaxRounds.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setFaucetMaxRounds(v.coerceIn(0, 10)) } }
                }
                NumberField("Timeout request (detik)", cfg.requestTimeoutSec.toString()) {
                    it.toDoubleOrNull()?.let { v -> edit { setRequestTimeoutSec(v.coerceIn(2.0, 600.0)) } }
                }
                ToggleRow("Loop berkelanjutan", cfg.loop) { edit { setLoop(it) } }
                NumberField("Interval loop (detik)", cfg.loopIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setLoopIntervalSec(v.coerceIn(10, 86400)) } }
                }
                ToggleRow("Auto-retry sampai sukses", cfg.autoRetryUntilSuccess) {
                    edit { setAutoRetryUntilSuccess(it) }
                }
                ToggleRow("Pakai proxy (proxy.txt)", cfg.useProxy) { edit { setUseProxy(it) } }
            }
        }

        // ================= SESI AGENT =================
        item {
            SectionCard("Sesi Agent") {
                NumberField("Cap escrow maksimum (FLOP)", cfg.agentMaxFlopCap.toString()) {
                    it.toDoubleOrNull()?.let { v -> edit { setAgentMaxFlopCap(v.coerceIn(0.1, 100.0)) } }
                }
                NumberField("Spend minimum (FLOP)", cfg.agentMinFlop.toString()) {
                    it.toDoubleOrNull()?.let { v -> edit { setAgentMinFlop(v.coerceIn(0.0, 100.0)) } }
                }
                Text(
                    "Reserve saldo untuk fee: ${cfg.agentSpendReserve} FLOP • repeat ${cfg.agentRepeatSec}s",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        // ================= NOTIFIKASI & BACKGROUND =================
        item {
            SectionCard("Notifikasi & Background") {
                ToggleRow("Notifikasi aktif", cfg.notificationsEnabled) {
                    edit { setNotificationsEnabled(it) }
                }
                ToggleRow("Notifikasi ringkasan batch", cfg.notifyBatchSummary) {
                    edit { setNotifyBatchSummary(it) }
                }
                ToggleRow("Notifikasi kritis (crash)", cfg.notifyCritical) {
                    edit { setNotifyCritical(it) }
                }
                ToggleRow("Auto-start setelah reboot", cfg.autoStartOnBoot) {
                    edit { setAutoStartOnBoot(it) }
                }
                ToggleRow("Auto-resume setelah crash", cfg.autoResume) { }
            }
        }

        // ================= PEMANTAU MINER & AUTO-SPEND =================
        item {
            SectionCard("Pemantau Miner & Auto-Spend") {
                ToggleRow("Pemantauan miner real-time", cfg.minerWatchEnabled) { edit { setMinerWatchEnabled(it) } }
                NumberField("Interval poll (detik)", cfg.minerWatchIntervalSec.toString()) {
                    it.toIntOrNull()?.let { v -> edit { setMinerWatchIntervalSec(v.coerceIn(5, 600)) } }
                }
                ToggleRow("Auto-spend saat miner kosong", cfg.minerAutoSpend) { edit { setMinerAutoSpend(it) } }
                NumberField("Spend per sesi (FLOP)", cfg.minerAutoSpendFlop.toString()) {
                    it.toDoubleOrNull()?.let { v -> edit { setMinerAutoSpendFlop(v.coerceIn(0.01, 100.0)) } }
                }
                ToggleRow("Notifikasi saat miner kosong", cfg.minerNotifyOnFree) { edit { setMinerNotifyOnFree(it) } }
            }
        }

        // ================= ENDPOINT =================
        item {
            SectionCard("Endpoint") {
                MonoText("RPC: ${cfg.rpcUrl}")
                MonoText("Faucet: ${cfg.faucetUrl}")
                MonoText("Flopmesh: https://flopmesh.com")
                MonoText("Genesis: ${cfg.genesisHash.take(18)}…")
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
        )
    }
}

@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
    var text by rememberSaveable(value) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; onChange(it) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * "Pilih Model AI": tombol Fetch Models + chip "Free only" + search box +
 * daftar model (klik pilih), plus fallback input manual via ikon Edit.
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
                    "${catalogState.source} • ${catalogState.filtered.size} model tampil"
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
                IconButton(onClick = { manualMode = true }, modifier = Modifier.size(24.dp)) {
                    Icon(
                        Icons.Filled.Edit,
                        contentDescription = "Ketik model manual",
                        modifier = Modifier.size(14.dp),
                    )
                }
            } else {
                IconButton(onClick = { manualMode = false }, modifier = Modifier.size(24.dp)) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Tutup input manual",
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        if (manualMode) {
            var manualText by remember(currentModel, manualMode) { mutableStateOf(currentModel) }
            OutlinedTextField(
                value = manualText,
                onValueChange = { manualText = it; onManual(it) },
                label = { Text("Model ID (mis. qwen/qwen3-14b)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Daftar hasil katalog: LazyColumn ~240dp dengan scrollbar, klik item = pilih.
 * Hint bila belum pernah fetch; pesan bila filter mengosongkan hasil.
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
                    Text(
                        "FREE",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF2E7D32),
                        modifier = Modifier
                            .background(Color(0xFF2E7D32).copy(alpha = 0.12f), RoundedCornerShape(4.dp))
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
                model.contextWindow?.let { add("konteks ${it}") }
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
