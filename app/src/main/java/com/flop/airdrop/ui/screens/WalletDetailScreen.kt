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
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Paid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.formatFlopShort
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
 * WalletDetailScreen (v1.6.0) — detail SATU wallet (dibuka dari tab Wallets
 * lewat WalletDetailActivity dengan extra address):
 *  1. Header: FlopHeaderBar + salin alamat + muat ulang data.
 *  2. Banner status lokal + hasil operasi manual terakhir (manualOps.last).
 *  3. "Saldo & Voucher": saldo cache (balances.json) + cek saldo live & voucher
 *     live hanya untuk wallet ini (busy flag terpisah per tombol).
 *  4. "Statistik Partisipasi": tier/skor/klaim/belanja/sesi + progres harian +
 *     alasan kelayakan (dari engine.participants.statuses).
 *  5. "Faucet": status runtime wallet (faucetStatus/tx/attempts) + state.json.
 *  6. "Aksi Cepat": request faucet & refill khusus wallet ini + form belanja
 *     inline (manualOps — mutex: semua tombol disable saat busy + tombol Stop).
 *  7. "Riwayat Kirim & Recovery": 10 entri terbaru dari spendJournal.
 *  8. "Identitas": id, address penuh, DID, createdAt, derivation.
 *
 * Semua feedback INLINE via StatusBanner (tanpa Snackbar/Toast/AlertDialog);
 * file IO dibungkus Dispatchers.IO (pola DashboardScreen/ProxyEditorScreen).
 */
@Composable
fun WalletDetailScreen(address: String, onBack: () -> Unit) {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    // ---------- State lokal ----------
    var wallet by remember { mutableStateOf<Wallet?>(null) }
    var balanceEntry by remember { mutableStateOf<BalanceEntry?>(null) }
    var claimState by remember { mutableStateOf<WalletClaimState?>(null) }
    var loadBusy by remember { mutableStateOf(true) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    // Hasil cek live per tombol (busy flag terpisah sesuai kontrak screen).
    var liveBalance by remember { mutableStateOf<Double?>(null) }
    var busyBalance by remember { mutableStateOf(false) }
    var voucherValue by remember { mutableStateOf<Double?>(null) }
    var voucherChecked by remember { mutableStateOf(false) }
    var busyVoucher by remember { mutableStateOf(false) }

    // Form belanja inline: default jumlah dari setting agentMinFlop.
    var spendDest by rememberSaveable { mutableStateOf("") }
    var spendAmount by rememberSaveable { mutableStateOf("") }
    var spendEdited by rememberSaveable { mutableStateOf(false) }
    var spendError by remember { mutableStateOf<String?>(null) }

    // ---------- State engine reaktif ----------
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    val manual by engine.manualOps.state.collectAsState()
    val statuses by engine.participants.statuses.collectAsState()
    val journal by engine.spendJournal.entries.collectAsState()

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    // Default jumlah belanja dari setting (agentMinFlop) selama user belum
    // pernah mengedit field jumlah sendiri.
    LaunchedEffect(cfg.agentMinFlop) {
        if (!spendEdited) spendAmount = cfg.agentMinFlop.toString()
    }

    // ---------- Pemuat data (file IO di Dispatchers.IO) ----------
    fun reload() {
        loadBusy = true
        scope.launch(Dispatchers.IO) {
            try {
                val w = engine.store.loadWallets().find { it.address == address }
                val b = engine.store.loadBalances()[address]
                val c = engine.store.loadClaimStates()[address]
                withContext(Dispatchers.Main) {
                    wallet = w
                    balanceEntry = b
                    claimState = c
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    banner = BannerKind.ERROR to
                        "Gagal memuat data wallet: ${e.message ?: e::class.java.simpleName}"
                }
            } finally {
                withContext(Dispatchers.Main) { loadBusy = false }
            }
        }
    }

    // Muat awal + muat ulang tiap hasil operasi manual baru (faucet/refill/
    // belanja memperbarui faucetStatus wallet di wallets.json).
    LaunchedEffect(manual.last?.atMs) { reload() }

    // ---------- Turunan tampilan ----------
    val busy = manual.busyKind != null
    val shortAddr = address.take(6) + "…" + address.takeLast(6)
    val w = wallet
    val notFound = w == null && !loadBusy
    val part = statuses.firstOrNull { it.address == address }
    val spends = journal
        .filter { it.address == address }
        .sortedByDescending { it.createdAtMs }
        .take(10)

    Scaffold { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---------- 1. Header: salin alamat + muat ulang ----------
            item {
                FlopHeaderBar(
                    title = if (w != null) "Wallet #${w.id}" else "Detail Wallet",
                    subtitle = shortAddr,
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = {
                            clipboard.setText(AnnotatedString(address))
                            banner = BannerKind.SUCCESS to "Alamat disalin ke clipboard"
                        }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Salin alamat")
                        }
                        IconButton(onClick = { if (!loadBusy) reload() }, enabled = !loadBusy) {
                            if (loadBusy) {
                                CircularProgressIndicator(
                                    Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(Icons.Filled.Refresh, contentDescription = "Muat ulang data")
                            }
                        }
                    },
                )
            }

            // ---------- 2. Banner status lokal + hasil manual terakhir ----------
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    banner?.let { (kind, msg) -> StatusBanner(kind, msg) }
                    manual.last?.let { r ->
                        val tx = r.txHash?.let { " — tx: ${it.take(24)}…" } ?: ""
                        StatusBanner(
                            if (r.ok) BannerKind.SUCCESS else BannerKind.ERROR,
                            "Manual: ${r.message}$tx",
                        )
                    }
                }
            }

            // ---------- Wallet tidak ditemukan: peringatan + tombol kembali ----------
            if (notFound) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatusBanner(
                            BannerKind.WARN,
                            "Wallet tidak ditemukan — mungkin sudah dihapus. " +
                                "Tutup halaman ini dan buka kembali dari tab Wallets.",
                        )
                        Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                            Text("Kembali")
                        }
                    }
                }
            } else if (w == null) {
                // Masih memuat data pertama kali.
                item { LoadingRow("Memuat data wallet…") }
            }

            // ---------- Section detail (hanya bila wallet ketemu) ----------
            if (w != null) {
                // ===== 3. Saldo & Voucher =====
                item {
                    SectionCard("Saldo & Voucher") {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatCard(
                                "Saldo (cache)",
                                // v1.17: formatFlopShort presisi adaptif;
                                // "Belum ada" hanya bila cache null.
                                balanceEntry?.flop?.toDoubleOrNull()
                                    ?.let { formatFlopShort(it) + " FLOP" } ?: "Belum ada",
                                Modifier.weight(1f),
                                icon = Icons.Filled.AccountBalanceWallet,
                            )
                            val vv = voucherValue
                            StatCard(
                                "Voucher",
                                when {
                                    !voucherChecked -> "Belum dicek"
                                    vv != null -> "%.4f FLOP".format(vv)
                                    else -> "Tidak tersedia"
                                },
                                Modifier.weight(1f),
                                icon = Icons.Filled.Paid,
                            )
                        }
                        FlopListRow(
                            leading = Icons.Filled.Bolt,
                            title = "Cek Saldo (wallet ini)",
                            subtitle = "Saldo live via RPC — hanya wallet ini",
                            onClick = {
                                if (!busyBalance) {
                                    busyBalance = true
                                    scope.launch {
                                        try {
                                            // v1.17: liveBalanceFlopOrNull membedakan "gagal
                                            // cek" (null) dari "saldo 0" — 0.0 lama dibaca
                                            // sebagai saldo kosong padahal RPC error.
                                            val v = engine.transfer.liveBalanceFlopOrNull(address)
                                            liveBalance = v
                                            if (v == null) {
                                                banner = BannerKind.WARN to
                                                    "cek gagal: RPC tidak mengembalikan saldo"
                                            } else {
                                                banner = BannerKind.SUCCESS to
                                                    "Saldo: %.4f FLOP".format(v)
                                                // persist merge ke balances.json (entry
                                                // wallet lain dipertahankan) + update state
                                                // lokal agar StatCard "Saldo (cache)" ikut.
                                                try {
                                                    val merged = engine.store.loadBalances().toMutableMap()
                                                    merged[address] = BalanceEntry(
                                                        address, null, v.toString(),
                                                    )
                                                    engine.store.saveBalances(merged)
                                                    balanceEntry = merged[address]
                                                } catch (_: Exception) { }
                                            }
                                        } catch (e: Exception) {
                                            banner = BannerKind.ERROR to
                                                "Cek saldo gagal: ${e.message ?: e::class.java.simpleName}"
                                        } finally {
                                            busyBalance = false
                                        }
                                    }
                                }
                            },
                        )
                        if (busyBalance) LoadingRow("Memeriksa saldo live…")
                        val lb = liveBalance
                        if (lb != null) {
                            MonoText(
                                "Saldo live terakhir: " + formatFlopShort(lb) + " FLOP",
                                maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlopListRow(
                            leading = Icons.Filled.Paid,
                            title = "Cek Voucher (wallet ini)",
                            subtitle = "Voucher agent live — hanya wallet ini",
                            onClick = {
                                if (!busyVoucher) {
                                    busyVoucher = true
                                    scope.launch {
                                        try {
                                            val v = engine.agent.voucherFlop(address)
                                            voucherChecked = true
                                            voucherValue = v
                                            banner = if (v != null) {
                                                BannerKind.SUCCESS to
                                                    "Voucher: %.4f FLOP".format(v)
                                            } else {
                                                BannerKind.WARN to "Voucher tidak tersedia"
                                            }
                                        } catch (e: Exception) {
                                            voucherChecked = true
                                            voucherValue = null
                                            banner = BannerKind.ERROR to
                                                "Cek voucher gagal: ${e.message ?: e::class.java.simpleName}"
                                        } finally {
                                            busyVoucher = false
                                        }
                                    }
                                }
                            },
                        )
                        if (busyVoucher) LoadingRow("Memeriksa voucher…")
                    }
                }

                // ===== 4. Statistik Partisipasi =====
                item {
                    SectionCard("Statistik Partisipasi") {
                        val p = part
                        if (p == null) {
                            MonoText(
                                "Belum ada data partisipan untuk wallet ini — buka tab " +
                                    "Partisipan lalu tekan refresh.",
                                maxLines = 2,
                            )
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FlopBadge("Tier: ${p.tier}", ok = p.activityScore >= 25)
                                FlopBadge(
                                    if (p.eligible) "Eligible" else "Belum Eligible",
                                    ok = p.eligible,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                StatCard(
                                    "Skor Aktivitas", "${p.activityScore}/100",
                                    Modifier.weight(1f), icon = Icons.Filled.Groups,
                                )
                                StatCard(
                                    "Klaim Sukses", "${p.claims}",
                                    Modifier.weight(1f),
                                )
                            }
                            MonoText(
                                "belanja sukses: ${p.spendsOk} • sesi compute: ${p.sessions}",
                                maxLines = 1,
                            )
                            // Progres harian: progressPct kontrak engine berformat
                            // persen (0..100) — normalisasi ke fraksi 0..1 untuk
                            // FlopProgress (pola ParticipantsScreen).
                            val pctRaw = p.progressPct.coerceAtLeast(0f)
                            val pctFrac = if (pctRaw > 1f) pctRaw / 100f else pctRaw
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Progres Harian", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.width(10.dp))
                                FlopProgress(pctFrac, Modifier.weight(1f))
                                Spacer(Modifier.width(10.dp))
                                MonoText("${(pctFrac * 100).toInt()}%")
                            }
                            if (p.reasons.isEmpty()) {
                                MonoText(
                                    "Tidak ada catatan kelayakan — wallet eligible.",
                                    maxLines = 2,
                                )
                            } else {
                                p.reasons.forEach { r ->
                                    MonoText("• $r", maxLines = 2)
                                }
                            }
                        }
                    }
                }

                // ===== 5. Faucet =====
                item {
                    SectionCard("Faucet") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlopBadge(
                                "status: ${w.faucetStatus ?: "belum ada"}",
                                ok = w.faucetStatus == "success",
                            )
                            if (claimState?.success == true) {
                                FlopBadge("state.json: sukses", ok = true)
                            }
                        }
                        w.faucetTxHash?.let { tx ->
                            MonoText("tx: ${tx.take(24)}…", maxLines = 1)
                        }
                        MonoText(
                            "attempts: ${w.faucetAttempts ?: 0} • requests: " +
                                "${w.faucetRequests ?: 0} • terakhir: ${w.faucetLastAt ?: "-"}",
                            maxLines = 2,
                        )
                        if (w.faucetHttp != null || !w.faucetReason.isNullOrBlank()) {
                            MonoText(
                                "http ${w.faucetHttp ?: "-"}: ${w.faucetReason ?: "-"}",
                                maxLines = 2,
                            )
                        }
                        claimState?.let { cs ->
                            MonoText(
                                "state.json — attempts: ${cs.attempts} • requests: " +
                                    "${cs.requests} • lastAt: ${cs.lastAt ?: "-"}",
                                maxLines = 2,
                            )
                            cs.txHash?.let { tx ->
                                MonoText("state tx: ${tx.take(24)}…", maxLines = 1)
                            }
                        }
                    }
                }

                // ===== 6. Aksi Cepat (semua via manualOps — mutex global) =====
                item {
                    SectionCard("Aksi Cepat") {
                        FlopListRow(
                            leading = Icons.Filled.WaterDrop,
                            title = "Request Faucet (wallet ini)",
                            subtitle = "Klaim faucet hanya untuk wallet ini",
                            onClick = {
                                if (!busy) {
                                    scope.launch(Dispatchers.IO) { engine.manualOps.requestFaucet(address) }
                                }
                            },
                        )
                        FlopListRow(
                            leading = Icons.Filled.Refresh,
                            title = "Refill (wallet ini)",
                            subtitle = "Klaim faucet ulang tanpa cek saldo — wallet ini",
                            onClick = {
                                if (!busy) {
                                    scope.launch(Dispatchers.IO) { engine.manualOps.refill(address) }
                                }
                            },
                        )
                        // Form belanja inline: alamat tujuan + jumlah FLOP.
                        OutlinedTextField(
                            value = spendDest,
                            onValueChange = { spendDest = it },
                            label = { Text("Alamat tujuan") },
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = spendAmount,
                            onValueChange = {
                                spendAmount = it
                                spendEdited = true
                            },
                            label = { Text("Jumlah FLOP") },
                            singleLine = true,
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        spendError?.let {
                            MonoText(it, maxLines = 2, color = MaterialTheme.colorScheme.error)
                        }
                        Button(
                            onClick = {
                                val dest = spendDest.trim()
                                val amt = spendAmount.replace(',', '.').toDoubleOrNull()
                                spendError = when {
                                    dest.isEmpty() -> "Alamat tujuan tidak boleh kosong"
                                    amt == null || amt <= 0.0 ->
                                        "Jumlah FLOP harus berupa angka lebih dari 0"
                                    else -> null
                                }
                                if (spendError == null && amt != null) {
                                    scope.launch(Dispatchers.IO) {
                                        engine.manualOps.spendFlop(
                                            address = address,
                                            destAddress = dest,
                                            amountFlop = amt,
                                        )
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                // v1.17.5: ikon Send (bukan ShoppingCart) — aksi ini
                                // KIRIM/transfer antar wallet, bukan belanja miner.
                                Icons.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Kirim FLOP")
                        }
                        if (busy) {
                            val busyAddr =
                                manual.busyAddress?.let { " (${it.take(10)}…)" } ?: ""
                            MonoText(
                                "Sedang berjalan: ${manualOpLabel(manual.busyKind)}$busyAddr…",
                                maxLines = 1,
                            )
                            Button(
                                onClick = { engine.manualOps.requestStop() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Stop ${manualOpLabel(manual.busyKind)}") }
                        }
                    }
                }

                // ===== 7. Riwayat Kirim & Recovery =====
                item {
                    // v1.17.5: "Riwayat Kirim & Recovery" — isi jurnal = transfer
                    // (kirim FLOP ke dest), bukan belanja sesi agent.
                    SectionCard("Riwayat Kirim & Recovery") {
                        if (spends.isEmpty()) {
                            MonoText(
                                "Belum ada riwayat kirim/recovery untuk wallet ini.",
                                maxLines = 2,
                            )
                        } else {
                            spends.forEach { e ->
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        MonoText(
                                            "tx#${e.id} ${e.status} ${e.amountFlop} FLOP → " +
                                                "${e.dest.take(8)}… (attempts ${e.attempts})",
                                            maxLines = 1,
                                        )
                                        if (e.error != null) {
                                            MonoText(
                                                "error: ${e.error}",
                                                maxLines = 1,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                    FlopBadge(
                                        e.status,
                                        ok = e.status == SpendJournal.STATUS_CONFIRMED,
                                    )
                                }
                            }
                        }
                    }
                }

                // ===== 8. Identitas =====
                item {
                    SectionCard("Identitas") {
                        MonoText("wallet #${w.id}", maxLines = 1)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MonoText(address, maxLines = 2, modifier = Modifier.weight(1f))
                            IconButton(onClick = {
                                clipboard.setText(AnnotatedString(address))
                                banner = BannerKind.SUCCESS to "Alamat disalin ke clipboard"
                            }) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = "Salin alamat",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlopBadge(
                                if (!w.did.isNullOrBlank()) "DID terdaftar" else "DID belum ada",
                                ok = !w.did.isNullOrBlank(),
                            )
                            w.derivation?.let { FlopBadge("derivation $it", ok = false) }
                        }
                        MonoText("dibuat: ${w.createdAt}", maxLines = 1)
                        w.did?.takeIf { it.isNotBlank() }?.let { did ->
                            MonoText("did: ${did.take(24)}…", maxLines = 1)
                        }
                    }
                }
            }

            // Napas bawah agar baris terakhir tidak menempel tepi layar.
            item { Spacer(Modifier.size(4.dp)) }
        }
    }
}

/**
 * Label Indonesia untuk kind operasi manual (faucet/spend/refill/balances).
 * v1.17.5: kind "spend" = kirim/transfer FLOP antar wallet (bukan belanja).
 */
private fun manualOpLabel(kind: String?): String = when (kind) {
    "faucet" -> "Request Faucet"
    "spend" -> "Kirim / Transfer FLOP"
    "refill" -> "Refill"
    "balances" -> "Refresh Saldo"
    else -> "Aksi"
}
