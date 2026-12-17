package com.flop.airdrop.ui.screens.panes

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import com.flop.airdrop.engine.AirplaneState
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.service.AirplaneAccessibilityService
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatusBanner
import kotlinx.coroutines.launch

/**
 * DiagnosticsPane (v1.9) — pemeriksaan menyeluruh integrasi Mode Pesawat:
 *  1. Deklarasi service a11y di AndroidManifest (resolve via PackageManager).
 *  2. Service muncul di sistem (enabled setting + a11y tool flag).
 *  3. User sudah mengaktifkan (Settings.Secure) + instance live (terhubung).
 *  4. Root: grant nyata (su -c true), bukan hanya binary ada.
 *  5. State pesawat terbaca (Settings.Global).
 *  6. Lease network: jumlah operasi aktif + hold.
 *  7. Connectivity sekarang (online/offline + tervalidasi).
 *  8. Riwayat rotasi (5 terakhir) + tombol tes.
 * Semua baris menampilkan hasil NYATA dari sistem — tidak ada status palsu.
 */
@Composable
fun DiagnosticsPane(onExit: () -> Unit) {
    val context = LocalContext.current
    val engine = FlopApp.instance.engine
    val rotator = engine.airplane

    var refresh by remember { mutableStateOf(0) }
    val rotatorState by rotator.state.collectAsState()

    // Refresh berkala (2s) — status sistem berubah kapan pun.
    LaunchedEffect(Unit) {
        while (true) {
            refresh++
            kotlinx.coroutines.delay(2000)
        }
    }

    // ---- Pemeriksaan statis (manifest + settings sistem) ----
    val checks = remember(refresh) {
        val pm = context.packageManager
        val cn = ComponentName(context, AirplaneAccessibilityService::class.java)
        val declared = try {
            val info = pm.getServiceInfo(cn, PackageManager.GET_SERVICES)
            info != null
        } catch (e: Exception) {
            false
        }
        val enabledSetting = AirplaneAccessibilityService.isEnabled(context)
        val live = AirplaneAccessibilityService.instance != null
        val state = try {
            com.flop.airdrop.engine.RootShellTransport.readGlobalAirplane(context)
        } catch (e: Exception) {
            AirplaneState.UNKNOWN
        }
        listOf(
            "Deklarasi manifest (service a11y)" to declared,
            "Diaktifkan user di Settings Android" to enabledSetting,
            "Instance service terhubung (live)" to live,
            "State pesawat terbaca (${state.name})" to (state != AirplaneState.UNKNOWN),
        )
    }

    PaneScaffold(
        header = "Diagnostik Mode Pesawat",
        subtitle = "Verifikasi nyata integrasi service, root, state & network",
        onExit = onExit,
    ) {
        item {
            StatusBanner(
                BannerKind.INFO,
                "Semua hasil dibaca langsung dari sistem Android (PackageManager, Settings.Secure/Global, ConnectivityManager). " +
                    "Baris merah = masalah yang harus diperbaiki user/perangkat — bukan status palsu.",
            )
        }

        item {
            SectionCard("1. Service Aksesibilitas") {
                checks.forEach { (label, ok) ->
                    RowCheck(label, ok)
                }
                Spacer(Modifier.height(6.dp))
                HintText(
                    "Bila baris 2 merah: buka Settings Android > Accessibility > (Downloaded apps) > " +
                        "\"My Flop (Mode Pesawat)\" > aktifkan. Bila tidak muncul di daftar: cek " +
                        "\"Restricted setting\" (Android 13+) — izinkan dari aplikasi tidak dikenal, " +
                        "lalu install ulang dari play/sideload resmi.",
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { rotator.openAccessibilitySettings() }) {
                    Text("Buka Settings > Accessibility")
                }
            }
        }

        item {
            SectionCard("2. Root") {
                // v1.19.2: varian Lite — section info (tidak ada probe `su`);
                // varian Full tetap menampilkan hasil probe grant nyata.
                if (com.flop.airdrop.BuildConfig.ROOT_VARIANT) {
                    HintText(
                        "Varian Lite tidak menyertakan fitur root/su — metode toggle Mode " +
                            "Pesawat: Accessibility atau Manual. (Varian Full tersedia terpisah " +
                            "bila perangkat di-root.)",
                    )
                } else {
                    val rootState = rotatorState.available[AirplaneMethodSafe()] ?: false
                    RowCheck("Root tersedia (grant su nyata)", rootState)
                    HintText(
                        "Probe menjalankan `su -c true` — exit 0 berarti grant root nyata, bukan sekadar binary su ada. " +
                            "Bila merah: perangkat tidak root ATAU daemon su menolak — gunakan Accessibility/Manual.",
                    )
                }
            }
        }

        item {
            SectionCard("3. State & Network") {
                RowCheck("State pesawat terbaca", rotatorState.airplaneNow != AirplaneState.UNKNOWN)
                MonoText("State sekarang: ${rotatorState.airplaneNow.name}")
                Spacer(Modifier.height(6.dp))
                val leaseSnap = engine.networkLease.snapshot()
                MonoText("Lease: aktif=${leaseSnap.activeTasks} hold=${leaseSnap.holdActive}")
                Spacer(Modifier.height(6.dp))
                val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager
                val online = try {
                    cm?.getNetworkCapabilities(cm.activeNetwork)
                        ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                } catch (e: Exception) { false }
                RowCheck("Network online & tervalidasi", online)
                HintText(
                    "Online = NET_CAPABILITY_INTERNET + VALIDATED. Rotasi menunggu network pulih " +
                        "setelah OFF sebelum melanjutkan tugas.",
                )
            }
        }

        item {
            SectionCard("4. Riwayat & Tes") {
                val last5 = rotatorState.rotations.takeLast(5).asReversed()
                if (last5.isEmpty()) {
                    HintText("Belum ada rotasi tercatat.")
                } else {
                    last5.forEach { r ->
                        MonoText(
                            "#${r.seq} ${if (r.ok) "OK" else "GAGAL"} ${r.methodUsed} — " +
                                "IP ${r.ipBefore ?: "?"}→${r.ipAfter ?: "?"}" +
                                (r.error?.let { " | $it" } ?: ""),
                            maxLines = 3,
                            color = if (r.ok) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                OutlinedButton(onClick = {
                    scope.launch {
                        val (onOut, offOut) = rotator.testToggle("diagnostik")
                        refresh++
                        LogHub.info("diagnostik tes: ON=${onOut.success} OFF=${offOut.success}")
                    }
                }) { Text("Tes ON/OFF sekarang") }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { refresh++ }) { Text("Refresh") }
            }
        }

        item {
            SectionCard("5. Detail transport") {
                rotator.describeAll().forEach { d ->
                    MonoText(d, maxLines = 4)
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun RowCheck(label: String, ok: Boolean) {
    Text(
        text = "${if (ok) "✓" else "✗"} $label",
        style = MaterialTheme.typography.bodySmall,
        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
    )
}

/** Helper kecil: ambil ROOT key tanpa dependensi urutan enum di pane. */
private fun AirplaneMethodSafe(): com.flop.airdrop.engine.AirplaneMethod =
    com.flop.airdrop.engine.AirplaneMethod.ROOT
