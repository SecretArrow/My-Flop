package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.flop.airdrop.ui.screens.LogDetailScreen

/**
 * LogDetailActivity (v1.17.2) — activity detail SATU entry log: pesan lengkap
 * tanpa dipotong maxLines. Dibuka lewat Intent dengan extra [EXTRA_MESSAGE]
 * (pesan mentah), [EXTRA_TIME_TEXT] ("HH:mm:ss"), [EXTRA_TAG] (nama tag),
 * dan [EXTRA_LINE] (format baris utuh "[HH:mm:ss] [TAG] pesan" — dipakai
 * tombol Salin). Pola onCreate sama dengan WalletDetailActivity
 * (enableEdgeToEdge sebelum super.onCreate + setContent, Scaffold + innerPadding
 * sehingga konten tidak menabrak status bar / menu sistem Android).
 */
class LogDetailActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum super.onCreate + setContent (pola MainActivity) agar
        // konten tidak menabrak status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val message = intent?.getStringExtra(EXTRA_MESSAGE)
        if (message.isNullOrBlank()) {
            // Kontrak pemanggil: extra pesan wajib ada — tanpa itu tidak ada
            // yang bisa ditampilkan, tutup activity saja.
            finish()
            return
        }
        val timeText = intent?.getStringExtra(EXTRA_TIME_TEXT) ?: ""
        val tag = intent?.getStringExtra(EXTRA_TAG) ?: ""
        val line = intent?.getStringExtra(EXTRA_LINE) ?: ""
        setContent {
            FlopTheme {
                LogDetailScreen(
                    timeText = timeText,
                    tag = tag,
                    message = message,
                    line = line,
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_TIME_TEXT = "timeText"
        const val EXTRA_TAG = "tag"
        const val EXTRA_LINE = "line"
    }
}
