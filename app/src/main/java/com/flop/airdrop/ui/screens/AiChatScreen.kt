package com.flop.airdrop.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import com.flop.airdrop.ai.AiActionRegistry
import com.flop.airdrop.ai.AiOrchestrator
import com.flop.airdrop.ai.AiUiMessage
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner

/**
 * Chat AI Assistant: percakapan dengan orchestrator AI yang bisa menjalankan
 * aksi app (faucet, spend, refill, dll) lewat AiActionRegistry. Seluruh
 * feedback inline via StatusBanner — tanpa Toast/Snackbar.
 */
@Composable
fun AiChatScreen() {
    val app = FlopApp.instance
    val engine = app.engine

    // Scope orchestrator pakai scope app-level (bukan composition scope)
    // agar percakapan tidak hilang saat UI diperbarui.
    val orchestrator = remember {
        AiOrchestrator(
            engine.settings,
            engine,
            AiActionRegistry(engine, engine.settings),
            engine.scope,
        )
    }

    val ui by orchestrator.state.collectAsState()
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
                TextButton(onClick = { orchestrator.clear() }) {
                    Text("Hapus riwayat")
                }
            }
            if (ui.busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("AI sedang bekerja…", style = MaterialTheme.typography.bodySmall)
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
                        "Belum ada percakapan. Ketik pesan di bawah untuk memulai.",
                        maxLines = 2,
                    )
                }
            }
            items(ui.messages.size) { idx ->
                MessageBubble(ui.messages[idx])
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
                    orchestrator.send(input)
                    input = ""
                },
                enabled = !ui.busy && input.isNotBlank() && cfg.aiEnabled,
            ) {
                Icon(Icons.Filled.Send, contentDescription = "Kirim")
            }
        }
    }
}

/** Bubble pesan: user kanan (surfaceVariant), assistant kiri (surface + outline). */
@Composable
private fun MessageBubble(msg: AiUiMessage) {
    val isUser = msg.role == "user"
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
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MonoText(msg.text, maxLines = 30)
                Text(
                    msg.timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
