@file:OptIn(ExperimentalMaterial3Api::class)

package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ai.AiModelInfo
import com.flop.airdrop.ai.AiProviderFactory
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
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Hasil "Tes Koneksi" AI: daftar model + status uji; reset saat ganti provider.
    var models by remember(cfg.aiProvider) { mutableStateOf(listOf<AiModelInfo>()) }
    var testing by remember { mutableStateOf(false) }
    var menuOpen by remember(cfg.aiProvider) { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    fun edit(block: suspend AppSettings.() -> Unit) {
        scope.launch {
            engine.settings.block()
            cfg = engine.settings.snapshot()
        }
    }

    /** Tes provider AI aktif: health() lalu listModels(); hasil via banner. */
    fun testProvider(providerLabel: String, failHint: String) {
        scope.launch {
            testing = true
            val provider = AiProviderFactory.providerOf(cfg)
            provider.health().fold(
                onSuccess = { healthy ->
                    if (!healthy) {
                        banner = BannerKind.ERROR to "$providerLabel menjawab tidak sehat. $failHint"
                    } else {
                        provider.listModels().fold(
                            onSuccess = { list ->
                                models = list
                                menuOpen = list.isNotEmpty()
                                banner = BannerKind.SUCCESS to
                                    "Koneksi $providerLabel berhasil — ${list.size} model dimuat."
                            },
                            onFailure = { e ->
                                banner = BannerKind.ERROR to
                                    "Terhubung tetapi gagal memuat model: ${e.message ?: "kesalahan tidak diketahui"}."
                            },
                        )
                    }
                },
                onFailure = { e ->
                    banner = BannerKind.ERROR to
                        "Gagal terhubung ke $providerLabel: ${e.message ?: "kesalahan jaringan"}. $failHint"
                },
            )
            testing = false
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
                    ExposedDropdownMenuBox(
                        expanded = menuOpen,
                        onExpandedChange = { menuOpen = it },
                    ) {
                        OutlinedTextField(
                            value = cfg.aiOpenCodeModel,
                            onValueChange = { edit { setAiOpenCodeModel(it) } },
                            label = { Text("Model (kosong = default)") },
                            singleLine = true,
                            trailingIcon = {
                                if (models.isNotEmpty()) {
                                    IconButton(onClick = { menuOpen = !menuOpen }) {
                                        Icon(Icons.Filled.ArrowDropDown, contentDescription = "Pilih model")
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryEditable),
                        )
                        ExposedDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            models.forEach { m ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                m.name.ifBlank { m.id },
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            MonoText(
                                                m.id + (m.contextWindow?.let { " • konteks $it" } ?: ""),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    },
                                    onClick = {
                                        menuOpen = false
                                        edit { setAiOpenCodeModel(m.id) }
                                    },
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            testProvider(
                                "OpenCode Serve",
                                "Cek server jalan: opencode serve, URL benar, dan HP serta server berada di satu jaringan.",
                            )
                        },
                        enabled = !testing,
                    ) {
                        if (testing) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Tes Koneksi & Muat Model")
                    }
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
                    ExposedDropdownMenuBox(
                        expanded = menuOpen,
                        onExpandedChange = { menuOpen = it },
                    ) {
                        OutlinedTextField(
                            value = cfg.aiOpenRouterModel,
                            onValueChange = { edit { setAiOpenRouterModel(it) } },
                            label = { Text("Model (mis. qwen/qwen3-14b)") },
                            singleLine = true,
                            trailingIcon = {
                                if (models.isNotEmpty()) {
                                    IconButton(onClick = { menuOpen = !menuOpen }) {
                                        Icon(Icons.Filled.ArrowDropDown, contentDescription = "Pilih model")
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryEditable),
                        )
                        ExposedDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            models.forEach { m ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                m.name.ifBlank { m.id },
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            MonoText(
                                                m.id + (m.contextWindow?.let { " • konteks $it" } ?: ""),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    },
                                    onClick = {
                                        menuOpen = false
                                        edit { setAiOpenRouterModel(m.id) }
                                    },
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            testProvider(
                                "OpenRouter",
                                "Cek API Key benar dan koneksi internet tersedia.",
                            )
                        },
                        enabled = !testing,
                    ) {
                        if (testing) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Tes & Muat Model OpenRouter")
                    }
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
