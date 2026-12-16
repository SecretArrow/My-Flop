package com.flop.airdrop.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.logTagColor
import com.flop.airdrop.engine.LogHub.Tag

/**
 * LogDetailScreen (v1.17.2) — pesan log LENGKAP tanpa dipotong maxLines.
 * Ditampilkan di LogDetailActivity; dibuka dengan klik baris log di LogsScreen
 * maupun "Aktivitas Terakhir" Dashboard. Scaffold + innerPadding memastikan
 * konten tidak menabrak status bar / navigation bar sistem Android.
 */
@Composable
fun LogDetailScreen(
    timeText: String,
    tag: String,
    message: String,
    line: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    // Tag diparse ulang dari nama (extra Intent hanya string) — fallback INFO.
    val parsedTag = Tag.entries.firstOrNull { it.name == tag } ?: Tag.INFO
    var copied by remember { mutableStateOf(false) }

    Scaffold { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
        ) {
            item {
                FlopHeaderBar(
                    title = "Detail Log",
                    subtitle = "Pesan lengkap",
                    onBack = onBack,
                )
            }
            if (copied) {
                item {
                    StatusBanner(BannerKind.SUCCESS, "Baris log tersalin ke clipboard.")
                }
            }
            item {
                // Header entry: waktu + tag berwarna, selalu tampil (meski
                // Minimalis) — konteks pesan penting di layar detail.
                MonoText("[$timeText] ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                MonoText(
                    "[$tag] ",
                    color = logTagColor(parsedTag),
                )
            }
            item {
                // Pesan lengkap — tanpa maxLines, wrap seluruh baris.
                MonoText(
                    message,
                    maxLines = Int.MAX_VALUE,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                // v1.17.2: aksi salin baris utuh (format "[HH:mm:ss] [TAG] pesan")
                // — pesan panjang (hash tx, detail error) mudah dibagikan.
                androidx.compose.foundation.layout.Column {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                as? ClipboardManager ?: return@TextButton
                            cm.setPrimaryClip(ClipData.newPlainText("log", line.ifBlank { message }))
                            copied = true
                        },
                    ) {
                        androidx.compose.material3.Text("Salin baris lengkap")
                    }
                }
            }
        }
    }
}
