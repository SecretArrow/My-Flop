package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.flop.airdrop.ui.screens.AgentScreen
import com.flop.airdrop.ui.screens.AiChatScreen
import com.flop.airdrop.ui.screens.DashboardScreen
import com.flop.airdrop.ui.screens.LogsScreen
import com.flop.airdrop.ui.screens.MinersScreen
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
    }
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("dashboard", "Dashboard", Icons.Filled.Assessment),
    Tab("wallets", "Wallets", Icons.Filled.Wallet),
    Tab("worker", "Worker", Icons.Filled.PlayCircle),
    Tab("miners", "Miners", Icons.Filled.Computer),
    Tab("ai", "AI", Icons.Filled.AutoAwesome),
    Tab("agent", "Agent", Icons.Filled.ReceiptLong),
    Tab("settings", "Settings", Icons.Filled.Settings),
    Tab("logs", "Logs", Icons.Filled.ReceiptLong),
)

@Composable
private fun FlopRoot() {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = currentRoute == tab.route,
                        onClick = {
                            if (currentRoute != tab.route) {
                                nav.navigate(tab.route) {
                                    popUpTo(nav.graph.startDestinationId) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        // innerPadding berisi inset system bars + bottom bar (skill edge-to-edge).
        NavHost(
            navController = nav,
            startDestination = "dashboard",
            modifier = Modifier.padding(innerPadding),
        ) {
            composable("dashboard") { DashboardScreen() }
            composable("wallets") { WalletsScreen() }
            composable("worker") { WorkerScreen() }
            composable("miners") { MinersScreen() }
            composable("ai") { AiChatScreen() }
            composable("agent") { AgentScreen() }
            composable("settings") { SettingsScreen() }
            composable("logs") { LogsScreen() }
        }
    }
}
