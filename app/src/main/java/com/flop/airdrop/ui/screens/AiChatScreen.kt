package com.flop.airdrop.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.ai.AiUiMessage
import com.flop.airdrop.ai.AiUiState
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * Chat AI Assistant — v1.14.4 MULTI-TASKING:
 *  - Banyak sesi chat paralel (tab "Sesi 1", "Sesi 2", "+") — tiap sesi
 *    memegang AiOrchestrator sendiri (scope coroutine sendiri) sehingga
 *    permintaan di sesi A TIDAK memblokir sesi B. Dulu: satu orchestrator
 *    global dengan satu mutex — send kedua ditolak sampai yang pertama selesai.
 *  - Tab berjalan ditandai dot "●"; hitungan "Tugas berjalan: N" + tombol
 *    Stop per tugas di header; sesi aktif juga bisa di-Stop.
 *  - Quick action chips tetap ada; hanya nonaktif saat SESI AKTIF sedang
 *    sibuk (sesi lain boleh tetap jalan di latar belakang).
 * Seluruh fungsi lama dipertahankan: send, hapus riwayat, banner inline,
 * auto-scroll, bubble expand-on-tap.
 */
@Composable
fun AiChatScreen() {
    val app = FlopApp.instance
    val engine = app.engine

    // v1.14.4: manager sesi paralel di-hoist ke FlopApp (app-level) — sesi &
    // riwayat selamat dari dispose navigasi; sesi default dibuat di init.
    val manager = remember { app.aiSessions }
    val sessionList by manager.sessionList.collectAsState()
    val busyMap by manager.busyMap.collectAsState()

    var activeId by remember { mutableStateOf(sessionList.firstOrNull()?.id ?: "") }
    // fallback: sesi aktif ditutup → pilih sesi pertama yang tersisa
    val activeMeta = sessionList.firstOrNull { it.id == activeId } ?: sessionList.firstOrNull()
    LaunchedEffect(activeMeta?.id) {
        val id = activeMeta?.id
        if (id != null && id != activeId) activeId = id
    }
    val orch = activeMeta?.let { manager.orchestrator(it.id) }
    // v1.14.4: state sesi aktif — collectAsState dipanggil dalam blok if eksplisit
    // (bukan safe-call berantai) agar compiler Compose menganalisisnya pasti.
    val ui: AiUiState = if (orch != null) {
        val s by orch.state.collectAsState()
        s
    } else {
        AiUiState()
    }

    var input by remember { mutableStateOf("") }
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(ui.messages.size, ui.busy) {
        val itemCount = ui.messages.size + if (ui.busy) 1 else 0
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }

    val providerName = if (cfg.aiProvider == "openrouter") "OpenRouter" else "OpenCode Serve"
    val modelName = (if (cfg.aiProvider == "openrouter") cfg.aiOpenRouterModel else cfg.aiOpenCodeModel)
        .ifBlank { "(default)" }
    val runningCount = busyMap.values.count { it }

    // Aksi cepat (quick action chips) — prompt singkat umum yang memakai aksi
    // AiActionRegistry nyata. Dikirim ke SESI AKTIF; sesi lain tetap bebas
    // menjalankan tugasnya sendiri secara paralel.
    val quickActions = listOf(
        "Klaim faucet sekarang",
        "Cek saldo semua wallet",
        "Berapa miner kosong sekarang?",
        "Apa saran belanja terbaik sekarang?",
        "Buat rencana spend hari ini",
    )

    Column(modifier = Modifier.fillMaxSize()) {
        // ---------- Header status ----------
        SectionCard("AI Assistant", modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    MonoText(
                        "Status: ${if (cfg.aiEnabled) "aktif" else "nonaktif"} • Provider: $providerName",
                    )
                    MonoText("Model: $modelName")
                }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { orch?.clear() }) {
                    Text("Hapus riwayat")
                }
            }
            // v1.14.4: status MULTI-TASKING — hitungan semua sesi yang sedang
            // jalan + tombol Stop per tugas (bukan hanya sesi aktif).
            if (runningCount > 0) {
                MonoText("Tugas berjalan: $runningCount (paralel)")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    sessionList.filter { busyMap[it.id] == true }.forEach { meta ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.clickable { manager.stopSession(meta.id) },
                        ) {
                            Text(
                                "■ Stop ${meta.title}",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            if (ui.busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${activeMeta?.title ?: "Sesi"} sedang bekerja…",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    // v1.14.4: batalkan permintaan SESI AKTIF tanpa menutup sesi.
                    TextButton(onClick = { orch?.cancelCurrent() }) {
                        Text("Stop", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (ui.lastActions.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ui.lastActions.takeLast(6).forEach { action ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                "✅ $action",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        // ---------- Tab sesi (v1.14.4: multi-tasking) ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            sessionList.forEach { meta ->
                val busy = busyMap[meta.id] == true
                val selected = meta.id == (activeMeta?.id ?: "")
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier.clickable { activeId = meta.id },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (busy) "● ${meta.title}" else meta.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                        )
                        // ✕ hanya di tab terpilih & bila ada >1 sesi (manager
                        // menolak menutup sesi terakhir).
                        if (selected && sessionList.size > 1) {
                            Text(
                                " ✕",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .clickable { manager.closeSession(meta.id) },
                            )
                        } else {
                            Spacer(Modifier.width(12.dp))
                        }
                    }
                }
            }
            // v1.14.4: + Sesi — mulai percakapan baru yang berjalan PARALEL
            // dengan sesi yang sedang sibuk.
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Text(
                    "+ Sesi",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .clickable { manager.createSession() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        // ---------- Banner inline ----------
        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!cfg.aiEnabled) {
                StatusBanner(
                    BannerKind.INFO,
                    "AI nonaktif — aktifkan di Settings bagian AI Provider.",
                )
            } else if (cfg.aiProvider != "openrouter" && cfg.aiOpenCodeUrl.isBlank()) {
                StatusBanner(BannerKind.WARN, "Isi OpenCode Serve URL di Settings")
            }
            ui.error?.let { StatusBanner(BannerKind.ERROR, it) }
        }

        // ---------- Daftar pesan (scroll) ----------
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (ui.messages.isEmpty()) {
                item {
                    MonoText(
                        "Belum ada percakapan. Ketik pesan di bawah untuk memulai, " +
                            "atau buka sesi baru (+ Sesi) agar beberapa tugas AI berjalan paralel.",
                        maxLines = 3,
                    )
                }
            }
            // v1.12: key + expand-on-tap — dulu tanpa key (recompose seluruh
            // daftar saat satu pesan berubah) dan maxLines=30 memotong balasan
            // AI panjang tanpa cara membuka penuh.
            itemsIndexed(
                ui.messages,
                key = { i, m -> "$i:${m.timeText}:${m.text.hashCode()}" },
            ) { _, m ->
                MessageBubble(m)
            }
            if (ui.busy) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("AI sedang bekerja…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // ---------- Quick action chips (di atas keyboard) ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            quickActions.forEach { q ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    // v1.14.4: hanya sesi AKTIF yang dicek busy — sesi lain
                    // tetap boleh berjalan paralel di latar belakang.
                    modifier = Modifier.clickable(enabled = !ui.busy && cfg.aiEnabled) {
                        orch?.send(q)
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            q,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }

        // ---------- Kolom input (di luar LazyColumn — tidak ikut scroll) ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("Ketik pesan untuk AI…") },
                enabled = cfg.aiEnabled,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = {
                    orch?.send(input)
                    input = ""
                },
                enabled = !ui.busy && input.isNotBlank() && cfg.aiEnabled,
            ) {
                Icon(Icons.Filled.Send, contentDescription = "Kirim")
            }
        }
    }
}

/** Bubble pesan: user kanan (surfaceVariant), assistant kiri (surface + outline) — rounded 16dp.
 *  v1.12: ketuk bubble toggle maxLines 30 ↔ unlimited (balasan AI panjang). */
@Composable
private fun MessageBubble(msg: AiUiMessage) {
    val isUser = msg.role == "user"
    var expanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            color = if (isUser) {
                MaterialTheme.colorScheme.surfaceVariant
            } else {
                MaterialTheme.colorScheme.surface
            },
            border = if (isUser) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clickable { expanded = !expanded },
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MonoText(msg.text, maxLines = if (expanded) Int.MAX_VALUE else 30)
                Text(
                    msg.timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
