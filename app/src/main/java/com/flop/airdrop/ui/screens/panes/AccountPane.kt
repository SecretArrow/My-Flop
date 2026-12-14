package com.flop.airdrop.ui.screens.panes

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.flop.airdrop.crypto.SecretCipher
import androidx.compose.runtime.LaunchedEffect

/**
 * AccountPane (v1.4) — Akun & Keamanan: status SecretCipher (enkripsi field
 * wallet), info backup/restore path, dan danger zone hapus data dengan
 * konfirmasi dua langkah. PIN app tidak ada di v1.3.0 (enkripsi memakai
 * keystorePassword per wallet), jadi bagian ganti PIN diganti "kata sandi
 * wallet" bila field tersedia — di sini ditampilkan status enkripsi saja.
 */
@Composable
fun AccountPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = com.flop.airdrop.FlopApp.instance.engine
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val state = rememberPaneState()
    val cfg = state.cfg

    // Statistik wallet untuk status keamanan (dibaca di IO).
    var encryptedCount by remember { mutableStateOf(0) }
    var plainCount by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffectIOOnce {
        val wallets = engine.store.loadWallets()
        encryptedCount = wallets.count { it.mnemonic != null && com.flop.airdrop.crypto.SecretCipher.isEncrypted(it.mnemonic) }
        plainCount = wallets.size - encryptedCount
        loaded = true
    }

    // Danger zone: konfirmasi dua langkah (tombol berubah jadi "Yakin hapus?").
    var confirmWipe by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<Pair<BannerKind, String>?>(null) }

    PaneScaffold(
        header = "Akun & Keamanan",
        subtitle = "Enkripsi wallet, backup, dan zona berbahaya",
        onExit = onExit,
    ) {
        item {
            SectionCard("Enkripsi Field Rahasia (SecretCipher)") {
                HintText(
                    "Mnemonic & DID private key disimpan terenkripsi AES-256-GCM di wallets.json " +
                        "(prefix enc:v2:). File hanya aman di perangkat ini — pindah device lewat export/import.",
                )
                if (!loaded) {
                    MonoText("memuat statistik wallet…")
                } else {
                    FlopBadge("TERENKRIPSI $encryptedCount/${encryptedCount + plainCount}", ok = true)
                    Spacer(Modifier.height(6.dp))
                    if (plainCount > 0) {
                        StatusBanner(
                            BannerKind.WARN,
                            "$plainCount wallet menyimpan mnemonic dalam bentuk terenkripsi v1/belum terenkripsi — export & import ulang untuk migrasi ke format terbaru.",
                        )
                    } else {
                        HintText("Semua field rahasia wallet tersimpan terenkripsi AES-256-GCM.")
                    }
                }
            }
        }

        item {
            SectionCard("Backup & Restore") {
                HintText(
                    "Export/import memakai Storage Access Framework (tanpa permission storage): " +
                        "tab Wallets > Export/Import. File publik juga ditulis ke Download/FLOP-Airdrop.",
                )
                MonoText("wallets.json: ${engine.store.walletsFile.absolutePath}")
                MonoText("backup otomatis: wallets_backup.json (toggle backupOnOverwrite)")
                MonoText("klaim/state: state.json • saldo: balances.json")
                banner?.let { StatusBanner(it.first, it.second) }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            val ok = engine.store.backupTimestamped(engine.store.walletsFile)
                            banner = if (ok != null) {
                                BannerKind.SUCCESS to "backup dibuat: ${ok.name}"
                            } else {
                                BannerKind.WARN to "backup dilewati (file wallets.json belum ada)"
                            }
                        }
                    }) { Text("Backup wallets sekarang") }
                }
            }
        }

        item {
            DangerCard(
                title = "Danger Zone — Hapus Data",
                warning = "Menghapus wallets.json, state klaim, saldo, dan backup. Wallet TIDAK bisa dikembalikan tanpa mnemonic. Pastikan sudah export!",
            ) {
                if (!confirmWipe) {
                    Button(
                        onClick = { confirmWipe = true },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                        ),
                    ) { Text("Hapus semua data wallet") }
                } else {
                    StatusBanner(
                        BannerKind.ERROR,
                        "Klik sekali lagi untuk menghapus SEMUA data wallet secara permanen.",
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                confirmWipe = false
                                scope.launch(Dispatchers.IO) {
                                    // v1.12: hentikan SEMUA penulis file dulu —
                                    // sebelumnya worker/autorun/service tetap hidup
                                    // dan menulis ulang file yang baru dihapus
                                    // (data "terhapus" muncul kembali).
                                    try {
                                        com.flop.airdrop.FlopApp.instance.autorun.stop()
                                    } catch (_: Exception) {
                                    }
                                    try {
                                        engine.faucet.stop()
                                    } catch (_: Exception) {
                                    }
                                    withContext(Dispatchers.Main) {
                                        try {
                                            com.flop.airdrop.service.FlopWorkerService.stop(context)
                                        } catch (_: Exception) {
                                        }
                                    }
                                    // v1.12: hapus SEMUA file data, bukan 4 —
                                    // tambah run_state, spend_journal, ip_guard,
                                    // agent_runs, agent_sessions.
                                    val files = listOf(
                                        engine.store.walletsFile,
                                        engine.store.walletsBackupFile,
                                        engine.store.stateFile,
                                        engine.store.balancesFile,
                                        engine.store.runStateFile,
                                        java.io.File(engine.store.dir, com.flop.airdrop.data.SpendJournal.FILE_NAME),
                                        java.io.File(engine.store.dir, "ip_guard.json"),
                                        engine.store.agentRunsFile,
                                        engine.store.agentSessionsFile,
                                    )
                                    var deleted = 0
                                    files.forEach { f -> if (f.exists() && f.delete()) deleted++ }
                                    withContext(Dispatchers.Main) {
                                        banner = BannerKind.SUCCESS to
                                            "$deleted file dihapus — data wallet bersih. Mulai ulang app disarankan."
                                    }
                                }
                            },
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                            ),
                        ) { Text("Yakin — hapus permanen") }
                        OutlinedButton(onClick = { confirmWipe = false }) { Text("Batal") }
                    }
                }
            }
        }
    }
}

/** LaunchedEffect singkat yang berjalan sekali di Dispatchers.IO. */
@Composable
private fun LaunchedEffectIOOnce(block: suspend () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
    }
}
