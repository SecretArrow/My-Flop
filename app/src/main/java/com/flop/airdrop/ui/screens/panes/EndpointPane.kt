package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.FlopApp
import com.flop.airdrop.network.FlopChainProfiles
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton

/**
 * EndpointPane (v1.4) — migrasi section "Endpoint" SettingsScreen v1.3.0:
 * RPC URL kini bisa diedit (set flag rpcUrlUserSet — kunci baru v1.4 agar
 * auto-normalisasi tidak menimpa), faucet URL read-only info, timeout, dan
 * genesis hash.
 *
 * v1.7.1: tombol "Tes koneksi" per endpoint — RPC dites POST
 * chain_getBlockHash (padanan health-check AutoGatewayEngine) + faucet
 * dites GET /chain; latensi & hasil ditampilkan inline.
 *
 * v1.8.0: preset jaringan resmi dari @flop-labs/sdk (FlopChainProfiles) —
 * chips Devnet/Testnet/Local/Mainnet mengisi RPC+faucet sekali klik; default
 * RPC/faucet kini bersumber dari profil SDK testnet; genesis tampil penuh
 * saat density Detail, ringkas di mode lain.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EndpointPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return
    val density = LocalUiDensity.current
    val scope = rememberCoroutineScope()
    val engine = FlopApp.instance.engine
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }
    var busyTest by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    /** Health-check ringan RPC: POST chain_getBlockHash (pola AutoGateway). */
    suspend fun tesRpc(url: String): Pair<Boolean, Long> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val res = try {
            engine.network.httpJson(
                url, "POST",
                """{"jsonrpc":"2.0","id":1,"method":"chain_getBlockHash","params":["0"]}""",
                mapOf("Content-Type" to "application/json"),
                timeoutSec = 10,
            )
        } catch (_: Exception) {
            null
        }
        val lat = System.currentTimeMillis() - t0
        (res != null && res.code == 200 && res.body.contains("\"result\"")) to lat
    }

    /** Health-check ringan faucet: GET /chain (endpoint metadata publik). */
    suspend fun tesFaucet(url: String): Pair<Boolean, Long> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val res = try {
            engine.network.httpJson("${url.trimEnd('/')}/chain", "GET", timeoutSec = 10)
        } catch (_: Exception) {
            null
        }
        val lat = System.currentTimeMillis() - t0
        (res != null && res.code == 200) to lat
    }

    fun jalankanTes(rpc: Boolean) {
        if (busyTest) return
        busyTest = true
        testResult = null
        scope.launch {
            try {
                val hasil = if (rpc) tesRpc(cfg.rpcUrl.trim()) else tesFaucet(cfg.faucetUrl)
                val label = if (rpc) "RPC ${cfg.rpcUrl.trim()}" else "faucet ${cfg.faucetUrl.trim()}"
                testResult = if (hasil.first) {
                    "SEHAT — $label merespons (${hasil.second} ms)"
                } else {
                    "GAGAL — $label tidak merespons (cek URL/jaringan; ${hasil.second} ms)"
                }
                banner = if (hasil.first) {
                    BannerKind.SUCCESS to "tes $label: sehat (${hasil.second} ms)"
                } else {
                    BannerKind.ERROR to "tes $label: gagal — periksa URL & koneksi internet"
                }
            } catch (e: Exception) {
                banner = BannerKind.ERROR to "tes gagal: ${e.message ?: e::class.java.simpleName}"
            } finally {
                busyTest = false
            }
        }
    }

    PaneScaffold(
        header = "Endpoint & Jaringan",
        subtitle = "RPC testnet FLOP, faucet, dan timeout request",
        onExit = onExit,
    ) {
        item {
            StatusBanner(BannerKind.INFO, "Perubahan tersimpan otomatis ke DataStore.")
        }

        item {
            SectionCard("RPC Endpoint") {
                // Preset jaringan resmi @flop-labs/sdk — satu klik isi RPC+faucet.
                HintText("Preset jaringan resmi (mirror @flop-labs/sdk ${FlopChainProfiles.PINNED_SDK_VERSION}):")
                FlowRow {
                    FlopChainProfiles.ALL.forEach { prof ->
                        val active = cfg.rpcUrl == prof.rpc
                        FilterChip(
                            selected = active,
                            enabled = prof.status == "live" || density.showRaw,
                            onClick = {
                                state.edit {
                                    setRpcUrl(prof.rpc)
                                    if (prof.faucet != null) setFaucetUrl(prof.faucet!!)
                                }
                                banner = BannerKind.SUCCESS to
                                    "Preset ${prof.network.name.lowercase()} diterapkan (RPC+faucet)."
                            },
                            label = { Text(prof.network.name.lowercase()) },
                        )
                    }
                }
                if (density.isCompact) {
                    // Minimalis: cukup field + tombol simpan; preset tetap tampil.
                }
                // Edit lokal (debounce alami via commit eksplisit saat kehilangan fokus);
                // setiap commit menandai URL "diedit user".
                var rpcText by remember(cfg.rpcUrl) { mutableStateOf(cfg.rpcUrl) }
                OutlinedTextField(
                    value = rpcText,
                    onValueChange = { rpcText = it },
                    label = { Text("RPC URL (mis. https://testnet.flop.network)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = {
                    val cleaned = rpcText.trim()
                    if (cleaned.isBlank()) {
                        banner = BannerKind.WARN to "URL kosong — RPC tidak diubah."
                    } else {
                        state.edit {
                            setRpcUrl(cleaned)
                            setRpcUrlUserSet(true)
                        }
                        banner = BannerKind.SUCCESS to "RPC disimpan & ditandai \"diedit user\"."
                    }
                }) { Text("Simpan RPC URL") }
                OutlinedButton(
                    onClick = { jalankanTes(rpc = true) },
                    enabled = !busyTest && cfg.rpcUrl.isNotBlank(),
                ) { Text(if (busyTest) "Menguji…" else "Tes koneksi RPC") }
                if (cfg.rpcUrlUserSet) {
                    HintText("URL ini ditandai \"diedit user\" — gateway otomatis tidak akan menimpanya.")
                } else if (!density.isCompact) {
                    HintText("Belum diedit user — URL mengikuti default/normalisasi app.")
                }
            }
        }

        item {
            SectionCard("Faucet") {
                HintText(
                    "Endpoint faucet dipakai FaucetClient untuk klaim starter/refill. " +
                        "URL-nya dikelola app; lihat log Worker untuk response terbaru.",
                )
                MonoText("faucet: ${cfg.faucetUrl}")
                OutlinedButton(
                    onClick = { jalankanTes(rpc = false) },
                    enabled = !busyTest && cfg.faucetUrl.isNotBlank(),
                ) { Text(if (busyTest) "Menguji…" else "Tes koneksi faucet") }
                MonoText("flopmesh: https://flopmesh.com")
                // Detail: genesis penuh 66-char; Standart/Minimalis: 18-char ringkas.
                MonoText(
                    if (density.showRaw) "genesis: ${cfg.genesisHash}"
                    else "genesis: ${cfg.genesisHash.take(18)}…",
                    maxLines = if (density.showRaw) 2 else 1,
                )
            }
        }

        item {
            SectionCard("Hasil Tes & Keandalan") {
                testResult?.let {
                    val sehat = it.startsWith("SEHAT")
                    FlopBadge(if (sehat) "SEHAT" else "GAGAL", ok = sehat)
                    Spacer(Modifier.height(6.dp))
                }
                // v1.12: requestTimeoutSec/requestDelaySec bertipe Double —
                // tampil "60s"/"0.3s", bukan "60.0s".
                MonoText("timeout request: ${cfg.requestTimeoutSec}s".replace(".0s", "s"), maxLines = 1)
                MonoText("delay antar request: ${cfg.requestDelaySec}s".replace(".0s", "s"), maxLines = 1)
                MonoText("retry backoff: ${cfg.retryBackoffSec}s (max ${cfg.maxRetryAttempts}x)", maxLines = 1)
                FlopBadge("FAUCET CACHE ${cfg.faucetCacheSec}S", ok = true)
                Spacer(
                    Modifier.height(6.dp)
                )
                HintText(
                    "Nilai-nilai ini diedit lewat pane Autorun/Worker sesuai fungsinya; " +
                        "di sini sebagai ringkasan status jaringan.",
                )
                banner?.let { StatusBanner(it.first, it.second) }
            }
        }
    }
}
