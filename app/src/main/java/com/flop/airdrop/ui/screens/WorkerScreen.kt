package com.flop.airdrop.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.service.FlopWorkerService
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Worker v1.5.2 — layout tombol dirapikan (FlowRow seragam, semua tombol
 * ber-ikon, tinggi konsisten — memperbaiki tombol refresh yang melar &
 * "Lepas battery optimization" yang terpotong) + section baru "Tugas yang
 * Dikerjakan": checkbox per tugas (request faucet, belanjakan FLOP,
 * recovery, refill, voucher, cek saldo) yang langsung mengatur siklus
 * autorun & worker; notifikasi realtime menampilkan kemajuan walau app
 * di background (lihat FlopWorkerService.collectRealtimeLogs).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkerScreen() {
    val context = LocalContext.current
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val status by engine.faucet.status.collectAsState()
    val progress by engine.faucet.progress.collectAsState()
    val balances by engine.balanceFlow.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var balanceBanner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var voucherBanner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busyBalance by remember { mutableStateOf(false) }
    var busyVoucher by remember { mutableStateOf(false) }
    val rs = remember { mutableStateOf(engine.store.loadRunState()) }
    val running = status == FaucetEngine.Status.RUNNING
    // v1.8.0: density UI — Minimalis menyembunyikan elemen sekunder,
    // Detail menampilkan info mentah (cursor penuh, checkpoint update).
    val density = LocalUiDensity.current

    // v1.5.2: collect setting live — centang tugas langsung tercermin.
    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            // v1.8.0: Minimalis — subjudul header disembunyikan.
            FlopHeaderBar("Worker", if (density.isCompact) null else "Kontrol faucet worker (foreground service)")
        }

        // ---------- StatCard ringkas ----------
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Status", status.name,
                    Modifier.weight(1f), icon = Icons.Filled.Work,
                )
                StatCard(
                    "Progres", "${progress?.processed ?: 0}/${progress?.total ?: 0}",
                    Modifier.weight(1f),
                )
            }
        }
        // v1.8.0: Minimalis — baris statistik pendukung (Total FLOP &
        // jumlah wallet) disembunyikan; status & progres worker tetap.
        if (!density.isCompact) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard(
                        // v1.8.0: Detail — angka presisi penuh (tanpa bulat 2 desimal).
                        "Total FLOP",
                        if (density.showRaw) balances.totalFlop.toString()
                        else "%.2f".format(balances.totalFlop),
                        Modifier.weight(1f), icon = Icons.Filled.Bolt,
                    )
                    StatCard(
                        "Wallet", "${balances.walletCount}",
                        Modifier.weight(1f),
                    )
                }
            }
        }

        // ---------- Banner + kontrol utama ----------
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(
                    when (status) {
                        FaucetEngine.Status.RUNNING -> BannerKind.SUCCESS
                        FaucetEngine.Status.PAUSED -> BannerKind.WARN
                        else -> BannerKind.INFO
                    },
                    when (status) {
                        FaucetEngine.Status.RUNNING ->
                            "Worker berjalan di foreground service (tetap aktif saat app di background)."
                        FaucetEngine.Status.PAUSED ->
                            "Worker dijeda — checkpoint cursor=${rs.value.cursor} aman."
                        FaucetEngine.Status.STOPPING -> "Sedang berhenti…"
                        else -> "Worker idle. Tekan Start untuk mulai klaim faucet multi-wallet."
                    },
                )
                // v1.5.2: FlowRow — semua tombol wrap rapi dengan tinggi
                // seragam (dulu: tombol terakhir di baris melar vertikal).
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { FlopWorkerService.start(context) },
                        enabled = status == FaucetEngine.Status.IDLE || status == FaucetEngine.Status.STOPPED,
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Start")
                    }
                    OutlinedButton(
                        onClick = { engine.faucet.pause() },
                        enabled = status == FaucetEngine.Status.RUNNING,
                    ) {
                        Icon(Icons.Filled.Pause, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Pause")
                    }
                    OutlinedButton(
                        onClick = { FlopWorkerService.start(context) },
                        enabled = status == FaucetEngine.Status.PAUSED,
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Resume")
                    }
                    OutlinedButton(
                        onClick = { FlopWorkerService.stop(context) },
                        enabled = status == FaucetEngine.Status.RUNNING || status == FaucetEngine.Status.PAUSED,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Stop")
                    }
                    OutlinedButton(onClick = {
                        engine.faucet.resetState()
                        rs.value = engine.store.loadRunState()
                    }) {
                        Icon(Icons.Filled.RestartAlt, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Reset checkpoint")
                    }
                    OutlinedButton(onClick = {
                        // Minta ignore battery optimization (inline; tanpa dialog app)
                        if (Build.VERSION.SDK_INT >= 23) {
                            @Suppress("DEPRECATION")
                            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            try { context.startActivity(i) } catch (e: Exception) { }
                        }
                    }) {
                        Icon(Icons.Filled.Bolt, contentDescription = null)
                        Spacer(Modifier.width(4.dp)); Text("Lepas battery optimization")
                    }
                }
            }
        }

        // ---------- Task Manual (4 tugas via orchestrator) ----------
        // Eksekusi manual = kontrol utama — TIDAK dibungkus gate
        // density.isCompact (Minimalis hanya menyembunyikan hint/subtitle
        // di dalam kartu, bukan tombolnya). Letak: tepat setelah blok
        // kontrol utama worker, sebelum "Tugas yang Dikerjakan".
        item { TaskManualCard() }

        // ---------- Tugas yang dikerjakan (v1.5.2 checkbox) ----------
        // v1.8.0: Minimalis — kartu konfigurasi sekunder disembunyikan;
        // kontrol utama (Start/Pause/Stop) di atas tetap tampil.
        if (!density.isCompact) {
            item {
                SectionCard("Tugas yang Dikerjakan") {
                    MonoText(
                        "Centang tugas yang boleh dijalankan worker & autorun. " +
                            "Perubahan langsung efektif di siklus berikutnya.",
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(4.dp))
                    TaskToggleRow("Request faucet (klaim harian)", cfg.taskFaucetEnabled) { v ->
                        scope.launch { engine.settings.setTaskFaucetEnabled(v) }
                    }
                    TaskToggleRow("Belanja Miner (beli sesi agent dari miner)", cfg.taskSpendEnabled) { v ->
                        scope.launch { engine.settings.setTaskSpendEnabled(v) }
                    }
                    TaskToggleRow("Refill (klaim ulang saat saldo rendah)", cfg.taskRefillEnabled) { v ->
                        scope.launch { engine.settings.setTaskRefillEnabled(v) }
                    }
                    TaskToggleRow("Recovery (pemulihan belanja gagal)", cfg.taskRecoveryEnabled) { v ->
                        scope.launch { engine.settings.setTaskRecoveryEnabled(v) }
                    }
                    TaskToggleRow("Cek voucher", cfg.taskVoucherEnabled) { v ->
                        scope.launch { engine.settings.setTaskVoucherEnabled(v) }
                    }
                    TaskToggleRow("Cek saldo (batch)", cfg.taskBalanceCheckEnabled) { v ->
                        scope.launch { engine.settings.setTaskBalanceCheckEnabled(v) }
                    }
                }
            }
        }

        // ---------- Checkpoint ----------
        // v1.8.0: Minimalis — kartu checkpoint (statistik sekunder)
        // disembunyikan; Detail menambah metadata run_state.
        if (!density.isCompact) {
            item {
                SectionCard("Checkpoint (run_state.json)") {
                    val p = progress
                    if (p != null && p.total > 0) {
                        // FlopProgress menerima fraksi 0..1 (bukan persen).
                        FlopProgress(p.processed.toFloat() / p.total)
                        Spacer(Modifier.height(6.dp))
                    }
                    MonoText(
                        "status=${rs.value.status} cursor=${rs.value.cursor} processed=${rs.value.processed} " +
                            "total=${rs.value.total} cycle=${rs.value.cycle} batch=${rs.value.batch}",
                        maxLines = 3,
                    )
                    // v1.8.0: Detail — metadata run_state yang tersedia di state
                    // (lastAddress, updatedAt) tanpa fetch baru.
                    if (density.showRaw) {
                        MonoText(
                            "lastAddress=${rs.value.lastAddress ?: "-"} updatedAt=${rs.value.updatedAt ?: "-"} " +
                                "interrupted=${rs.value.interrupted} note=${rs.value.note ?: "-"}",
                            maxLines = 3,
                        )
                    }
                    FlopListRow(
                        leading = Icons.Filled.Lan,
                        title = "Proxy Manager",
                        subtitle = "proxy aktif: ${engine.faucet.activeProxyCount}",
                        onClick = {
                            context.startActivity(
                                Intent(context, com.flop.airdrop.ui.ProxyEditorActivity::class.java)
                            )
                        },
                    )
                }
            }
        }

        // ---------- Cek saldo & voucher ----------
        item {
            SectionCard("Cek Saldo & Voucher") {
                FlopListRow(
                    leading = Icons.Filled.Bolt,
                    title = "Cek saldo semua",
                    // v1.8.0: Minimalis — subjudul hint disembunyikan.
                    subtitle = if (density.isCompact) null else "Batch ${50} paralel untuk semua wallet",
                    trailing = { FlopBadge(if (busyBalance) "Jalan" else "Siap", ok = !busyBalance) },
                    onClick = {
                        if (!busyBalance) {
                            busyBalance = true
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val result = engine.faucet.checkAllBalances(onProgress = { d, t -> })
                                    val total = result.values
                                        .mapNotNull { it.flop?.toDoubleOrNull() }.sum()
                                    withContext(Dispatchers.Main) {
                                        balanceBanner = BannerKind.SUCCESS to
                                            "Saldo ${result.size} wallet diperbarui — total %.4f FLOP".format(total)
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        balanceBanner = BannerKind.ERROR to "Cek saldo gagal: ${e.message}"
                                    }
                                } finally {
                                    withContext(Dispatchers.Main) { busyBalance = false }
                                }
                            }
                        }
                    },
                )
                FlopListRow(
                    leading = Icons.Filled.WaterDrop,
                    title = "Cek voucher",
                    // v1.8.0: Minimalis — subjudul hint disembunyikan.
                    subtitle = if (density.isCompact) null else "Serial, rate-limit aman",
                    trailing = { FlopBadge(if (busyVoucher) "Jalan" else "Siap", ok = !busyVoucher) },
                    onClick = {
                        if (!busyVoucher) {
                            busyVoucher = true
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val v = engine.faucet.checkAllVouchers(onProgress = { d, t -> })
                                    val total = v.values.sum()
                                    withContext(Dispatchers.Main) {
                                        voucherBanner = BannerKind.SUCCESS to
                                            "Voucher: ${v.size} wallet, total %.4f FLOP".format(total)
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        voucherBanner = BannerKind.ERROR to "Cek voucher gagal: ${e.message}"
                                    }
                                } finally {
                                    withContext(Dispatchers.Main) { busyVoucher = false }
                                }
                            }
                        }
                    },
                )
                if (busyBalance) LoadingRow("Cek saldo (batch 50, paralel)…")
                if (busyVoucher) LoadingRow("Cek voucher (serial, rate-limit aman)…")
                StatusBanner(balanceBanner?.first ?: BannerKind.INFO, balanceBanner?.second)
                StatusBanner(voucherBanner?.first ?: BannerKind.INFO, voucherBanner?.second)
            }
        }
    }
}

/**
 * v1.5.2: baris checkbox tugas — label + checkbox di kanan, klik baris juga
 * men-toggle. Dipakai section "Tugas yang Dikerjakan" di tab Worker.
 */
@Composable
private fun TaskToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}
