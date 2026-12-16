package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.ManualTaskOrchestrator.ExecMode
import com.flop.airdrop.engine.ManualTaskOrchestrator.TaskProgress
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Task Manual — section eksekusi manual 4 tugas (Request Faucet, Buy /
 * Belanja, Recovery, Refill) lewat `engine.orchestrator`
 * (ManualTaskOrchestrator) + transfer manual lewat `engine.manualOps`.
 *
 * Semua feedback INLINE di dalam kartu (progress per wallet, hasil
 * OpResult, peringatan rotasi IP, tombol Stop) — tanpa Snackbar/Toast/
 * AlertDialog. Busy diambil dari StateFlow engine (`manualOps.state` +
 * `orchestrator.progress`), bukan var remember, supaya status tombol
 * tetap akurat saat pindah tab (desain Task Manual §2/§4).
 */
@Composable
fun TaskManualCard() {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val manual by engine.manualOps.state.collectAsState()
    val progress by engine.orchestrator.progress.collectAsState()
    val density = LocalUiDensity.current
    // Busy HARUS dari state engine — var remember mati saat pindah tab
    // sehingga tombol re-enable padahal operasi masih berjalan.
    val busy = manual.busyKind != null || progress?.running == true
    var buyExpanded by rememberSaveable { mutableStateOf(false) }

    // Muat ulang ringkasan saldo tiap hasil operasi manual baru (pola
    // WalletDetailScreen) — StatCard "Total FLOP" di WorkerScreen ikut segar.
    LaunchedEffect(manual.last?.atMs) { engine.refreshBalancesAfterJob() }

    SectionCard("Task Manual") {
        MonoText(
            if (density.isCompact) "Eksekusi manual — progres & hasil inline."
            else "Empat tugas manual untuk semua wallet terpilih. " +
                "Progres per wallet, hasil, dan Stop tampil di sini (tanpa popup).",
            maxLines = 2,
        )

        // ---------- 4 baris tugas (semua dalam 1 kartu) ----------
        TaskManualRow(
            icon = Icons.Filled.WaterDrop,
            title = "Request Faucet",
            subtitle = if (density.isCompact) null else "Klaim faucet semua wallet eligible",
            active = manual.busyKind == "faucet",
            enabled = !busy,
            onClick = { scope.launch(Dispatchers.IO) { engine.orchestrator.faucetTask() } },
        )

        TaskManualRow(
            icon = Icons.Filled.ShoppingCart,
            // v1.17.5: judul dibedakan — KIRIM (transfer antar wallet) vs
            // BELANJA (beli sesi agent dari miner). Form inline punya dua
            // chip: "Kirim / Transfer FLOP" dan "Beli sesi agent".
            title = "Kirim / Belanja",
            subtitle = if (density.isCompact) null
            else "Kirim FLOP ke alamat lain ATAU beli sesi agent dari miner",
            // Baris ini mencakup dua mode formnya: transfer manual
            // (spendFlop → busyKind "spend") dan sesi agent
            // (buyTask → busyKind "agent_session").
            active = manual.busyKind == "agent_session" || manual.busyKind == "spend",
            enabled = !busy,
            badge = { FlopBadge(if (buyExpanded) "Tutup" else "Buka", ok = false) },
            onClick = { buyExpanded = !buyExpanded },
        )
        // Form inline DI DALAM SectionCard yang sama (bukan dialog).
        if (buyExpanded) {
            TaskBuyForm(
                busy = busy,
                onSpend = { dest, amt ->
                    scope.launch(Dispatchers.IO) {
                        // address null → wallet eligible otomatis (ManualOps).
                        engine.manualOps.spendFlop(destAddress = dest, amountFlop = amt)
                    }
                },
                onSession = { scope.launch(Dispatchers.IO) { engine.orchestrator.buyTask() } },
            )
        }

        TaskManualRow(
            icon = Icons.Filled.HealthAndSafety,
            title = "Recovery",
            subtitle = if (density.isCompact) null else "Pulihkan transfer gagal (jurnal + retry)",
            active = manual.busyKind == "recovery",
            enabled = !busy,
            onClick = { scope.launch(Dispatchers.IO) { engine.orchestrator.recoveryTask() } },
        )

        TaskManualRow(
            icon = Icons.Filled.Refresh,
            title = "Refill",
            subtitle = if (density.isCompact) null else "Klaim ulang faucet semua wallet",
            active = manual.busyKind == "refill",
            enabled = !busy,
            onClick = { scope.launch(Dispatchers.IO) { engine.orchestrator.refillTask() } },
        )

        // ---------- Area progress (sembunyi saat idle) ----------
        TaskProgressPanel(progress = progress)

        // ---------- Area hasil inline (tetap tampil setelah selesai;
        // tertimpa hasil operasi berikutnya, tidak di-clear otomatis) ----------
        manual.last?.let { r ->
            StatusBanner(if (r.ok) BannerKind.SUCCESS else BannerKind.ERROR, r.message)
            r.txHash?.let { MonoText("tx=$it", maxLines = 1) }
            if (density.showRaw && r.detail.isNotBlank()) MonoText(r.detail, maxLines = 4)
        }

        // ---------- Area Stop (hanya saat busy) ----------
        if (busy) {
            if (progress?.stopRequested == true) {
                LoadingRow("Berhenti di titik aman…")
            }
            Button(
                onClick = {
                    // Dua jalur stop: manualOps (flag kooperatif ops manual)
                    // + orchestrator (task paralel/serial baru). Stop berhenti
                    // di titik aman antar wallet; hasil parsial tetap dipublikasikan.
                    engine.manualOps.requestStop()
                    engine.orchestrator.requestStop()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Stop, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Stop ${taskLabel(manual.busyKind ?: progress?.kind?.name?.lowercase())}")
            }
        }
    }
}

/**
 * Satu baris tugas manual — [FlopListRow] + indikator trailing:
 * spinner 16dp saat baris ini yang sedang berjalan, FlopBadge("Sibuk")
 * saat operasi LAIN yang berjalan, slot [badge] (dipakai baris Buy untuk
 * Buka/Tutup) saat idle. FlopListRow tidak punya param enabled → guard
 * di onClick + indikator trailing (jangan pakai Modifier.alpha — klik
 * tetap masuk).
 */
@Composable
private fun TaskManualRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    active: Boolean,
    enabled: Boolean,
    badge: (@Composable RowScope.() -> Unit)? = null,
    onClick: () -> Unit,
) {
    FlopListRow(
        leading = icon,
        title = title,
        subtitle = subtitle,
        trailing = {
            when {
                active -> CircularProgressIndicator(
                    Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                !enabled -> FlopBadge("Sibuk", ok = false)
                badge != null -> badge()
            }
        },
        onClick = { if (enabled) onClick() },
    )
}

/**
 * Form inline di bawah baris "Kirim / Belanja" (DALAM SectionCard yang
 * sama, bukan dialog). Dua chip mode yang survive config-change
 * (rememberSaveable): "spend" = transfer FLOP (alamat + jumlah +
 * validasi inline merah), "agent" = beli sesi agent. Semua field
 * disabled saat busy.
 */
@Composable
private fun TaskBuyForm(
    busy: Boolean,
    onSpend: (String, Double) -> Unit,
    onSession: () -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf("spend") } // "spend" | "agent"
    var dest by rememberSaveable { mutableStateOf("") }
    var amount by rememberSaveable { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Chip mode aktif di-disable — sekaligus indikator mode terpilih.
            OutlinedButton(
                onClick = { mode = "spend" },
                enabled = !busy && mode != "spend",
            ) { Text("Kirim / Transfer FLOP") }
            OutlinedButton(
                onClick = { mode = "agent" },
                enabled = !busy && mode != "agent",
            ) { Text("Beli sesi agent") }
        }
        if (mode == "spend") {
            OutlinedTextField(
                value = dest,
                onValueChange = {
                    dest = it
                    err = null
                },
                label = { Text("Alamat tujuan") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = amount,
                onValueChange = {
                    amount = it
                    err = null
                },
                label = { Text("Jumlah FLOP") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            // Validasi inline merah (bukan popup): alamat tidak boleh kosong;
            // jumlah harus angka > 0 (koma desimal diterima, di-normalisasi).
            err?.let { MonoText(it, maxLines = 2, color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = {
                    val d = dest.trim()
                    val a = amount.replace(',', '.').toDoubleOrNull()
                    err = when {
                        d.isEmpty() -> "Alamat tujuan tidak boleh kosong"
                        a == null || a <= 0.0 -> "Jumlah FLOP harus angka lebih dari 0"
                        else -> null
                    }
                    if (err == null && a != null) onSpend(d, a)
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.ShoppingCart,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Kirim FLOP")
            }
        } else {
            MonoText(
                "Sesi agent: wallet planned pertama + offer termurah (lihat tab Agent).",
                maxLines = 2,
            )
            Button(
                onClick = onSession,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Jalankan sesi")
            }
        }
    }
}

/**
 * Panel progres task orchestrator — tidak tampil saat idle (progress
 * null, atau done==0 && !running). Isi: badge mode eksekusi aktif,
 * progress bar (fraksi 0..1, BUKAN persen — guard total > 0 agar tidak
 * ÷0), baris loading done/total, alamat wallet berjalan, peringatan
 * (warning + kasus tepi rotasi IP), dan baris per-wallet saat density
 * Detail.
 */
@Composable
private fun TaskProgressPanel(progress: TaskProgress?) {
    val p = progress ?: return
    if (!p.running && p.done == 0) return
    val density = LocalUiDensity.current

    // Badge mode dipilih dari progress.mode orchestrator (bukan ditebak
    // UI dari settings); DIRECT_SERIAL = ok false (netral, sinyal risiko).
    if (p.mode != null) {
        FlopBadge(execModeLabel(p.mode, p.parallelCount), ok = p.mode != ExecMode.DIRECT_SERIAL)
    }
    if (p.total > 0) {
        FlopProgress(p.done.toFloat() / p.total)
    }
    LoadingRow("${taskLabel(p.kind.name.lowercase())}: ${p.done}/${p.total} wallet…")
    p.currentAddress?.let { addr ->
        MonoText("#${p.currentIndex} ${addr.take(10)}… • ${p.statusLine}", maxLines = 1)
    }
    p.warning?.let { StatusBanner(BannerKind.WARN, it) }

    // Kasus tepi rotasi IP (mode pesawat): menunggu nyalakan manual &
    // rotasi gagal (wallet di-skip, task lanjut wallet berikutnya).
    p.rotation?.let { rot ->
        if (rot.waitingManual) {
            StatusBanner(BannerKind.WARN, rot.instruction)
            LoadingRow("Menunggu mode pesawat dinyalakan manual…")
        }
        rot.error?.let { e ->
            StatusBanner(BannerKind.ERROR, "Rotasi IP gagal: $e — wallet di-skip")
            // Desain §5: tampilkan IP lama yang tetap terpakai wallet ini.
            rot.ipBefore?.let { ip -> MonoText("IP tetap $ip", maxLines = 1) }
        }
    }

    if (density.showRaw && p.perWallet.isNotEmpty()) {
        MonoText(
            p.perWallet.joinToString(" ") { "#${it.walletId}:${it.status.name.lowercase()}" },
            maxLines = 3,
        )
    }
}

/**
 * Label Indonesia untuk kind operasi manual. Versi sendiri —
 * manualOpLabel di WalletDetailScreen private dan tak kenal
 * "recovery"/"agent_session". Menerima string busyKind ManualOps
 * ("faucet"|"spend"|…) maupun nama enum TaskProgress.kind
 * (dilowercase-kan, mis. AGENT_SESSION → "agent_session").
 */
fun taskLabel(kind: String?): String = when (kind) {
    "faucet" -> "Request Faucet"
    "spend" -> "Kirim / Transfer FLOP"
    "recovery" -> "Recovery"
    "refill" -> "Refill"
    "agent_session" -> "Sesi Agent"
    "balances" -> "Refresh Saldo"
    else -> "Aksi" // null / kind tak dikenal
}

/**
 * Label badge mode eksekusi aktif (teks Indonesia, desain §4):
 * PROXY_PARALLEL → hijau dengan jumlah proxy; AIRPLANE_SERIAL → hijau;
 * DIRECT_SERIAL → netral (IP sama untuk semua wallet — sinyal risiko,
 * bukan error); null → string kosong (badge disembunyikan pemanggil).
 */
fun execModeLabel(m: ExecMode?, parallel: Int): String = when (m) {
    ExecMode.PROXY_PARALLEL -> "Paralel via proxy ×$parallel"
    ExecMode.AIRPLANE_SERIAL -> "Serial + rotasi IP"
    ExecMode.DIRECT_SERIAL -> "Serial direct (IP sama)"
    null -> ""
}
