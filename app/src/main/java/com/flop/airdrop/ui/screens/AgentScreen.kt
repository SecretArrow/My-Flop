package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Agent v1.4.0 — visual pass: FlopHeaderBar, aksi manual konsisten
 * (FlopListRow), rencana sesi per wallet pakai FlopListRow + FlopBadge.
 * SEMUA fungsi v1.3.0 dipertahankan: rencana sesi (dry-run), jalankan
 * sesi, starter spend, refill semua wallet.
 */
@Composable
fun AgentScreen() {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<List<AgentEngine.PlanItem>>(emptyList()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            FlopHeaderBar("Agen", "Rencana & sesi spend agent per wallet")
        }

        // ---------- Banner + aksi manual ----------
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
                SectionCard("Aksi Agent") {
                    FlopListRow(
                        leading = Icons.Filled.ReceiptLong,
                        title = "Rencana sesi (dry-run)",
                        subtitle = "Hitung spend per wallet tanpa mengeksekusi",
                        trailing = {
                            if (busy) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                        },
                        onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val p = engine.agent.buildPlan()
                                        plan = p
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to
                                                "Rencana: ${p.count { it.status == "planned" }} siap, " +
                                                    "${p.count { it.status == "low_balance" }} saldo rendah, " +
                                                    "${p.count { it.status == "no_offer" }} tanpa offer"
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.ERROR to "Rencana gagal: ${e.message}"
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) { busy = false }
                                    }
                                }
                            }
                        },
                    )
                    FlopListRow(
                        leading = Icons.Filled.PlayArrow,
                        title = "Jalankan sesi",
                        subtitle = "Eksekusi sesi spend untuk semua wallet yang direncanakan",
                        onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val p = engine.agent.buildPlan()
                                        var ok = 0
                                        for (item in p.filter { it.status == "planned" }) {
                                            val r = engine.agent.runSession(item)
                                            if (r.ok) ok++
                                        }
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to "Sesi selesai: $ok verified"
                                            plan = p
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.ERROR to "Sesi gagal: ${e.message}"
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) { busy = false }
                                    }
                                }
                            }
                        },
                    )
                    FlopListRow(
                        leading = Icons.Filled.ShoppingCart,
                        title = "Starter spend",
                        subtitle = "Spend awal semua wallet (starter sweep)",
                        onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val n = engine.agent.runStarterSweep { d, t, addr -> }
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to "Starter spend: $n wallet diproses"
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.ERROR to "Starter gagal: ${e.message}"
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) { busy = false }
                                    }
                                }
                            }
                        },
                    )
                    FlopListRow(
                        leading = Icons.Filled.Refresh,
                        title = "Refill semua wallet",
                        subtitle = "Klaim faucet untuk semua wallet yang saldo kurang",
                        onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        // v1.11: lewat orchestrator.refillTask —
                                        // masuk mutex manual + mode eksekusi
                                        // (proxy paralel / serial rotasi).
                                        val r = engine.orchestrator.refillTask()
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.SUCCESS to "Refill: ${r.okCount} klaim sukses"
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            banner = BannerKind.ERROR to "Refill gagal: ${e.message}"
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) { busy = false }
                                    }
                                }
                            }
                        },
                    )
                    if (busy) LoadingRow("Menjalankan operasi agent…")
                }
            }
        }

        // ---------- Rencana sesi ----------
        if (plan.isNotEmpty()) {
            item {
                SectionCard("Rencana Sesi (${plan.size} wallet)") {
                    Text(
                        "Spend per wallet: min(cap, saldo − reserve), minimal max(minFlop, minEscrow).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            items(plan, key = { it.wallet.id }) { item ->
                FlopListRow(
                    leading = Icons.Filled.AutoAwesome,
                    title = "#${item.wallet.id} ${item.wallet.address}",
                    // v1.12: bukan String.format pada string hasil interpolasi —
                    // ID miner (data eksternal flopmesh) yang mengandung '%'
                    // memicu UnknownFormatConversionException. Nilai numerik
                    // tetap diformat %.2f secara terpisah.
                    subtitle = "status=${item.status} saldo=" + "%.2f".format(item.balanceFlop) +
                        " spend=" + "%.2f".format(item.spendFlop) +
                        " offer=${item.offer?.miner ?: "-"} escrow=${item.offer?.minEscrow ?: "-"}",
                    trailing = {
                        FlopBadge(item.status, ok = item.status == "planned")
                    },
                )
            }
        }
    }
}
