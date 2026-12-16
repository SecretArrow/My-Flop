package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.FileGateway
import com.flop.airdrop.engine.MinerWatchEngine.MinerInfo
import com.flop.airdrop.engine.MinerWatchEngine.MinerState
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.DebouncedNumberField
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopSwitchRow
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
 * Miners v1.4.0 — visual pass: FlopHeaderBar + StatCard + katalog miner
 * FlopListRow + pengaturan FlopSwitchRow/DebouncedNumberField. SEMUA fungsi
 * v1.3.0 dipertahankan: start/stop/refresh pemantau, sweep manual, auto-spend,
 * interval, spend per sesi, export katalog JSON. Katalog tetap di Column
 * scroll biasa (bukan LazyColumn) agar tidak nested scroll dengan layar.
 */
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
    // v1.14.3: hasil advisory manual terakhir (tombol "Minta Saran").
    var adviceDetail by remember { mutableStateOf<String?>(null) }
    var busyAdvice by remember { mutableStateOf(false) }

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
        // ---------- Header ----------
        // v1.12: label Indonesia (dulu "Miners") — konsisten dengan nav.
        FlopHeaderBar("Penambang", "Pemantauan miner flopmesh real-time")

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

        // Pengaturan pemantau — kit baru menggantikan ToggleRow/NumberField lama
        // (setter v1.3.0 tetap sama: setMinerWatchEnabled/setMinerAutoSpend/
        // setMinerAutoSpendFlop/setMinerWatchIntervalSec).
        SectionCard("Pengaturan Pemantau") {
            FlopSwitchRow(
                title = "Pemantauan miner aktif",
                subtitle = "Sweep katalog tiap ${cfg.minerWatchIntervalSec} detik",
                checked = cfg.minerWatchEnabled,
                onCheckedChange = { edit { setMinerWatchEnabled(it) } },
            )
            FlopSwitchRow(
                title = "Auto-spend saat miner kosong",
                subtitle = "Beli sesi otomatis saat miner KOSONG terdeteksi",
                checked = cfg.minerAutoSpend,
                onCheckedChange = { edit { setMinerAutoSpend(it) } },
            )
            DebouncedNumberField(
                label = "Spend per sesi (FLOP)",
                value = cfg.minerAutoSpendFlop.toString(),
                decimal = true,
                onCommit = {
                    it.replace(',', '.').toDoubleOrNull()?.let { v ->
                        edit { setMinerAutoSpendFlop(v.coerceAtLeast(0.0)) }
                    }
                },
            )
            DebouncedNumberField(
                label = "Interval poll (detik)",
                value = cfg.minerWatchIntervalSec.toString(),
                onCommit = {
                    it.toIntOrNull()?.let { v -> edit { setMinerWatchIntervalSec(v.coerceIn(1, 86400)) } }
                },
            )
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
                status.miners.take(20).forEachIndexed { i, m -> MinerRow(i + 1, m) }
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

        // v1.14.3: AI BELANJA ADVISOR — ringkasan keputusan terakhir advisor
        // (belanja beruntun / auto-spend saat AI aktif) + tombol "Minta Saran" untuk
        // menjalankan advisor sekali atas data live. Ringkas by design:
        // satu baris MonoText + hasil lengkap di-expandable detail.
        SectionCard("AI Belanja Advisor") {
            if (cfg.aiEnabled) {
                val adv = status.lastAdvice
                MonoText(
                    "Advisor: ${adv?.decide ?: "BELUM ADA"} — " +
                        (adv?.alasan?.take(90) ?: "aktifkan AI lalu tunggu sweep / minta saran"),
                    maxLines = 2,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            busyAdvice = true
                            adviceDetail = null
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val adv2 = engine.minerWatch.adviseOnce()
                                    withContext(Dispatchers.Main) {
                                        adviceDetail = buildString {
                                            append("Keputusan: ${adv2.decide} (skor ${adv2.skor}/100, risiko ${adv2.riskLevel})\n")
                                            if (adv2.miner != null) {
                                                append("Offer terbaik: miner ${adv2.miner} (id ${adv2.offerId})\n")
                                            }
                                            append("Alasan: ${adv2.alasan}\n")
                                            append(
                                                "Estimasi imbal: %s • untung: %s • sisa saldo: %s • total saldo: %.2f FLOP".format(
                                                    adv2.estimasiImbal?.let { "%.2f".format(it) } ?: "-",
                                                    adv2.estimasiUntung?.let { "%.2f".format(it) } ?: "-",
                                                    adv2.sisaSaldo?.let { "%.2f".format(it) } ?: "-",
                                                    adv2.totalSaldo,
                                                )
                                            )
                                        }
                                        actionBanner = BannerKind.INFO to "Saran advisor: ${adv2.decide}"
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        actionBanner = BannerKind.ERROR to
                                            "Advisor gagal: ${e.message ?: e::class.java.simpleName}"
                                    }
                                } finally {
                                    withContext(Dispatchers.Main) { busyAdvice = false }
                                }
                            }
                        },
                        enabled = !busyAdvice,
                    ) {
                        Icon(Icons.Filled.AutoAwesome, null); Spacer(Modifier.width(6.dp)); Text("Minta Saran")
                    }
                }
                if (busyAdvice) LoadingRow("Advisor menganalisa offers, saldo, dan riwayat…")
                adviceDetail?.let {
                    MonoText(it, maxLines = 8)
                }
            } else {
                MonoText("AI nonaktif — advisor jalan otomatis saat fitur AI diaktifkan di Settings.", maxLines = 2)
            }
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
                                val msg = res.exceptionOrNull()?.message
                                    ?: res.exceptionOrNull()?.toString() ?: "tidak diketahui"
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

/** Baris satu miner — FlopListRow + FlopBadge state (padanan MinerCard lama). */
@Composable
private fun MinerRow(index: Int, miner: MinerInfo) {
    val stateOk = miner.state == MinerState.KOSONG
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    FlopListRow(
        leading = Icons.Filled.Computer,
        title = "#$index ${miner.miner}",
        subtitle = "offer: ${miner.offers} • escrow terendah: " +
            (miner.minEscrow?.let { String.format(Locale.US, "%.4f", it) } ?: "?") +
            " FLOP • cek: ${timeFmt.format(Date(miner.checkedAt))}" +
            if (!miner.lastError.isNullOrBlank()) " • ! ${miner.lastError}" else "",
        trailing = {
            FlopBadge(miner.state.name, ok = stateOk)
        },
    )
}

/** Warna badge state miner — padanan palet log (Components.logTagColor). */
private val FreeGreen = Color(0xFF22C55E)

/** Escape string JSON sederhana (manual, tanpa library serialization). */
private fun jsonEscape(s: String): String = s
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t")
