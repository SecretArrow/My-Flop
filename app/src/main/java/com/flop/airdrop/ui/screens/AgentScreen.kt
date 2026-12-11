package com.flop.airdrop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.LoadingRow
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Agent: rencana sesi (dry-run), jalankan sesi, starter spend, refill all. */
@Composable
fun AgentScreen() {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<List<AgentEngine.PlanItem>>(emptyList()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusBanner(banner?.first ?: BannerKind.INFO, banner?.second)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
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
                    }, enabled = !busy) { Text("Rencana sesi (dry-run)") }
                    Button(onClick = {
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
                    }, enabled = !busy) { Text("Jalankan sesi") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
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
                    }, enabled = !busy) { Text("Starter spend") }
                    OutlinedButton(onClick = {
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val ok = engine.agent.refillAll { d, t, addr, done -> }
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.SUCCESS to "Refill: $ok klaim sukses"
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    banner = BannerKind.ERROR to "Refill gagal: ${e.message}"
                                }
                            } finally {
                                withContext(Dispatchers.Main) { busy = false }
                            }
                        }
                    }, enabled = !busy) { Text("Refill semua wallet") }
                }
                if (busy) LoadingRow("Menjalankan operasi agent…")
            }
        }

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
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = when (item.status) {
                            "planned" -> MaterialTheme.colorScheme.primaryContainer
                            "low_balance" -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        }
                    ),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text("#${item.wallet.id}", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            MonoText(item.wallet.address, maxLines = 1, modifier = Modifier.weight(1f))
                        }
                        MonoText(
                            "status=${item.status} saldo=%.2f spend=%.2f offer=${item.offer?.miner ?: "-"} escrow=${item.offer?.minEscrow ?: "-"}".format(
                                item.balanceFlop, item.spendFlop
                            ),
                            maxLines = 2,
                        )
                    }
                }
            }
        }
    }
}
