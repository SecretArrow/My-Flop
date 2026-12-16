package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.engine.SendEngine
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch

/**
 * SendPane (v1.17) — kirim FLOP massal via [SendEngine]:
 *  - Mode: ALL_TO_ONE (semua wallet → satu alamat), BATCH_20_TO_LIST
 *    (chunk 20 wallet, chunk k → penerima k mod N), ONE_TO_MANY (wallet
 *    aktif → setiap penerima).
 *  - Input: alamat tujuan / daftar penerima (multiline, satu per baris /
 *    koma), jumlah tetap atau "max saldo" (dikurangi fee + reserve).
 *  - Fee & pratinjau: tombol "Hitung fee" → estimasi live per tx + ringkasan
 *    total tx & total FLOP.
 *  - Jalankan: Run → progress live (statusLine + hasil per wallet), Stop
 *    kooperatif, banner akhir X/Y sukses.
 * Semua feedback INLINE (StatusBanner) — tanpa Toast/Snackbar/Dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SendPane(onExit: () -> Unit) {
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()

    // Semua input state per-run di memori (spec Send tidak butuh settings
    // persist — AppSettings tidak disentuh).
    var mode by remember { mutableStateOf(SendEngine.SendMode.ALL_TO_ONE) }
    var dest by remember { mutableStateOf("") }
    var recipientsText by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    var maxSaldo by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var feeText by remember { mutableStateOf<String?>(null) }

    val progress = engine.sendEngine.progress.collectAsState().value

    val recipients = remember(recipientsText) {
        recipientsText.split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }
    }
    val amountFlop = amountText.trim().toDoubleOrNull()

    fun runAction(label: String, block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                banner = BannerKind.SUCCESS to "$label: ${block()}"
            } catch (e: Exception) {
                banner = BannerKind.ERROR to "$label gagal: ${e.message ?: e::class.java.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    PaneScaffold(
        header = "Kirim FLOP",
        subtitle = "Kirim massal ke satu/daftar address — fee otomatis",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Semua wallet eligible (mode akun) dipakai sebagai sumber kecuali mode satu-ke-banyak. " +
                    "Estimasi fee memakai RPC payment_queryInfo — gagal → cadangan 0.0001 FLOP.",
            )
        }

        // ===== Mode =====
        item {
            SectionCard("Mode") {
                FlowRow {
                    FilterChip(
                        selected = mode == SendEngine.SendMode.ALL_TO_ONE,
                        onClick = { mode = SendEngine.SendMode.ALL_TO_ONE },
                        label = { Text("Semua → Satu") },
                    )
                    FilterChip(
                        selected = mode == SendEngine.SendMode.BATCH_20_TO_LIST,
                        onClick = { mode = SendEngine.SendMode.BATCH_20_TO_LIST },
                        label = { Text("Batch 20 → Daftar") },
                    )
                    FilterChip(
                        selected = mode == SendEngine.SendMode.ONE_TO_MANY,
                        onClick = { mode = SendEngine.SendMode.ONE_TO_MANY },
                        label = { Text("Satu → Banyak") },
                    )
                }
                HintText(
                    when (mode) {
                        SendEngine.SendMode.ALL_TO_ONE ->
                            "Semua wallet eligible mengirim ke SATU alamat tujuan."
                        SendEngine.SendMode.BATCH_20_TO_LIST ->
                            "Wallet di-chunk 20; chunk k mengirim ke penerima ke-(k mod jumlah penerima)."
                        SendEngine.SendMode.ONE_TO_MANY ->
                            "Wallet AKTIF (wallet pertama eligible — manual: wallet terpilih) mengirim ke SETIAP penerima."
                    },
                )
            }
        }

        // ===== Input tujuan & jumlah =====
        item {
            SectionCard("Tujuan & Jumlah") {
                if (mode == SendEngine.SendMode.ALL_TO_ONE) {
                    OutlinedTextField(
                        value = dest,
                        onValueChange = { dest = it },
                        label = { Text("Alamat tujuan (SS58)") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = recipientsText,
                        onValueChange = { recipientsText = it },
                        label = { Text("Daftar penerima (satu per baris / koma)") },
                        enabled = !busy,
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    HintText("${recipients.size} penerima terbaca.")
                }
                OutlinedTextField(
                    value = if (maxSaldo) "" else amountText,
                    onValueChange = { amountText = it },
                    label = {
                        Text(if (maxSaldo) "Jumlah — max saldo aktif" else "Jumlah FLOP per tx")
                    },
                    singleLine = true,
                    enabled = !busy && !maxSaldo,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow {
                    FilterChip(
                        selected = maxSaldo,
                        onClick = { maxSaldo = !maxSaldo },
                        enabled = !busy,
                        label = {
                            Text(
                                if (mode == SendEngine.SendMode.ONE_TO_MANY) "Max saldo dibagi rata"
                                else "Max saldo (dikurangi fee)",
                            )
                        },
                    )
                }
                HintText(
                    if (maxSaldo) {
                        "Jumlah = saldo live − fee − reserve 0.001 FLOP per tx; saldo tipis otomatis dilewati."
                    } else {
                        "Jumlah tetap sama untuk semua tx (wallet dengan saldo kurang otomatis gagal jujur)."
                    },
                )
            }
        }

        // ===== Fee & Pratinjau =====
        item {
            SectionCard("Fee & Pratinjau") {
                OutlinedButton(
                    enabled = !busy && (
                        (mode == SendEngine.SendMode.ALL_TO_ONE && dest.isNotBlank()) ||
                            (mode != SendEngine.SendMode.ALL_TO_ONE && recipients.isNotEmpty())
                        ),
                    onClick = {
                        // Estimasi fee live — sample dest pertama + jumlah saat
                        // ini (amount opsional: pakai 1.0 bila belum diisi/max).
                        val sampleDest = when (mode) {
                            SendEngine.SendMode.ALL_TO_ONE -> dest.trim()
                            else -> recipients.first()
                        }
                        val sampleAmount = if (!maxSaldo && amountFlop != null && amountFlop > 0.0) {
                            amountFlop
                        } else 1.0
                        runAction("Hitung fee") {
                            val cfg = engine.settings.snapshot()
                            val wallets = AccountMode.select(cfg, engine.store)
                            val from = wallets.firstOrNull()?.address
                                ?: return@runAction "tidak ada wallet eligible untuk sampel fee"
                            val fee = engine.transfer.estimateFeeFlop(sampleDest, sampleAmount, from)
                            if (fee == null) {
                                "— (estimasi gagal — cadangan 0.0001 FLOP/tx dipakai saat kirim)"
                            } else {
                                feeText = "%.6f".format(fee)
                                "%.6f FLOP / tx".format(fee)
                            }
                        }
                    },
                ) { Text("Hitung fee") }
                Spacer(Modifier.height(4.dp))
                MonoText(
                    feeText?.let { "≈ $it FLOP / tx" } ?: "— (fee belum dihitung)",
                    maxLines = 1,
                )
                val txCount = progress.total.takeIf { it > 0 }
                    ?: previewTxCount(engine, mode, recipients)
                if (txCount != null && (amountFlop != null || maxSaldo)) {
                    HintText(
                        "Pratinjau: $txCount tx × ${if (maxSaldo) "max saldo" else "%.6f FLOP".format(amountFlop ?: 0.0)}" +
                            (if (amountFlop != null && !maxSaldo) " = %.6f FLOP total".format(txCount * amountFlop) else ""),
                    )
                }
            }
        }

        // ===== Jalankan =====
        item {
            SectionCard("Jalankan") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        enabled = !busy && inputValid(
                            mode = mode,
                            dest = dest,
                            recipients = recipients,
                            amountFlop = amountFlop,
                            maxSaldo = maxSaldo,
                        ),
                        onClick = {
                            runAction("Kirim") {
                                val cfg = engine.settings.snapshot()
                                val wallets = AccountMode.select(cfg, engine.store)
                                val spec = SendEngine.SendSpec(
                                    mode = mode,
                                    destAddress = dest.trim().ifEmpty { null },
                                    recipients = recipients,
                                    amountFlop = if (maxSaldo) null else amountFlop,
                                    maxSaldo = maxSaldo,
                                    feeAuto = true,
                                )
                                val s = engine.sendEngine.runSend(spec, wallets)
                                if (s.error != null) return@runAction "GAGAL: ${s.error}"
                                buildString {
                                    append("${s.okCount}/${s.results.size} sukses")
                                    append(", ${s.skipCount} dilewati, ${s.failCount} gagal")
                                    append(" — total %.6f FLOP terkirim".format(s.totalSentFlop))
                                    if (s.stopped) append(" (dihentikan)")
                                    s.firstTxHash?.let { append("\ntx pertama: ${it.take(18)}…") }
                                    s.firstError?.let { append("\nerror pertama: ${it.take(60)}") }
                                }
                            }
                        },
                    ) { Text("Kirim Sekarang") }
                    Spacer(Modifier.width(10.dp))
                    OutlinedButton(
                        enabled = busy,
                        onClick = { engine.sendEngine.requestStop() },
                    ) { Text("Stop") }
                }
                if (busy || progress.statusLine.isNotEmpty()) {
                    HintText(progress.statusLine)
                }
            }
        }

        // ===== Hasil per item (live dari progress.results) =====
        if (progress.results.isNotEmpty()) {
            item {
                SectionCard("Hasil (${progress.done}/${progress.total})") {
                    progress.results.takeLast(30).forEach { r -> ResultRow(r) }
                }
            }
        }

        banner?.let { b ->
            item {
                StatusBanner(b.first, b.second)
            }
        }
    }
}

/** Satu baris hasil: address pendek → dest pendek → OK tx / GAGAL / SKIP. */
@Composable
private fun ResultRow(r: SendEngine.SendItemResult) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            MonoText(
                "${short(r.address)} → ${short(r.dest)}" +
                    (r.amountFlop?.let { " %.6f FLOP".format(it) } ?: ""),
                maxLines = 1,
            )
            if (r.error != null) HintText(r.error.take(60))
        }
        FlopBadge(
            text = when {
                r.ok -> "OK"
                r.skipped -> "SKIP"
                else -> "GAGAL"
            },
            ok = r.ok,
        )
    }
}

/** Pendek alamat: 8 awal…4 akhir. */
private fun short(a: String): String =
    if (a.length > 14) "${a.take(8)}…${a.takeLast(4)}" else a

/** Validasi input ringan untuk enable/disable tombol Run. */
private fun inputValid(
    mode: SendEngine.SendMode,
    dest: String,
    recipients: List<String>,
    amountFlop: Double?,
    maxSaldo: Boolean,
): Boolean = when (mode) {
    SendEngine.SendMode.ALL_TO_ONE ->
        dest.isNotBlank() && (maxSaldo || (amountFlop != null && amountFlop > 0.0))
    SendEngine.SendMode.BATCH_20_TO_LIST ->
        recipients.isNotEmpty() && (maxSaldo || (amountFlop != null && amountFlop > 0.0))
    SendEngine.SendMode.ONE_TO_MANY ->
        recipients.isNotEmpty() && (maxSaldo || (amountFlop != null && amountFlop > 0.0))
}

/**
 * Estimasi jumlah tx untuk pratinjau (null = belum bisa dihitung). Wallet
 * eligible dihitung dari snapshot mode akun + store (suspend → runBlocking
 * aman di onClick; pembacaan file cepat).
 */
private fun previewTxCount(
    engine: com.flop.airdrop.engine.FlopEngine,
    mode: SendEngine.SendMode,
    recipients: List<String>,
): Int? = kotlinx.coroutines.runBlocking {
    val walletCount = try {
        val cfg = engine.settings.snapshot()
        AccountMode.select(cfg, engine.store).size
    } catch (_: Exception) {
        0
    }
    when (mode) {
        SendEngine.SendMode.ALL_TO_ONE -> walletCount
        SendEngine.SendMode.BATCH_20_TO_LIST ->
            if (recipients.isEmpty()) null else walletCount
        SendEngine.SendMode.ONE_TO_MANY ->
            if (recipients.isEmpty()) null else recipients.size
    }
}
