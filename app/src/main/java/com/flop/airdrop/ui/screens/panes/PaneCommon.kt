package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.BannerKind
import kotlinx.coroutines.launch

/**
 * PaneCommon (v1.4) — fondasi bersama seluruh pane Settings per-item:
 *  - [PaneState]: snapshot konfigurasi + helper edit (re-snapshot setelah block).
 *  - [rememberPaneState]: membaca snapshot SEKALI via LaunchedEffect (tanpa
 *    runBlocking berulang) lalu koleksi flow agar perubahan lintas pane live.
 *  - [PaneScaffold]: kerangka seragam — FlopHeaderBar + LazyColumn + pola
 *    SectionCard supaya semua 15 pane tampil konsisten.
 */

/** State pane: snapshot cfg saat ini + fungsi edit yang re-snapshot setelah block.
 *  [edit] BUKAN suspend (dipanggil dari onClick/onCheckedChange); parameter
 *  block-nya yang suspend, dieksekusi di scope coroutine pane. */
data class PaneState<S>(
    val cfg: S,
    val edit: (suspend AppSettings.() -> Unit) -> Unit,
)

/**
 * State pane standar untuk [AppSettings.Snapshot]: snapshot dibaca sekali di
 * LaunchedEffect (bukan runBlocking per komposisi), lalu snapshotFlow diikuti
 * agar edit dari pane lain / engine terlihat live. [edit] menjalankan block
 * suspend pada AppSettings lalu me-refresh snapshot.
 */
@Composable
fun rememberPaneState(): PaneState<AppSettings.Snapshot?> {
    val engine = FlopApp.instance.engine
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf<AppSettings.Snapshot?>(null) }

    // Baca awal SEKALI + ikuti flow untuk update berikutnya.
    LaunchedEffect(Unit) {
        cfg = engine.settings.snapshot()
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    val edit: (suspend AppSettings.() -> Unit) -> Unit = { block ->
        scope.launch {
            engine.settings.block()
            cfg = engine.settings.snapshot()
        }
    }
    return PaneState(cfg, edit)
}

/**
 * Kerangka pane seragam: Scaffold + [FlopHeaderBar] (judul + subjudul +
 * tombol kembali via onExit) + LazyColumn ber-SectionCard. Semua pane v1.4
 * memakai ini supaya header, spacing (16dp), dan padding konsisten.
 */
@Composable
fun PaneScaffold(
    header: String,
    subtitle: String?,
    onExit: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            FlopHeaderBar(
                title = header,
                subtitle = subtitle,
                onBack = onExit,
                modifier = Modifier.padding(start = 4.dp, end = 16.dp, top = 4.dp),
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/**
 * Kartu "danger zone" seragam — SectionCard dengan judul merah + banner
 * peringatan; dipakai pane dengan aksi destruktif (mis. hapus data).
 */
@Composable
fun DangerCard(
    title: String,
    warning: String,
    content: @Composable () -> Unit,
) {
    SectionCard(title) {
        StatusBanner(BannerKind.WARN, warning)
        content()
    }
}

/** Baris teks bantu seragam di dalam SectionCard. */
@Composable
fun HintText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
