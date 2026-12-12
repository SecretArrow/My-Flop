package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.ParticipantEngine
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch

/**
 * Participants — daftar partisipan airdrop: ringkasan (total/eligible/aktif
 * 24 jam/skor rata-rata) + status per wallet (kelayakan, alasan, skor
 * aktivitas, progres, klaim/spend/sesi). Sumber data: kontrak engine baru
 * `engine.participants` (summary + statuses + refresh()); klik baris
 * membuka detail inline; "Salin alamat" memakai ClipboardManager lokal.
 */
@Composable
fun ParticipantsScreen(onOpenPane: (String) -> Unit = {}) {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val summary = participantSummary()
    val statuses = participantStatuses()
    var busyRefresh by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    // Baris yang di-expand (satu pada satu waktu) — simpan walletId agar
    // selamat config change.
    var expandedId by rememberSaveable { mutableStateOf<Int?>(null) }

    fun doRefresh() {
        busyRefresh = true
        scope.launch {
            try {
                engine.participants.refresh()
                banner = BannerKind.SUCCESS to "Data partisipan diperbarui"
            } catch (e: Exception) {
                banner = BannerKind.ERROR to "Refresh gagal: ${e.message ?: e::class.java.simpleName}"
            } finally {
                busyRefresh = false
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header + tombol refresh di actions slot ----------
        item {
            FlopHeaderBar(
                title = "Partisipan",
                subtitle = "Kelayakan & aktivitas semua wallet airdrop",
                actions = {
                    IconButton(onClick = { doRefresh() }, enabled = !busyRefresh) {
                        if (busyRefresh) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh partisipan")
                        }
                    }
                },
            )
        }

        // ---------- Banner status ----------
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                banner?.let { (kind, msg) -> StatusBanner(kind, msg) }
                summary?.message?.takeIf { it.isNotBlank() }?.let {
                    StatusBanner(BannerKind.INFO, it)
                }
                if (statuses.isEmpty() && !busyRefresh) {
                    StatusBanner(
                        BannerKind.INFO,
                        "Belum ada data partisipan — tekan ikon refresh di kanan atas.",
                    )
                }
            }
        }

        // ---------- StatCard ringkasan 2x2 ----------
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Total Wallet", "${summary?.totalWallets ?: 0}",
                    Modifier.weight(1f), icon = Icons.Filled.Groups,
                )
                StatCard(
                    "Eligible", "${summary?.eligible ?: 0}",
                    Modifier.weight(1f),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(
                    "Aktif 24 Jam", "${summary?.activeToday ?: 0}",
                    Modifier.weight(1f),
                )
                StatCard(
                    "Skor Rata-rata", "${summary?.avgScore ?: 0}",
                    Modifier.weight(1f),
                )
            }
        }

        // ---------- Daftar partisipan per wallet ----------
        items(statuses, key = { it.address }) { p ->
            val expanded = expandedId == p.walletId
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlopListRow(
                    leading = Icons.Filled.Groups,
                    title = "#${p.walletId} ${p.address.take(8)}…",
                    subtitle = "Skor ${p.activityScore} • ${p.tier} • " +
                        "%.2f FLOP".format(p.balanceFlop),
                    trailing = {
                        FlopBadge(if (p.eligible) "Eligible" else "Belum", ok = p.eligible)
                    },
                    onClick = { expandedId = if (expanded) null else p.walletId },
                )
                if (expanded) {
                    SectionCard("Detail #${p.walletId}") {
                        // Alasan kelayakan (list pendek per kontrak engine).
                        if (p.reasons.isEmpty()) {
                            MonoText("Tidak ada catatan kelayakan.", maxLines = 2)
                        } else {
                            p.reasons.forEach { r ->
                                MonoText("• $r", maxLines = 2)
                            }
                        }
                        // Progres kesiapan partisipan. FlopProgress menerima
                        // fraksi 0..1; progressPct kontrak engine berformat
                        // persen (0..100) — normalisasi aman untuk keduanya.
                        val pctRaw = p.progressPct.coerceAtLeast(0f)
                        val pctFrac = if (pctRaw > 1f) pctRaw / 100f else pctRaw
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Progres",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(Modifier.width(10.dp))
                            FlopProgress(pctFrac, Modifier.weight(1f))
                            Spacer(Modifier.width(10.dp))
                            MonoText("${(pctFrac * 100).toInt()}%")
                        }
                        // Statistik mini per wallet (field langsung kontrak).
                        MonoText(
                            "klaim: ${p.claims} • spend sukses: ${p.spendsOk} • sesi: ${p.sessions}",
                            maxLines = 1,
                        )
                        TextButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(p.address))
                                banner = BannerKind.SUCCESS to
                                    "Alamat #${p.walletId} disalin ke clipboard"
                            },
                        ) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Salin alamat")
                        }
                    }
                }
            }
        }

        // Napas bawah agar baris terakhir tidak menempel tepi layar.
        item { Spacer(Modifier.size(4.dp)) }
    }
}

/**
 * Helper kontrak: kumpulkan ringkasan partisipan dari
 * `engine.participants.summary` (StateFlow engine participant).
 */
@Composable
private fun participantSummary(): ParticipantEngine.ParticipantSummary? {
    val engine = FlopApp.instance.engine
    val s by engine.participants.summary.collectAsState()
    return s
}

/**
 * Helper kontrak: kumpulkan status per wallet dari
 * `engine.participants.statuses` (StateFlow baru) — kosong bila belum ada.
 */
@Composable
private fun participantStatuses(): List<ParticipantEngine.ParticipantStatus> {
    val engine = FlopApp.instance.engine
    val s by engine.participants.statuses.collectAsState()
    return s
}
