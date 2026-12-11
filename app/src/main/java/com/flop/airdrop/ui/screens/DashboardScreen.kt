@file:OptIn(ExperimentalMaterial3Api::class)

package com.flop.airdrop.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Paid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardType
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

/** Dashboard: ringkasan status worker, saldo, tombol aksi manual, log terakhir. */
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
    val manual by engine.manualOps.state.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var wallets by remember { mutableStateOf(listOf<Wallet>()) }

    // State dialog "Belanja FLOP"
    var showSpendDialog by remember { mutableStateOf(false) }
    var spendFrom by remember { mutableStateOf("") }
    var spendDest by remember { mutableStateOf("") }
    var spendAmount by remember { mutableStateOf("0.5") }
    var spendError by remember { mutableStateOf<String?>(null) }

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
            SectionCard("Aksi Manual") {
                val busy = manual.busyKind != null
                MonoText(
                    "Klaim faucet, belanja/transfer FLOP, refill, dan refresh saldo — " +
                        "target mengikuti mode akun (manual: wallet aktif).",
                    maxLines = 2,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { scope.launch { engine.manualOps.requestFaucet() } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (manual.busyKind == "faucet") {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Filled.WaterDrop,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Request Faucet")
                    }
                    FilledTonalButton(
                        onClick = {
                            spendFrom = if (AccountMode.isManual(cfg)) cfg.activeWalletAddress else ""
                            if (wallets.none { it.address == spendFrom }) {
                                spendFrom = wallets.firstOrNull()?.address ?: ""
                            }
                            spendError = null
                            showSpendDialog = true
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (manual.busyKind == "spend") {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Filled.ShoppingCart,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Belanja FLOP")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { scope.launch { engine.manualOps.refill() } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (manual.busyKind == "refill") {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Refill")
                    }
                    OutlinedButton(
                        onClick = { scope.launch { engine.manualOps.refreshBalances() } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (manual.busyKind == "balances") {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Filled.Paid,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Refresh Saldo")
                    }
                }
                if (busy) {
                    val busyAddr = manual.busyAddress?.let { " (${it.take(10)}…)" } ?: ""
                    MonoText(
                        "Sedang berjalan: ${opLabel(manual.busyKind)}$busyAddr…",
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                manual.last?.let { r ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (r.ok) Icons.Filled.CheckCircle else Icons.Filled.Error,
                            contentDescription = if (r.ok) "Sukses" else "Gagal",
                            tint = if (r.ok) Color(0xFF22C55E) else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            MonoText(r.message, maxLines = 2)
                            r.txHash?.let { tx ->
                                MonoText(
                                    "tx: $tx",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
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

    if (showSpendDialog) {
        SpendFlopDialog(
            wallets = wallets,
            from = spendFrom,
            onFromChange = { spendFrom = it },
            dest = spendDest,
            onDestChange = { spendDest = it },
            amount = spendAmount,
            onAmountChange = { spendAmount = it },
            error = spendError,
            onDismiss = { showSpendDialog = false },
            onSend = {
                val dest = spendDest.trim()
                val amt = spendAmount.replace(',', '.').toDoubleOrNull()
                spendError = when {
                    dest.isEmpty() -> "Alamat tujuan tidak boleh kosong"
                    amt == null || amt <= 0.0 -> "Jumlah FLOP harus berupa angka lebih dari 0"
                    else -> null
                }
                if (spendError == null && amt != null) {
                    showSpendDialog = false
                    scope.launch {
                        engine.manualOps.spendFlop(
                            address = spendFrom.ifBlank { null },
                            destAddress = dest,
                            amountFlop = amt,
                        )
                    }
                }
            },
        )
    }
}

/** Dialog "Belanja FLOP": pilih wallet sumber, alamat tujuan, jumlah FLOP. */
@Composable
private fun SpendFlopDialog(
    wallets: List<Wallet>,
    from: String,
    onFromChange: (String) -> Unit,
    dest: String,
    onDestChange: (String) -> Unit,
    amount: String,
    onAmountChange: (String) -> Unit,
    error: String?,
    onDismiss: () -> Unit,
    onSend: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val selected = wallets.firstOrNull { it.address == from }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Belanja FLOP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MonoText("Transfer FLOP dari wallet ke alamat tujuan.", maxLines = 2)
                if (wallets.isEmpty()) {
                    MonoText(
                        "Tidak ada wallet — buat dulu di tab Wallets.",
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                    )
                } else {
                    ExposedDropdownMenuBox(
                        expanded = menuOpen,
                        onExpandedChange = { menuOpen = it },
                    ) {
                        OutlinedTextField(
                            value = selected?.let { "#${it.id} ${it.address}" } ?: "",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Wallet sumber") },
                            trailingIcon = {
                                Icon(Icons.Filled.ArrowDropDown, contentDescription = "Pilih wallet")
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                        )
                        ExposedDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            wallets.forEach { w ->
                                DropdownMenuItem(
                                    text = { MonoText("#${w.id} ${w.address}") },
                                    onClick = {
                                        menuOpen = false
                                        onFromChange(w.address)
                                    },
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = dest,
                    onValueChange = onDestChange,
                    label = { Text("Alamat tujuan") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = onAmountChange,
                    label = { Text("Jumlah FLOP") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    MonoText(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onSend) { Text("Kirim") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}

/** Label Indonesia untuk kind operasi manual (faucet/spend/refill/balances). */
private fun opLabel(kind: String?): String = when (kind) {
    "faucet" -> "Request Faucet"
    "spend" -> "Belanja FLOP"
    "refill" -> "Refill"
    "balances" -> "Refresh Saldo"
    else -> "Aksi"
}
