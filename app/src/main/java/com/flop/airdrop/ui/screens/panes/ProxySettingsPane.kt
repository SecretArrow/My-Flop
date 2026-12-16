package com.flop.airdrop.ui.screens.panes

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyAssignMode
import com.flop.airdrop.ui.ProxyEditorActivity
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopSwitchRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ProxySettingsPane (v1.10) — pusat pengaturan proxy per-aktivitas:
 *  - Global Proxy ON/OFF (useProxy) — OFF = semua aktivitas lewat koneksi
 *    langsung (bypass total).
 *  - Toggle + mode assignment (wallet_index | sequential) per aktivitas:
 *    Faucet / Belanja FLOP / Recovery / Refill — masing-masing independen.
 *  - Live count proxy per aktivitas + preview assignment wallet→proxy.
 *  - Tombol buka Proxy Manager (editor list per aktivitas).
 * Tanpa Snackbar/Toast/Popup — semua feedback StatusBanner inline.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProxySettingsPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val coordinator = engine.proxyCoordinator
    val state = rememberPaneState()
    val cfg = state.cfg ?: return

    var refresh by remember { mutableStateOf(0) }
    var previewText by remember { mutableStateOf("") }

    // Refresh berkala: count list & assignment bisa berubah saat user edit file.
    LaunchedEffect(Unit) {
        while (true) {
            refresh++
            kotlinx.coroutines.delay(2000)
        }
    }

    fun enabledFor(a: ProxyActivity): Boolean = when (a) {
        ProxyActivity.FAUCET -> cfg.proxyFaucetEnabled
        ProxyActivity.SPEND -> cfg.proxySpendEnabled
        ProxyActivity.RECOVERY -> cfg.proxyRecoveryEnabled
        ProxyActivity.REFILL -> cfg.proxyRefillEnabled
    }
    fun modeFor(a: ProxyActivity): String = when (a) {
        ProxyActivity.FAUCET -> cfg.proxyFaucetMode
        ProxyActivity.SPEND -> cfg.proxySpendMode
        ProxyActivity.RECOVERY -> cfg.proxyRecoveryMode
        ProxyActivity.REFILL -> cfg.proxyRefillMode
    }
    fun setEnabled(a: ProxyActivity, v: Boolean) = state.edit {
        when (a) {
            ProxyActivity.FAUCET -> setProxyFaucetEnabled(v)
            ProxyActivity.SPEND -> setProxySpendEnabled(v)
            ProxyActivity.RECOVERY -> setProxyRecoveryEnabled(v)
            ProxyActivity.REFILL -> setProxyRefillEnabled(v)
        }
    }
    fun setMode(a: ProxyActivity, m: String) = state.edit {
        when (a) {
            ProxyActivity.FAUCET -> setProxyFaucetMode(m)
            ProxyActivity.SPEND -> setProxySpendMode(m)
            ProxyActivity.RECOVERY -> setProxyRecoveryMode(m)
            ProxyActivity.REFILL -> setProxyRefillMode(m)
        }
    }

    // Preview assignment aktivitas FAUCET (contoh nyata; mode per aktivitas
    // lain bisa dilihat di Proxy Manager tab masing-masing).
    LaunchedEffect(cfg, refresh) {
        val text = withContext(Dispatchers.Default) {
            buildPreviewFor(ProxyActivity.FAUCET, engine)
        }
        previewText = text
    }

    PaneScaffold(
        header = "Proxy",
        subtitle = "Routing per-aktivitas: Faucet · Kirim/Belanja · Recovery · Refill",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Semua request aktivitas ber-proxy AKTIF wajib lewat proxy yang " +
                    "di-assign. Bila proxy gagal/terblokir: request gagal jujur (tidak pernah " +
                    "diam-dih direct). Matikan toggle untuk aktivitas itu bila mau direct.",
            )
        }

        // ---------- Global ----------
        item {
            SectionCard("Global") {
                FlopSwitchRow(
                    title = "Gunakan proxy",
                    subtitle = "OFF = SEMUA aktivitas lewat koneksi langsung (bypass total, abaikan toggle per-aktivitas).",
                    checked = cfg.useProxy,
                ) { state.edit { setUseProxy(it) } }
                if (!cfg.useProxy) {
                    StatusBanner(BannerKind.WARN, "Proxy global OFF — semua request kini direct. Toggle per-aktivitas tidak berpengaruh.")
                }
            }
        }

        // ---------- Per aktivitas ----------
        ProxyActivity.values().forEach { a ->
            item {
                SectionCard("Aktivitas: ${a.label()}") {
                    FlopSwitchRow(
                        title = "Proxy untuk ${a.label()}",
                        subtitle = "Hanya mempengaruhi ${a.label()} — aktivitas lain tidak berubah.",
                        checked = enabledFor(a),
                    ) { setEnabled(a, it) }
                    if (cfg.useProxy && enabledFor(a)) {
                        Text("Mode assignment:", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilterChip(
                                selected = modeFor(a) == "wallet_index",
                                onClick = { setMode(a, "wallet_index") },
                                label = { Text("Wallet index") },
                            )
                            FilterChip(
                                selected = modeFor(a) == "sequential",
                                onClick = { setMode(a, "sequential") },
                                label = { Text("Sequential") },
                            )
                        }
                        HintText(
                            if (modeFor(a) == "wallet_index")
                                "Wallet #1 → proxy #1, #2 → #2, … setelah proxy habis kembali ke #1 (modulo). Stabil antar-restart."
                            else
                                "Berurutan dari awal list; setelah proxy terakhir kembali ke #1. Posisi di-persist (restart-safe).",
                        )
                        val live = coordinator.listFor(a).size
                        if (live == 0 && cfg.useProxy && enabledFor(a)) {
                            StatusBanner(
                                BannerKind.ERROR,
                                "Proxy ${a.label()} AKTIF tapi daftar kosong — request ${a.label()} akan GAGAL. " +
                                    "Tambahkan proxy lewat Proxy Manager atau matikan toggle ini.",
                            )
                        } else {
                            FlopBadge("$live proxy live", ok = live > 0)
                        }
                        OutlinedButton(onClick = {
                            context.startActivity(
                                Intent(context, ProxyEditorActivity::class.java)
                                    .putExtra(ProxyEditorActivity.EXTRA_ACTIVITY, a.name.lowercase()))
                        }) { Text("Buka Proxy Manager (${a.label()})") }
                    }
                }
            }
        }

        // ---------- Preview ----------
        item {
            SectionCard("Preview assignment — Faucet") {
                MonoText(previewText, maxLines = 12)
                HintText("Preview aktivitas lain: buka Proxy Manager → tab aktivitas → bagian bawah.")
            }
        }

        // ---------- Aksi cepat ----------
        item {
            SectionCard("Aksi cepat") {
                OutlinedButton(onClick = {
                    context.startActivity(Intent(context, ProxyEditorActivity::class.java))
                }) { Text("Buka Proxy Manager (semua tab)") }
                Spacer(Modifier.height(4.dp))
                HintText("Import/Export TXT+JSON ada di dalam Proxy Manager (per aktivitas + semua-aktivitas).")
            }
        }
    }
}

/** Bangun teks preview assignment untuk satu aktivitas (redaksi kredensial). */
internal fun buildPreviewFor(a: ProxyActivity, engine: com.flop.airdrop.engine.FlopEngine): String {
    val coordinator = engine.proxyCoordinator
    val cfg = kotlinx.coroutines.runBlocking { engine.settings.snapshot() }
    if (!coordinator.activityEnabled(cfg, a)) {
        return "Proxy ${a.label()} NONAKTIF — request ${a.label()} lewat koneksi langsung."
    }
    val specs = coordinator.listFor(a)
    if (specs.isEmpty()) {
        return "Proxy ${a.label()} AKTIF tapi list kosong — request akan GAGAL jujur (tidak direct diam-diam)."
    }
    val mode = coordinator.modeFor(cfg, a)
    val wallets = try { engine.store.loadWallets().sortedBy { it.id } } catch (e: Exception) { emptyList() }
    val sb = StringBuilder()
    sb.appendLine("Mode ${mode.label()} — ${specs.size} proxy, ${wallets.size} wallet:")
    if (wallets.isEmpty()) {
        sb.appendLine("  (belum ada wallet — assignment aktif begitu wallet ada)")
    } else {
        wallets.take(8).forEach { w ->
            val idx = wallets.indexOfFirst { it.id == w.id }
            val p = when (mode) {
                ProxyAssignMode.WALLET_INDEX ->
                    com.flop.airdrop.network.ProxyAssigner.forWalletIndex(specs, idx)
                ProxyAssignMode.SEQUENTIAL ->
                    com.flop.airdrop.network.ProxyAssigner.forCursor(specs, idx)
                else -> com.flop.airdrop.network.ProxyAssigner.forWalletIndex(specs, idx)
            }
            sb.appendLine("  #${w.id} ${w.address.take(10)}… → ${p ?: "GAGAL"}")
        }
        if (wallets.size > 8) sb.appendLine("  … +${wallets.size - 8} lainnya (urut index)")
    }
    sb.append("Kredensial proxy tidak ditampilkan (redaksi).")
    return sb.toString()
}
