@file:OptIn(ExperimentalMaterial3Api::class)

package com.flop.airdrop.ui.screens

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Paid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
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
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.logTagColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dashboard v1.4.0 — redesign visual: header + grid StatCard 2x2, banner
 * status global (worker/autorun/IP-Guard/pesawat), aksi cepat & kesehatan
 * sebagai FlopListRow, kontrol v1.3.0 yang tidak muat dipindah ke
 * SectionCard "Lainnya" (SEMUA fitur lama dipertahankan).
 *
 * [onOpenPane] membuka pane baru (recovery/gateway/permissions/participants);
 * default {} menjaga kompatibilitas dengan pemanggil lama tanpa argumen.
 */
@Composable
fun DashboardScreen(onOpenPane: (String) -> Unit = {}) {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()

    // ---------- State nyata v1.3.0 ----------
    val status by engine.faucet.status.collectAsState()
    val progress by engine.faucet.progress.collectAsState()
    val logs by LogHub.logs.collectAsState()
    val balances by engine.balanceFlow.collectAsState()
    val watch by engine.minerWatch.status.collectAsState()
    val manual by engine.manualOps.state.collectAsState()
    val guard by engine.ipGuard.state.collectAsState()
    val airplane by engine.airplane.state.collectAsState()
    val autorun by app.autorun.status.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var wallets by remember { mutableStateOf(listOf<Wallet>()) }
    var claimsToday by remember { mutableStateOf(0) }

    // State dialog "Belanja FLOP" (fitur v1.3.0 — dipertahankan).
    var showSpendDialog by remember { mutableStateOf(false) }
    var spendFrom by remember { mutableStateOf("") }
    var spendDest by remember { mutableStateOf("") }
    var spendAmount by remember { mutableStateOf("0.5") }
    var spendError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    // Muat daftar wallet + hitung klaim faucet sukses HARI INI dari data
    // nyata state.json / wallet (pola sama dengan AutorunEngine.faucetClaimedToday).
    // Dihitung ulang tiap ada hasil operasi manual baru, siklus autorun baru,
    // atau progres worker berubah. IO di Dispatchers.IO (tanpa blocking composition).
    LaunchedEffect(manual.last?.atMs, autorun.cycle, progress?.processed) {
        wallets = withContext(Dispatchers.IO) { engine.store.loadWallets() }
        val states = withContext(Dispatchers.IO) { engine.store.loadClaimStates() }
        val today = LocalDate.now().toString()
        claimsToday = wallets.count { w ->
            (w.faucetStatus == "success" && isoToLocalDate(w.faucetLastAt) == today) ||
                (states[w.address]?.success == true && isoToLocalDate(states[w.address]?.lastAt) == today)
        }
    }

    // ---------- Turunan tampilan ----------
    val busy = manual.busyKind != null
    // Sesi aktif = worker faucet jalan + pemantau miner jalan + autorun jalan.
    val sessionsActive = listOf(
        status == FaucetEngine.Status.RUNNING,
        watch.running,
        autorun.running,
    ).count { it }
    // Wallet aktif: mode manual -> wallet terpilih; selected -> jumlah ter-cek;
    // automatic -> semua.
    val activeWalletText = when {
        AccountMode.isSelected(cfg) -> "Terpilih ${cfg.selectedWalletAddresses.size}"
        AccountMode.isManual(cfg) ->
            wallets.firstOrNull { it.address == cfg.activeWalletAddress }
                ?.let { "#${it.id} ${it.address.take(8)}…" } ?: "(belum)"
        else -> "Semua (${balances.walletCount})"
    }
    val faucetPct = progress
        ?.takeIf { it.total > 0 }
        ?.let { it.processed.toFloat() / it.total } ?: 0f
    val targetDesc = when {
        AccountMode.isSelected(cfg) ->
            if (cfg.selectedWalletAddresses.isEmpty()) "belum ada wallet ter-cek"
            else "${cfg.selectedWalletAddresses.size} wallet terpilih"
        AccountMode.isManual(cfg) ->
            wallets.firstOrNull { it.address == cfg.activeWalletAddress }
                ?.let { "#${it.id} ${it.address.take(8)}…" } ?: "wallet aktif belum dipilih"
        else -> "semua wallet eligible"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            FlopHeaderBar("Dashboard", "Ringkasan status, saldo, dan aksi cepat")
        }

        // ---------- Grid StatCard 2x2 ----------
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Saldo Total", "%.2f FLOP".format(balances.totalFlop),
                    Modifier.weight(1f), icon = Icons.Filled.Bolt,
                )
                StatCard(
                    "Wallet Aktif", activeWalletText,
                    Modifier.weight(1f), icon = Icons.Filled.AccountBalanceWallet,
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Klaim Hari Ini", "$claimsToday",
                    Modifier.weight(1f), icon = Icons.Filled.WaterDrop,
                )
                StatCard(
                    "Sesi Aktif", "$sessionsActive",
                    Modifier.weight(1f), icon = Icons.Filled.HealthAndSafety,
                )
            }
        }

        // ---------- Banner status global (semua dari state nyata) ----------
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusBanner(
                    when (status) {
                        FaucetEngine.Status.RUNNING -> BannerKind.SUCCESS
                        FaucetEngine.Status.PAUSED, FaucetEngine.Status.STOPPING -> BannerKind.WARN
                        else -> BannerKind.INFO
                    },
                    when (status) {
                        FaucetEngine.Status.RUNNING ->
                            "Worker berjalan — progres ${progress?.processed ?: 0}/${progress?.total ?: 0} (cycle ${progress?.cycle ?: 1})"
                        FaucetEngine.Status.PAUSED -> "Worker dijeda. Buka tab Worker untuk resume."
                        FaucetEngine.Status.STOPPING -> "Worker sedang berhenti (checkpoint disimpan)…"
                        else -> "Worker idle. Buka tab Worker untuk mulai klaim faucet."
                    },
                )
                StatusBanner(
                    when {
                        autorun.running && !autorun.waitingForWallet -> BannerKind.SUCCESS
                        cfg.autorun -> BannerKind.WARN
                        else -> BannerKind.INFO
                    },
                    when {
                        autorun.waitingForWallet -> "Autorun menunggu wallet eligible…"
                        autorun.running ->
                            "Autorun aktif — siklus #${autorun.cycle} " +
                                "(faucet:+${autorun.actionsDone.faucetOk} " +
                                "spend:+${autorun.actionsDone.spendOk} " +
                                "refill:+${autorun.actionsDone.refillOk})"
                        cfg.autorun -> "Autorun aktif di setting tapi loop belum berjalan."
                        else -> "Autorun nonaktif — gunakan aksi manual di bawah."
                    },
                )
                if (autorun.running || cfg.autorun) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (autorun.running) {
                            androidx.compose.material3.OutlinedButton(onClick = {
                                app.autorun.stop()
                            }) { Text("Stop Autorun", style = MaterialTheme.typography.labelMedium) }
                        } else {
                            androidx.compose.material3.OutlinedButton(onClick = {
                                scope.launch { app.autorun.start() }
                            }) { Text("Mulai Autorun", style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
                if (cfg.ipGuardEnabled) {
                    StatusBanner(
                        BannerKind.INFO,
                        "IP-Guard aktif — IP saat ini: ${guard.currentIp ?: "belum diketahui"}",
                    )
                }
                guard.lastBlockedReason?.let { reason ->
                    StatusBanner(BannerKind.WARN, "IP-Guard: $reason")
                }
                if (cfg.airplaneEnabled) {
                    StatusBanner(
                        when {
                            airplane.rotating -> BannerKind.WARN
                            airplane.waitingManual || airplane.manualInstruction != null -> BannerKind.WARN
                            else -> BannerKind.INFO
                        },
                        when {
                            airplane.rotating ->
                                "Rotasi IP (Mode Pesawat) sedang berjalan — metode ${airplane.method}"
                            airplane.manualInstruction?.isNotBlank() == true -> airplane.manualInstruction
                            airplane.waitingManual -> "Menunggu Mode Pesawat dinyalakan manual…"
                            else -> "Rotasi pesawat siap (metode ${cfg.airplaneMethod})."
                        },
                    )
                }
            }
        }

        // ---------- Aksi cepat (fitur manual v1.3.0 dipertahankan) ----------
        item {
            SectionCard("Aksi Cepat") {
                MonoText(
                    "Klaim faucet, belanja/transfer FLOP, refill, dan refresh saldo — " +
                        "target mengikuti mode akun (pilih sendiri: hanya wallet ter-cek).",
                    maxLines = 2,
                )
                FlopListRow(
                    leading = Icons.Filled.WaterDrop,
                    title = "Klaim Faucet",
                    subtitle = "Klaim faucet — $targetDesc",
                    trailing = {
                        if (manual.busyKind == "faucet") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch { engine.manualOps.requestFaucet() } },
                )
                FlopListRow(
                    leading = Icons.Filled.ShoppingCart,
                    title = "Belanja Manual",
                    subtitle = "Transfer FLOP dari wallet ke alamat tujuan",
                    trailing = {
                        if (manual.busyKind == "spend") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = {
                        if (!busy) {
                            spendFrom = if (AccountMode.isManual(cfg)) cfg.activeWalletAddress else ""
                            if (wallets.none { it.address == spendFrom }) {
                                spendFrom = wallets.firstOrNull()?.address ?: ""
                            }
                            spendError = null
                            showSpendDialog = true
                        }
                    },
                )
                FlopListRow(
                    leading = Icons.Filled.Refresh,
                    title = "Refill",
                    subtitle = "Isi ulang saldo wallet dengan klaim faucet",
                    trailing = {
                        if (manual.busyKind == "refill") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch { engine.manualOps.refill() } },
                )
                FlopListRow(
                    leading = Icons.Filled.Paid,
                    title = "Refresh Saldo",
                    subtitle = "Cek ulang saldo live semua wallet",
                    trailing = {
                        if (manual.busyKind == "balances") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch { engine.manualOps.refreshBalances() } },
                )
                if (busy) {
                    val busyAddr = manual.busyAddress?.let { " (${it.take(10)}…)" } ?: ""
                    MonoText(
                        "Sedang berjalan: ${opLabel(manual.busyKind)}$busyAddr…",
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { engine.manualOps.requestStop() },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                        ),
                    ) { Text("Stop ${opLabel(manual.busyKind)}") }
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

        // ---------- Kesehatan: pintasan ke pane v1.4.0 ----------
        item {
            SectionCard("Kesehatan") {
                FlopListRow(
                    leading = Icons.Filled.HealthAndSafety,
                    title = "Pemulihan Belanja",
                    subtitle = "Klasifikasi SPEND_REQUIRED & langkah pemulihan wallet",
                    onClick = { onOpenPane("recovery") },
                )
                FlopListRow(
                    leading = Icons.Filled.Lan,
                    title = "Gateway Otomatis",
                    subtitle = "Rotasi IP, proxy, dan gateway faucet otomatis",
                    onClick = { onOpenPane("gateway") },
                )
                FlopListRow(
                    leading = Icons.Filled.VerifiedUser,
                    title = "Perizinan",
                    subtitle = "Status izin Android (notifikasi, storage, battery)",
                    onClick = { onOpenPane("permissions") },
                )
                FlopListRow(
                    leading = Icons.Filled.Groups,
                    title = "Partisipan",
                    subtitle = "Kelayakan & aktivitas semua wallet airdrop",
                    onClick = { onOpenPane(PANE_PARTICIPANTS) },
                )
            }
        }

        // ---------- Mode akun & pilihan wallet (v1.5) ----------
        item {
            SectionCard("Wallet yang Diproses") {
                MonoText(
                    "Pilih wallet mana yang boleh diproses faucet, belanja, refill, " +
                        "dan worker — semua fitur mengikuti mode ini.",
                    maxLines = 2,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        AccountMode.AUTOMATIC to "Semua Wallet",
                        AccountMode.MANUAL to "Satu Wallet",
                        AccountMode.SELECTED to "Pilih Sendiri",
                    ).forEach { (value, label) ->
                        androidx.compose.material3.FilterChip(
                            selected = cfg.accountMode == value,
                            onClick = { scope.launch { engine.settings.setAccountMode(value) } },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                when (cfg.accountMode) {
                    AccountMode.AUTOMATIC ->
                        MonoText("Mode Automatic — semua wallet diproses.", maxLines = 2)
                    AccountMode.MANUAL -> {
                        if (wallets.isEmpty()) {
                            MonoText("Tidak ada wallet — buat di tab Wallets.", maxLines = 2)
                        } else {
                            MonoText(
                                "Mode Satu Wallet — wallet aktif: " +
                                    "${cfg.activeWalletAddress.ifBlank { "(belum dipilih)" }}",
                                maxLines = 2,
                            )
                            wallets.forEach { w ->
                                FlopListRow(
                                    leading = Icons.Filled.AccountBalanceWallet,
                                    title = "#${w.id}",
                                    subtitle = w.address,
                                    trailing = {
                                        RadioButton(
                                            selected = w.address == cfg.activeWalletAddress,
                                            onClick = null,
                                        )
                                    },
                                    onClick = {
                                        scope.launch { engine.settings.setActiveWalletAddress(w.address) }
                                    },
                                )
                            }
                        }
                    }
                    AccountMode.SELECTED -> {
                        if (wallets.isEmpty()) {
                            MonoText("Tidak ada wallet — buat di tab Wallets.", maxLines = 2)
                        } else {
                            val checkedCount = wallets.count { it.address in cfg.selectedWalletAddresses }
                            MonoText(
                                "Mode Pilih Sendiri — centang wallet yang ingin diproses " +
                                    "($checkedCount/${wallets.size} terpilih):",
                                maxLines = 2,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                // v1.5.1: aksi pilihan dengan IKON (select-all /
                                // clear / invert) — konsisten dengan tab Wallets.
                                androidx.compose.material3.OutlinedButton(onClick = {
                                    scope.launch {
                                        engine.settings.setSelectedWalletAddresses(
                                            wallets.map { it.address }.toSet()
                                        )
                                    }
                                }) {
                                    Icon(Icons.Filled.SelectAll, contentDescription = null)
                                    Spacer(Modifier.width(4.dp)); Text("Semua")
                                }
                                androidx.compose.material3.OutlinedButton(onClick = {
                                    scope.launch { engine.settings.setSelectedWalletAddresses(emptySet()) }
                                }) {
                                    Icon(Icons.Filled.Deselect, contentDescription = null)
                                    Spacer(Modifier.width(4.dp)); Text("Kosong")
                                }
                                androidx.compose.material3.OutlinedButton(onClick = {
                                    scope.launch {
                                        val inverted = wallets.map { it.address }
                                            .filter { it !in cfg.selectedWalletAddresses }.toSet()
                                        engine.settings.setSelectedWalletAddresses(inverted)
                                    }
                                }) {
                                    Icon(Icons.Filled.FlipCameraAndroid, contentDescription = null)
                                    Spacer(Modifier.width(4.dp)); Text("Balik")
                                }
                            }
                            wallets.forEach { w ->
                                val checked = w.address in cfg.selectedWalletAddresses
                                FlopListRow(
                                    leading = Icons.Filled.AccountBalanceWallet,
                                    title = "#${w.id}",
                                    subtitle = w.address,
                                    trailing = {
                                        androidx.compose.material3.Checkbox(
                                            checked = checked,
                                            onCheckedChange = { want ->
                                                scope.launch {
                                                    val cur = cfg.selectedWalletAddresses
                                                    val next = if (want) cur + w.address else cur - w.address
                                                    engine.settings.setSelectedWalletAddresses(next)
                                                }
                                            },
                                        )
                                    },
                                    onClick = {
                                        scope.launch {
                                            val cur = cfg.selectedWalletAddresses
                                            val next = if (checked) cur - w.address else cur + w.address
                                            engine.settings.setSelectedWalletAddresses(next)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    else -> MonoText("mode tidak dikenal: ${cfg.accountMode}", maxLines = 2)
                }
                FlopListRow(
                    leading = Icons.Filled.Paid,
                    title = "Worker Faucet",
                    subtitle = "status=${status.name} • progres ${progress?.processed ?: 0}/" +
                        "${progress?.total ?: 0} • cycle ${progress?.cycle ?: 1}",
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FlopBadge(status.name, ok = status == FaucetEngine.Status.RUNNING)
                        }
                    },
                )
                FlopListRow(
                    leading = Icons.Filled.CheckCircle,
                    title = "Pemantau Miner",
                    subtitle = "${watch.freeCount} kosong dari ${watch.miners.size} miner • " +
                        "auto-spend ${watch.autoSpendOkCount}/${watch.autoSpendCount}",
                    trailing = {
                        FlopBadge("${watch.freeCount} kosong", ok = watch.freeCount > 0)
                    },
                )
                // Progres klaim worker batch ini (FlopProgress menerima 0..1).
                FlopProgress(faucetPct)
            }
        }

        // ---------- Aktivitas terakhir (fitur v1.3.0 — dipertahankan) ----------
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

/** Parse ISO instant -> tanggal lokal; null bila format tidak dikenal. */
private fun isoToLocalDate(iso: String?): String? = try {
    iso?.let { Instant.parse(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() }
} catch (e: Exception) {
    null
}
