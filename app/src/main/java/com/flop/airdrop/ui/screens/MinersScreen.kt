package com.flop.airdrop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.engine.MinerWatchEngine.MinerInfo
import com.flop.airdrop.engine.MinerWatchEngine.MinerState
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Miners: pemantauan miner flopmesh REAL-TIME — status sweep, statistik miner
 * free, pengaturan pemantau/auto-spend, katalog miner per-state, dan export
 * katalog ke JSON publik. Semua feedback inline via StatusBanner; seluruh IO
 * di Dispatchers.IO.
 */

/** Warna badge state miner — padanan palet log (Components.logTagColor). */
private val FreeGreen = Color(0xFF22C55E)
private val BusyAmber = Color(0xFFF59E0B)
private val OfflineRed = Color(0xFFEF4444)
private val UnknownBlue = Color(0xFF60A5FA)

/** Escape string JSON sederhana (manual, tanpa library serialization). */
private fun jsonEscape(s: String): String = s
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t")

@Composable
fun MinersScreen() {
    val context = LocalContext.current
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val status by engine.minerWatch.status.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var actionBanner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busyRefresh by remember { mutableStateOf(false) }
    var busyExport by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    fun edit(block: suspend AppSettings.() -> Unit) {
        scope.launch(Dispatchers.IO) { engine.settings.block() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Banner status pemantau
        if (status.running) {
            StatusBanner(BannerKind.SUCCESS, "Pemantau aktif — sweep tiap ${cfg.minerWatchIntervalSec}s")
        } else {
            StatusBanner(BannerKind.INFO, "Pemantau berhenti")
        }
        actionBanner?.let { (kind, msg) -> StatusBanner(kind, msg) }

        // Baris statistik
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("Miner Free", status.freeCount.toString(), Modifier.weight(1f), accent = FreeGreen)
            StatCard("Auto-Spend", "${status.autoSpendOkCount}/${status.autoSpendCount}", Modifier.weight(1f))
            StatCard("Miner", status.miners.size.toString(), Modifier.weight(1f))
        }

        // Pengaturan pemantau
        SectionCard("Pengaturan Pemantau") {
            ToggleRow("Pemantauan miner aktif", cfg.minerWatchEnabled) {
                edit { setMinerWatchEnabled(it) }
            }
            ToggleRow("Auto-spend saat miner kosong", cfg.minerAutoSpend) {
                edit { setMinerAutoSpend(it) }
            }
            NumberField("Spend per sesi (FLOP)", cfg.minerAutoSpendFlop.toString()) {
                it.toDoubleOrNull()?.let { v -> edit { setMinerAutoSpendFlop(v.coerceAtLeast(0.0)) } }
            }
            NumberField("Interval poll (detik)", cfg.minerWatchIntervalSec.toString()) {
                it.toIntOrNull()?.let { v -> edit { setMinerWatchIntervalSec(v.coerceIn(1, 86400)) } }
            }
        }

        // Baris tombol kontrol
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { scope.launch(Dispatchers.IO) { engine.minerWatch.start() } },
                enabled = !status.running,
            ) {
                Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Mulai")
            }
            OutlinedButton(
                onClick = { scope.launch(Dispatchers.IO) { engine.minerWatch.stop() } },
                enabled = status.running,
            ) {
                Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(6.dp)); Text("Stop")
            }
            Button(
                onClick = {
                    busyRefresh = true
                    scope.launch(Dispatchers.IO) {
                        try {
                            engine.minerWatch.refreshOnce()
                            withContext(Dispatchers.Main) {
                                actionBanner = BannerKind.INFO to "sweep manual selesai"
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                actionBanner = BannerKind.ERROR to
                                    "Sweep gagal: ${e.message ?: e::class.java.simpleName}"
                            }
                        } finally {
                            withContext(Dispatchers.Main) { busyRefresh = false }
                        }
                    }
                },
                enabled = !busyRefresh,
            ) {
                Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Refresh")
            }
        }
        if (busyRefresh) LoadingRow("Sweep manual berjalan…")

        // Katalog miner — Column biasa (bukan LazyColumn) agar tidak nested scroll
        SectionCard("Katalog Miner") {
            if (status.miners.isEmpty()) {
                MonoText("belum ada data — tekan Refresh")
            } else {
                status.miners.take(20).forEachIndexed { i, m -> MinerCard(i + 1, m) }
                if (status.miners.size > 20) {
                    MonoText("…(+${status.miners.size - 20} lain)")
                }
            }
        }

        // Auto-spend terakhir
        SectionCard("Auto-Spend Terakhir") {
            MonoText(status.lastAutoSpendInfo ?: "belum ada", maxLines = 2)
            val last = status.lastAutoSpendAt?.let {
                SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(it))
            }
            MonoText(
                "percobaan: ${status.autoSpendCount} • berhasil: ${status.autoSpendOkCount}" +
                    (last?.let { " • terakhir: $it" } ?: ""),
            )
        }

        // Export katalog ke JSON publik (Downloads/FLOP-Airdrop)
        OutlinedButton(
            onClick = {
                busyExport = true
                scope.launch(Dispatchers.IO) {
                    try {
                        val st = engine.minerWatch.status.value
                        val json = buildString {
                            append("{\"miners\":[")
                            append(
                                st.miners.joinToString(",") { m ->
                                    "{\"miner\":\"${jsonEscape(m.miner)}\",\"state\":\"${m.state}\"," +
                                        "\"offers\":${m.offers},\"minEscrow\":${m.minEscrow}}"
                                }
                            )
                            append("],\"freeCount\":")
                            append(st.freeCount)
                            append(",\"checkedAt\":")
                            append(System.currentTimeMillis())
                            append("}")
                        }
                        val name = "miners-" +
                            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
                        val res = FileGateway.writePublicFile(context, name, json)
                        withContext(Dispatchers.Main) {
                            actionBanner = if (res.isSuccess) {
                                BannerKind.SUCCESS to "Katalog diekspor → ${res.getOrThrow()}"
                            } else {
                                val msg = res.exceptionOrNull()?.message ?: res.exceptionOrNull()?.toString() ?: "tidak diketahui"
                                BannerKind.ERROR to "Export gagal: $msg"
                            }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            actionBanner = BannerKind.ERROR to
                                "Export gagal: ${e.message ?: e::class.java.simpleName}"
                        }
                    } finally {
                        withContext(Dispatchers.Main) { busyExport = false }
                    }
                }
            },
            enabled = !busyExport,
        ) {
            Icon(Icons.Filled.Save, null); Spacer(Modifier.width(6.dp)); Text("Export katalog (JSON)")
        }
        if (busyExport) LoadingRow("Menulis file JSON…")
    }
}

/** Kartu satu miner — warna container per state + badge state + ringkasan offer. */
@Composable
private fun MinerCard(index: Int, miner: MinerInfo) {
    val container = when (miner.state) {
        MinerState.KOSONG -> MaterialTheme.colorScheme.primaryContainer
        MinerState.BUSY -> MaterialTheme.colorScheme.surfaceVariant
        MinerState.OFFLINE -> MaterialTheme.colorScheme.errorContainer
        MinerState.UNKNOWN -> MaterialTheme.colorScheme.secondaryContainer
    }
    val onContainer = when (miner.state) {
        MinerState.KOSONG -> MaterialTheme.colorScheme.onPrimaryContainer
        MinerState.BUSY -> MaterialTheme.colorScheme.onSurfaceVariant
        MinerState.OFFLINE -> MaterialTheme.colorScheme.onErrorContainer
        MinerState.UNKNOWN -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val badgeColor = when (miner.state) {
        MinerState.KOSONG -> FreeGreen
        MinerState.BUSY -> BusyAmber
        MinerState.OFFLINE -> OfflineRed
        MinerState.UNKNOWN -> UnknownBlue
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "#$index",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = onContainer,
                )
                Spacer(Modifier.width(8.dp))
                MonoText(miner.miner, maxLines = 1, modifier = Modifier.weight(1f), color = onContainer)
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        miner.state.name,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeColor,
                    )
                }
            }
            MonoText(
                "offer: ${miner.offers} • escrow terendah: " +
                    (miner.minEscrow?.let { String.format(Locale.US, "%.4f", it) } ?: "?") +
                    " FLOP • cek: ${timeFmt.format(Date(miner.checkedAt))}",
                color = onContainer,
            )
            if (!miner.lastError.isNullOrBlank()) {
                MonoText("! ${miner.lastError}", maxLines = 2, color = MaterialTheme.colorScheme.error)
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
