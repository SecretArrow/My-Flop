package com.flop.airdrop.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.service.FlopWorkerService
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Worker v1.4.0 — visual pass: FlopHeaderBar + StatCard ringkas (status
 * worker, faucet, saldo) + aksi sebagai FlopListRow. SEMUA fungsi v1.3.0
 * dipertahankan: start/pause/resume/stop, reset checkpoint, battery
 * optimization, checkpoint run_state, proxy manager, cek saldo & voucher.
 * Worker berjalan di foreground service sehingga tetap hidup di latar.
 */
@Composable
fun WorkerScreen() {
    val context = LocalContext.current
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val status by engine.faucet.status.collectAsState()
    val progress by engine.faucet.progress.collectAsState()
    val balances by engine.balanceFlow.collectAsState()
    var balanceBanner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var voucherBanner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busyBalance by remember { mutableStateOf(false) }
    var busyVoucher by remember { mutableStateOf(false) }
    val rs = remember { mutableStateOf(engine.store.loadRunState()) }
    val running = status == FaucetEngine.Status.RUNNING

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            FlopHeaderBar("Worker", "Kontrol faucet worker (foreground service)")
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
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Total FLOP", "%.2f".format(balances.totalFlop),
                    Modifier.weight(1f), icon = Icons.Filled.Bolt,
                )
                StatCard(
                    "Wallet", "${balances.walletCount}",
                    Modifier.weight(1f),
                )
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
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { FlopWorkerService.start(context) },
                        enabled = status == FaucetEngine.Status.IDLE || status == FaucetEngine.Status.STOPPED,
                    ) {
                        Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Start")
                    }
                    OutlinedButton(
                        onClick = { engine.faucet.pause() },
                        enabled = status == FaucetEngine.Status.RUNNING,
                    ) {
                        Icon(Icons.Filled.Pause, null); Spacer(Modifier.width(6.dp)); Text("Pause")
                    }
                    OutlinedButton(
                        onClick = { FlopWorkerService.start(context) },
                        enabled = status == FaucetEngine.Status.PAUSED,
                    ) {
                        Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Resume")
                    }
                    OutlinedButton(
                        onClick = { FlopWorkerService.stop(context) },
                        enabled = status == FaucetEngine.Status.RUNNING || status == FaucetEngine.Status.PAUSED,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(6.dp)); Text("Stop")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        engine.faucet.resetState()
                        rs.value = engine.store.loadRunState()
                    }) { Text("Reset checkpoint") }
                    OutlinedButton(onClick = {
                        // Minta ignore battery optimization (inline; tanpa dialog app)
                        if (Build.VERSION.SDK_INT >= 23) {
                            @Suppress("DEPRECATION")
                            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            try { context.startActivity(i) } catch (e: Exception) { }
                        }
                    }) { Text("Lepas battery optimization") }
                }
            }
        }

        // ---------- Checkpoint ----------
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

        // ---------- Cek saldo & voucher ----------
        item {
            SectionCard("Cek Saldo & Voucher") {
                FlopListRow(
                    leading = Icons.Filled.Bolt,
                    title = "Cek saldo semua",
                    subtitle = "Batch ${50} paralel untuk semua wallet",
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
                    subtitle = "Serial, rate-limit aman",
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
