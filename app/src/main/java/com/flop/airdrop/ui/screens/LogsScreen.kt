package com.flop.airdrop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.logTagColor
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.BannerKind

/**
 * Logs v1.4.0 — visual pass: FlopHeaderBar + filter chips tag + baris log
 * MonoText dengan warna [logTagColor]. Fitur v1.3.0 (ring buffer 2000,
 * urutan terbaru dulu) dipertahankan; chips filter = tambahan ringan di
 * atas data yang sama (tanpa state baru di engine).
 */
@Composable
fun LogsScreen() {
    val logs by LogHub.logs.collectAsState()

    // Filter tag aktif; null = semua tag. rememberSaveable selamat config change.
    var filterTag by rememberSaveable { mutableStateOf<String?>(null) }
    val allTags = LogHub.Tag.entries.map { it.name }
    val shown = if (filterTag == null) logs else logs.filter { it.tag.name == filterTag }
    val reversed = shown.asReversed()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // ---------- Header ----------
        item {
            FlopHeaderBar("Logs", "Log live engine (ring buffer ${2000} baris)")
        }

        // ---------- Banner jumlah baris ----------
        item {
            StatusBanner(
                if (logs.isEmpty()) BannerKind.INFO else BannerKind.SUCCESS,
                if (logs.isEmpty()) "Belum ada log." else "${shown.size} baris ditampilkan dari ${logs.size}"
            )
        }

        // ---------- Filter chips tag ----------
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip("SEMUA", filterTag == null) { filterTag = null }
                allTags.forEach { t ->
                    FilterChip(t, filterTag == t) { filterTag = if (filterTag == t) null else t }
                }
            }
        }

        // ---------- Baris log (MonoText + warna tag) ----------
        items(reversed, key = { it.time.toString() + it.message.hashCode() }) { e ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(6.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                MonoText("[${e.timeText}] ", modifier = Modifier.width(70.dp))
                MonoText(
                    "[${e.tag.name}] ",
                    color = logTagColor(e.tag),
                    modifier = Modifier.width(80.dp),
                )
                MonoText(e.message, maxLines = 3, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Chip filter sederhana — aktif bila [selected]; klik memicu [onClick]. */
@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.clickable { onClick() },
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
