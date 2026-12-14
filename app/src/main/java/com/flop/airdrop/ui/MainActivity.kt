package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.flop.airdrop.ui.screens.AgentScreen
import com.flop.airdrop.ui.screens.AiChatScreen
import com.flop.airdrop.ui.screens.DashboardScreen
import com.flop.airdrop.ui.screens.LogsScreen
import com.flop.airdrop.ui.screens.MinersScreen
import com.flop.airdrop.ui.screens.ParticipantsScreen
import com.flop.airdrop.ui.screens.SettingsScreen
import com.flop.airdrop.ui.screens.WalletsScreen
import com.flop.airdrop.ui.screens.WorkerScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum setContent (skill edge-to-edge): konten tidak menabrak
        // status bar atas & navigation bar bawah; ikon bar menyesuaikan tema.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            FlopTheme {
                FlopRoot()
            }
        }
        // v1.12 (android R1): POST_NOTIFICATIONS runtime permission (API 33+)
        // tidak pernah diminta di jalur normal — notifikasi progres worker
        // (fitur inti) diam-diam tidak muncul di Android 13+ bila user tidak
        // pernah membuka pane Permissions. ensurePermission no-op bila sudah
        // granted / SDK < 33, aman dipanggil tiap onCreate.
        com.flop.airdrop.service.Notifications.ensurePermission(this)
    }
}

// Item navigasi: route tujuan, label tampil, dan ikon.
private data class Tab(val route: String, val label: String, val icon: ImageVector)

// 4 tab utama yang selalu tampil langsung di bottom bar.
// v1.12: label dikonsistenkan ke bahasa Indonesia (dulu campur EN/ID —
// "Wallets/Worker/Settings" vs "Partisipan" di satu sheet).
private val mainTabs = listOf(
    Tab("dashboard", "Dasbor", Icons.Filled.Assessment),
    Tab("wallets", "Dompet", Icons.Filled.Wallet),
    Tab("worker", "Worker", Icons.Filled.PlayCircle),
    Tab("ai", "AI", Icons.Filled.AutoAwesome),
)

// Tab sisanya — tidak lagi memakan slot bar bawah, dibuka lewat sheet "More".
private val moreTabs = listOf(
    Tab("miners", "Penambang", Icons.Filled.Computer),
    Tab("agent", "Agen", Icons.Filled.ReceiptLong),
    Tab("participants", "Partisipan", Icons.Filled.Groups),
    Tab("settings", "Pengaturan", Icons.Filled.Settings),
    Tab("logs", "Log", Icons.Filled.Article),
)

@Composable
private fun FlopRoot() {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    // Visibilitas sheet "More"; rememberSaveable agar selamat config change/rotasi.
    var moreOpen by rememberSaveable { mutableStateOf(false) }

    // Buka pane Settings (v1.4): "recovery"/"gateway"/"permissions"/
    // "participants-settings"/… via SettingsItemActivity (activity standalone
    // dengan header + tombol kembali — tidak memakan slot NavHost).
    val context = androidx.compose.ui.platform.LocalContext.current
    val openPane: (String) -> Unit = { pane ->
        context.startActivity(
            android.content.Intent(context, com.flop.airdrop.ui.SettingsItemActivity::class.java)
                .putExtra(com.flop.airdrop.ui.SettingsItemActivity.EXTRA_PANE, pane)
        )
    }

    // Navigasi standar antar tab: pop ke start + simpan state agar switching lancar.
    val goTo: (String) -> Unit = { route ->
        nav.navigate(route) {
            popUpTo(nav.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                mainTabs.forEach { tab ->
                    NavigationBarItem(
                        selected = currentRoute == tab.route,
                        onClick = { if (currentRoute != tab.route) goTo(tab.route) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
                // Tab "More": tidak pindah route, hanya membuka bottom sheet.
                // Ter-highlight saat route aktif adalah salah satu item More.
                NavigationBarItem(
                    selected = moreTabs.any { it.route == currentRoute },
                    onClick = { moreOpen = true },
                    icon = { Icon(Icons.Filled.Apps, contentDescription = "Lainnya") },
                    label = { Text("Lainnya") },
                )
            }
        },
    ) { innerPadding ->
        // innerPadding berisi inset system bars + bottom bar (skill edge-to-edge).
        NavHost(
            navController = nav,
            startDestination = "dashboard",
            modifier = Modifier.padding(innerPadding),
        ) {
            composable("dashboard") { DashboardScreen(onOpenPane = openPane) }
            composable("wallets") { WalletsScreen() }
            composable("worker") { WorkerScreen() }
            composable("miners") { MinersScreen() }
            composable("ai") { AiChatScreen() }
            composable("agent") { AgentScreen() }
            composable("participants") { ParticipantsScreen(onOpenPane = openPane) }
            composable("settings") { SettingsScreen(onOpenPane = openPane) }
            composable("logs") { LogsScreen() }
        }
    }

    // Sheet "More": bisa di-dismiss via klik scrim, drag ke bawah, atau tombol Tutup.
    if (moreOpen) {
        MoreSheet(
            onSelect = { tab ->
                moreOpen = false // tutup sheet dulu, baru navigasi ke route tujuan.
                goTo(tab.route)
            },
            onDismiss = { moreOpen = false },
        )
    }
}

// Bottom sheet "More" — grid 3 kolom berisi tab-tab sisanya.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MoreSheet(
    onSelect: (Tab) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        // Baris judul + tombol Tutup (alternatif dismiss selain scrim & drag).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 8.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Lainnya", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("Tutup") }
        }
        // chunked(3) membagi daftar item menjadi baris-baris grid 3 kolom.
        moreTabs.chunked(3).forEach { rowItems ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                rowItems.forEach { item ->
                    MoreSheetItem(
                        tab = item,
                        // weight(1f) menjaga lebar tiap kolom tetap 1/3 baris.
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(item) },
                    )
                }
                // Spacer pengisi kolom kosong supaya kolom baris terakhir sejajar.
                repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        // Napas bawah sheet agar item terakhir tidak menempel tepi layar.
        Spacer(Modifier.height(20.dp))
    }
}

// Satu item grid "More": ikon bulat berlatar lembut + label di bawahnya.
@Composable
private fun MoreSheetItem(tab: Tab, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Latar lingkaran lembut agar ikon menonjol dan tampak "bulat".
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                tab.icon,
                contentDescription = tab.label,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(tab.label, style = MaterialTheme.typography.labelMedium)
    }
}
