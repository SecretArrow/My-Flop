package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.flop.airdrop.ui.screens.SettingsPaneScreen

/**
 * SettingsItemActivity (v1.4) — activity settings standalone per topik,
 * pola sama dengan ProxyEditorActivity: satu pane Settings ditampilkan
 * full-screen via [SettingsPaneScreen]. Dibuka lewat Intent dengan extra
 * [EXTRA_PANE] berisi konstanta PANE_* (id pane).
 */
class SettingsItemActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum super.onCreate + setContent (pola MainActivity) agar
        // konten tidak menabrak status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val pane = intent?.getStringExtra(EXTRA_PANE) ?: PANE_ABOUT
        setContent {
            FlopTheme {
                SettingsPaneScreen(pane = pane, onExit = { finish() })
            }
        }
    }

    companion object {
        /** Extra Intent: id pane yang akan dibuka. */
        const val EXTRA_PANE = "pane"

        const val PANE_PERMISSIONS = "permissions"
        const val PANE_ACCOUNT = "account"
        const val PANE_WALLETS = "wallets"
        const val PANE_AUTORUN = "autorun"
        const val PANE_WORKER = "worker"
        const val PANE_AGENT = "agent"
        const val PANE_AI = "ai"
        const val PANE_IPGUARD = "ipguard"
        const val PANE_AIRPLANE = "airplane"
        const val PANE_A11Y_GUIDE = "a11y-guide"
        const val PANE_DIAGNOSTICS = "diagnostics"
        const val PANE_PROXY = "proxy"
        const val PANE_NOTIFICATIONS = "notifications"
        const val PANE_ENDPOINT = "endpoint"
        const val PANE_RECOVERY = "recovery"
        const val PANE_ABOUT = "about"
        const val PANE_GATEWAY = "gateway"
        const val PANE_PARTICIPANTS = "participants-settings"
        const val PANE_DISPLAY = "display"
        const val PANE_SEND = "send"
    }
}
