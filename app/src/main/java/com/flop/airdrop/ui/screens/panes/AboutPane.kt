package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.flop.airdrop.BuildConfig
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import androidx.compose.ui.Modifier

/**
 * AboutPane (v1.4) — versi app (BuildConfig.VERSION_NAME + versionCode),
 * identitas build, ringkasan README (apa yang app kerjakan), dan kredit.
 */
@Composable
fun AboutPane(onExit: () -> Unit) {
    PaneScaffold(
        header = "Tentang App",
        subtitle = "My Flop — alat otomatisasi airdrop FLOP testnet",
        onExit = onExit,
    ) {
        item {
            SectionCard("Versi & Build") {
                FlopBadge("v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})", ok = true)
                Spacer(Modifier.height(6.dp))
                // v1.19.2: badge varian — Lite (tanpa root/su) vs Full.
                if (BuildConfig.ROOT_VARIANT) {
                    FlopBadge("VARIAN LITE — tanpa fitur root/su", ok = true)
                    Spacer(Modifier.height(6.dp))
                }
                MonoText("applicationId: ${BuildConfig.APPLICATION_ID}", maxLines = 1)
                MonoText("minSdk 26 • targetSdk 35 • Kotlin + Jetpack Compose Material3", maxLines = 2)
                MonoText("AUTO_MINER_SPEND build flag: ${BuildConfig.AUTO_MINER_SPEND}", maxLines = 1)
            }
        }

        item {
            SectionCard("Apa itu My Flop (README ringkas)") {
                HintText(
                    "My Flop adalah alat otomatisasi airdrop FLOP testnet: kelola banyak wallet, " +
                        "klaim faucet, belanjakan FLOP ke offer miner, refill saldo, dan pantau " +
                        "kesiapan airdrop mainnet — dengan worker latar belakang, log real-time, " +
                        "AUTORUN (otomatisasi penuh), dan AI Assistant (OpenCode Serve / OpenRouter).",
                )
                Spacer(Modifier.height(4.dp))
                HintText(
                    "Multi-Account Mode membatasi cakupan proses (semua wallet atau satu wallet " +
                        "terpilih); IP-Guard menjaga 1 IP = 1 wallet; rotasi Mode Pesawat mengganti " +
                        "IP bila dibutuhkan. Transfer native memakai extrinsic " +
                        "balances.transfer_keep_alive terverifikasi byte-for-byte dengan polkadot-js.",
                )
            }
        }

        item {
            SectionCard("Catatan Testnet") {
                HintText(
                    "Endpoint: RPC https://testnet.flop.network, faucet https://faucet.flop.network, " +
                        "offer miner via flopmesh.com. Sesi state-channel hanya tersedia lewat " +
                        "@flop-labs/cli dari PC; tombol Belanja FLOP app memakai transfer native.",
                )
            }
        }

        item {
            SectionCard("Kredit") {
                HintText(
                    "Dibangun dengan Kotlin, Jetpack Compose Material3, DataStore, sr25519 (Sublab), " +
                        "BouncyCastle, kotlin-bip39, OkHttp, kotlinx-serialization, dan kotlinx-coroutines. " +
                        "Terima kasih kepada komunitas Polkadot/JS untuk referensi format extrinsic.",
                )
                Spacer(Modifier.height(4.dp))
                MonoText("Repo: https://github.com/SecretArrow/My-Flop", maxLines = 1)
            }
        }
    }
}
