package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton

/**
 * EndpointPane (v1.4) — migrasi section "Endpoint" SettingsScreen v1.3.0:
 * RPC URL kini bisa diedit (set flag rpcUrlUserSet — kunci baru v1.4 agar
 * auto-normalisasi tidak menimpa), faucet URL read-only info, timeout, dan
 * genesis hash.
 */
@Composable
fun EndpointPane(onExit: () -> Unit) {
    val state = rememberPaneState()
    val cfg = state.cfg ?: return
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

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
                androidx.compose.material3.OutlinedButton(onClick = {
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
                if (cfg.rpcUrlUserSet) {
                    HintText("URL ini ditandai \"diedit user\" — gateway otomatis tidak akan menimpanya.")
                } else {
                    HintText("Belum diedit user — URL mengikuti default/normalisasi app.")
                }
            }
        }

        item {
            SectionCard("Faucet (read-only)") {
                HintText(
                    "Endpoint faucet dipakai FaucetClient untuk klaim starter/refill. " +
                        "URL-nya dikelola app; lihat log Worker untuk response terbaru.",
                )
                MonoText("faucet: ${cfg.faucetUrl}")
                MonoText("flopmesh: https://flopmesh.com")
                MonoText("genesis: ${cfg.genesisHash.take(18)}…", maxLines = 1)
            }
        }

        item {
            SectionCard("Timeout & Keandalan") {
                MonoText("timeout request: ${cfg.requestTimeoutSec}s", maxLines = 1)
                MonoText("delay antar request: ${cfg.requestDelaySec}s", maxLines = 1)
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
