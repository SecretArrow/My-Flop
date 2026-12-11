package com.flop.airdrop.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.logTagColor
import kotlinx.coroutines.launch

/** Dashboard: ringkasan status worker, jumlah wallet, saldo, log terakhir. */
@Composable
fun DashboardScreen() {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val status by engine.faucet.status.collectAsState()
    val progress by engine.faucet.progress.collectAsState()
    val logs by LogHub.logs.collectAsState()
    val balances by engine.balanceFlow.collectAsState()
    val watch by engine.minerWatch.status.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var wallets by remember { mutableStateOf(listOf<Wallet>()) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }
    LaunchedEffect(Unit) {
        wallets = engine.store.loadWallets()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            val banner = when (status) {
                FaucetEngine.Status.RUNNING -> BannerKind.SUCCESS to
                    "Worker berjalan — progres ${progress?.processed ?: 0}/${progress?.total ?: 0} (cycle ${progress?.cycle ?: 1})"
                FaucetEngine.Status.PAUSED -> BannerKind.WARN to
                    "Worker dijeda. Buka tab Worker untuk resume."
                FaucetEngine.Status.STOPPING -> BannerKind.WARN to
                    "Worker sedang berhenti (checkpoint disimpan)…"
                else -> BannerKind.INFO to
                    "Siap. Buka tab Worker untuk memulai klaim faucet."
            }
            StatusBanner(banner.first, banner.second)
        }
        item {
            SectionCard("Akun Aktif (Manual Mode)") {
                if (cfg.accountMode != AccountMode.MANUAL) {
                    MonoText("Mode: Automatic — semua wallet diproses.")
                } else {
                    MonoText("Wallet aktif: ${cfg.activeWalletAddress.ifBlank { "(belum dipilih)" }}")
                    if (wallets.isEmpty()) {
                        MonoText("Tidak ada wallet — buat di tab Wallets.")
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            wallets.forEach { w ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            scope.launch { engine.settings.setActiveWalletAddress(w.address) }
                                        },
                                ) {
                                    RadioButton(
                                        selected = w.address == cfg.activeWalletAddress,
                                        onClick = null,
                                    )
                                    MonoText("#${w.id} ${w.address}", modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Wallets", "${balances.walletCount}",
                    Modifier.weight(1f), icon = Icons.Filled.AccountBalanceWallet,
                )
                StatCard(
                    "Total FLOP", "%.2f".format(balances.totalFlop),
                    Modifier.weight(1f), icon = Icons.Filled.Bolt,
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Worker", status.name,
                    Modifier.weight(1f), icon = Icons.Filled.Work,
                )
                StatCard(
                    "Proses", "${progress?.processed ?: 0}/${progress?.total ?: 0}",
                    Modifier.weight(1f),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Miner Kosong", "${watch.freeCount}", Modifier.weight(1f),
                    accent = if (watch.freeCount > 0) Color(0xFF16A34A) else MaterialTheme.colorScheme.onSurfaceVariant)
                StatCard("Auto-Spend", "${watch.autoSpendOkCount}/${watch.autoSpendCount}", Modifier.weight(1f))
            }
        }
        item {
            SectionCard("Aktivitas Terakhir") {
                if (logs.isEmpty()) {
                    MonoText("Belum ada log.", maxLines = 2)
                } else {
                    logs.takeLast(12).reversed().forEach { e ->
                        Row {
                            MonoText("[${e.timeText}] ", modifier = Modifier.padding(end = 4.dp))
                            MonoText(
                                "[${e.tag.name}] ",
                                color = logTagColor(e.tag),
                                modifier = Modifier.padding(end = 4.dp),
                            )
                            MonoText(e.message, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
}
