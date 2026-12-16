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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.logTagColor
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.BannerKind

/**
 * Logs v1.5.3 — dua tingkat filter: (1) chips TAG seperti sebelumnya, (2)
 * baris chips KATEGORI TUGAS baru — REQ FAUCET / BELANJA FLOP / RECOVERY /
 * REFILL / SETUP — memetakan baris log ke tugas yang menghasilkannya
 * (lihat [LogHub.categoryOf]); tiap chip menampilkan jumlah barisnya.
 * Fitur lama dipertahankan: ring buffer 2000, urutan terbaru dulu, warna
 * [logTagColor], filter tag, rememberSaveable.
 *
 * v1.8.0: density UI — Minimalis menyembunyikan subjudul, banner jumlah,
 * dan metadata waktu/tag per baris; Detail menampilkan baris log penuh
 * tanpa ellipsis. Standart: perilaku lama dipertahankan.
 */
@Composable
fun LogsScreen() {
    val logs by LogHub.logs.collectAsState()
    // v1.8.0: density UI aktif — dibaca sekali di root layar.
    val density = LocalUiDensity.current

    // Filter tag aktif; null = semua tag. rememberSaveable selamat config change.
    var filterTag by rememberSaveable { mutableStateOf<String?>(null) }
    // v1.5.3: filter kategori tugas aktif; null = semua kategori.
    var filterCat by rememberSaveable { mutableStateOf<String?>(null) }

    val allTags = LogHub.Tag.entries.map { it.name }
    // Terapkan kedua filter secara berlapis (tag DAN kategori).
    val shown = logs.filter { e ->
        (filterTag == null || e.tag.name == filterTag) &&
            (filterCat == null || e.category.name == filterCat)
    }
    // Hitungan per kategori untuk label chip (dihitung dari logs setelah
    // filter tag, supaya angka konsisten dengan apa yang sedang ditampilkan).
    val catCounts = remember(filterTag, logs) {
        logs.filter { filterTag == null || it.tag.name == filterTag }
            .groupingBy { it.category }.eachCount()
    }
    val reversed = shown.asReversed()
    // Ambil context di scope composable (bukan di dalam lambda LazyListScope
    // yang bukan composable) — dipakai klik baris log → LogDetailActivity.
    val ctx = androidx.compose.ui.platform.LocalContext.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // ---------- Header ----------
        item {
            // Minimalis: subjudul header disembunyikan.
            FlopHeaderBar(
                "Log",
                if (density.isCompact) null else "Log live engine (ring buffer ${2000} baris)",
            )
        }

        // ---------- Banner jumlah baris ----------
        // Minimalis: banner statistik jumlah baris disembunyikan.
        if (!density.isCompact) {
            item {
                StatusBanner(
                    if (logs.isEmpty()) BannerKind.INFO else BannerKind.SUCCESS,
                    if (logs.isEmpty()) "Belum ada log." else "${shown.size} baris ditampilkan dari ${logs.size}"
                )
            }
        }

        // ---------- Filter chips TAG (baris 1) ----------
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

        // ---------- Filter chips KATEGORI TUGAS (baris 2, v1.5.3) ----------
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip("SEMUA TUGAS", filterCat == null) { filterCat = null }
                listOf(
                    LogHub.LogCategory.FAUCET to "REQ FAUCET",
                    LogHub.LogCategory.BELANJA to "BELANJA FLOP",
                    LogHub.LogCategory.RECOVERY to "RECOVERY",
                    LogHub.LogCategory.REFILL to "REFILL",
                    LogHub.LogCategory.SETUP to "SETUP",
                ).forEach { (cat, label) ->
                    val n = catCounts[cat] ?: 0
                    FilterChip(label, filterCat == cat.name, n) {
                        filterCat = if (filterCat == cat.name) null else cat.name
                    }
                }
                // OTHER juga tersedia (log worker/AI/airplane di luar tugas).
                val nOther = catCounts[LogHub.LogCategory.OTHER] ?: 0
                FilterChip("LAINNYA", filterCat == "OTHER", nOther) {
                    filterCat = if (filterCat == "OTHER") null else "OTHER"
                }
            }
        }

        // ---------- Baris log (MonoText + warna tag) ----------
        // v1.12: indeks ikut key — dua log identik pada ms yang sama dari
        // worker paralel tidak lagi menghasilkan key duplikat (crash
        // IllegalArgumentException "Key was already used").
        // v1.17.2: baris log jadi CLICKABLE — membuka LogDetailActivity dengan
        // pesan lengkap (keluhan "pesan di logs terlalu panjang"): di sini
        // pesan dipotong 2 baris, isi penuh dibaca di layar detail.
        itemsIndexed(
            reversed,
            key = { i, e -> "$i:${e.time}:${e.tag.name}:${e.message.hashCode()}" },
        ) { _, e ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(6.dp),
                    )
                    .clickable {
                        ctx.startActivity(
                            android.content.Intent(
                                ctx,
                                com.flop.airdrop.ui.LogDetailActivity::class.java,
                            )
                                .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_MESSAGE, e.message)
                                .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_TIME_TEXT, e.timeText)
                                .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_TAG, e.tag.name)
                                .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_LINE, e.line)
                        )
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                // Minimalis: metadata sekunder per baris (waktu & tag)
                // disembunyikan — pesan utama tetap tampil.
                if (!density.isCompact) {
                    MonoText(
                        "[${e.timeText}] ",
                        // Detail: tanpa lebar tetap agar tidak terpotong ellipsis.
                        modifier = if (density.showRaw) {
                            Modifier.padding(end = 4.dp)
                        } else {
                            Modifier.width(70.dp)
                        },
                    )
                    MonoText(
                        "[${e.tag.name}] ",
                        color = logTagColor(e.tag),
                        modifier = if (density.showRaw) {
                            Modifier.padding(end = 4.dp)
                        } else {
                            Modifier.width(80.dp)
                        },
                    )
                }
                // Detail: pesan penuh tanpa batas maxLines (tanpa ellipsis).
                // v1.17.2: Standart/Minimalis kini 2 baris (dulu 3) —
                // pesan panjang dibaca lengkap di LogDetailActivity via klik.
                MonoText(
                    e.message,
                    maxLines = if (density.showRaw) Int.MAX_VALUE else 2,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Chip filter sederhana — aktif bila [selected]; klik memicu [onClick]. */
@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(label, selected, null, onClick)
}

/**
 * v1.5.3: chip filter dengan hitungan baris — [count] opsional (null = tanpa
 * badge); dipakai chips kategori tugas agar jumlah baris per tugas langsung
 * terlihat.
 */
@Composable
private fun FilterChip(label: String, selected: Boolean, count: Int?, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.clickable { onClick() },
    ) {
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (count != null) {
                Text(
                    "($count)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
