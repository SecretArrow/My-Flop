package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.SpendEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * RecoveryPane (v1.4) — jurnal belanja LIVE dari SpendJournal:
 *  - master toggle auto-recovery (auto_recovery_loop_enabled),
 *  - ringkasan jumlah entri & yang perlu perhatian,
 *  - daftar 20 entri terbaru (waktu, wallet, jumlah FLOP, tujuan, status),
 *  - "Ulangi Semua yang Gagal" bila ada entri failed/needs_review.
 * Jurnal terisi dari belanja manual (Wallets/Agent) maupun autorun, karena
 * semua jalur belanja kini lewat RecoveryEngine.
 */
@Composable
fun RecoveryPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()

    val journal = engine.spendJournal.entries.collectAsState().value
    var busy by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    val sorted = journal.sortedByDescending { it.id }
    val needsAttention = sorted.count {
        it.status == SpendJournal.STATUS_FAILED || it.status == SpendJournal.STATUS_NEEDS_REVIEW
    }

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
        header = "Recovery",
        subtitle = "Pemulihan otomatis & jurnal perjalanan belanja",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("Auto-Recovery") {
                FlopSwitchRow(
                    title = "Auto-recovery realtime",
                    subtitle = "Loop pemulihan menjalankan ulang belanja/refill yang gagal (retry pintar sesuai alasan).",
                    checked = cfg.autoRecoveryLoopEnabled,
                ) { state.edit { setAutoRecoveryLoopEnabled(it) } }
                HintText(
                    "Saat loop aktif, kegagalan belanja (mis. SPEND_REQUIRED atau antrean faucet sibuk) " +
                        "masuk antrean pemulihan dan dicoba lagi saat kondisi memungkinkan. " +
                        "Loop service juga mengulang entri lama tiap 5 menit.",
                )
            }
        }

        item {
            SectionCard("Watchdog Worker") {
                FlopSwitchRow(
                    title = "Restart otomatis saat macet",
                    subtitle = "Bila worker faucet tanpa kemajuan >15 menit, service menghidupkan ulang faucet (maks 3× lalu memberi tahu Anda).",
                    checked = cfg.watchdogAutoRestartEnabled,
                ) { state.edit { setWatchdogAutoRestartEnabled(it) } }
                HintText(
                    "Checkpoint per wallet tetap aman saat restart — tidak ada wallet yang diproses ulang. " +
                        "Matikan bila ingin perilaku v1.4.0 (hanya notifikasi tanpa restart).",
                )
            }
        }

        item {
            SectionCard("Jurnal Belanja") {
                if (sorted.isEmpty()) {
                    HintText("Belum ada catatan belanja — entri muncul otomatis setelah transaksi pertama.")
                } else {
                    HintText(
                        "Total ${sorted.size} entri" +
                            (if (needsAttention > 0) " — $needsAttention perlu perhatian." else "."),
                    )
                    Spacer(Modifier.height(6.dp))
                    if (needsAttention > 0) {
                        androidx.compose.material3.TextButton(
                            enabled = !busy,
                            onClick = {
                                runAction("Ulangi semua") {
                                    // v1.11: lewat manualOps.runRecovery() (mutex
                                    // manual) — progress per entri via onEachEntry.
                                    var n = 0
                                    val r = engine.manualOps.runRecovery(
                                        onEachEntry = { _, _ -> n++ })
                                    if (r.ok) {
                                        "$n entri diproses — re-spend hanya untuk entri yang belum pernah kirim tx; " +
                                            "yang sudah punya tx diverifikasi ulang (anti double-spend)"
                                    } else "tidak ada entri yang layak"
                                }
                            },
                        ) { MonoText("Ulangi Semua yang Gagal", maxLines = 1) }
                        Spacer(Modifier.height(4.dp))
                    }
                    sorted.take(20).forEach { e -> JournalRow(e) }
                    if (sorted.size > 20) {
                        Spacer(Modifier.height(4.dp))
                        HintText("…${sorted.size - 20} entri lebih lama tidak ditampilkan.")
                    }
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

/** Satu baris jurnal: #id+waktu • jumlah → tujuan • status badge. */
@Composable
private fun JournalRow(e: SpendEntry) {
    val time = remember(e.id) {
        runCatching {
            Instant.ofEpochMilli(e.createdAtMs).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        }.getOrDefault("?")
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(96.dp)) {
            MonoText("#${e.id} wallet#${e.walletId}", maxLines = 1)
            HintText(time)
        }
        Column(Modifier.weight(1f)) {
            MonoText(
                "%.4f FLOP → %s…".format(e.amountFlop, e.dest.take(10)),
                maxLines = 1,
            )
            if (e.error != null) {
                HintText("attempt ${e.attempts}: ${e.error.take(60)}")
            }
        }
        FlopBadge(
            text = when (e.status) {
                SpendJournal.STATUS_PENDING -> "PENDING"
                SpendJournal.STATUS_SUBMITTED -> "KIRIM"
                SpendJournal.STATUS_CONFIRMED -> "OK"
                SpendJournal.STATUS_FAILED -> "GAGAL"
                else -> "CEK"
            },
            ok = e.status == SpendJournal.STATUS_CONFIRMED,
        )
    }
}
