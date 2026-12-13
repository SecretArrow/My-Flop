package com.flop.airdrop.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.flop.airdrop.ui.screens.WalletDetailScreen

/**
 * WalletDetailActivity (v1.6.0) — activity detail SATU wallet: statistik
 * lengkap (saldo & voucher, partisipasi, faucet, riwayat belanja/recovery,
 * identitas) + tombol aksi khusus wallet ini (request faucet, refill,
 * belanja FLOP inline, cek saldo/voucher live). Dibuka dari tab Wallets
 * lewat Intent dengan extra [EXTRA_ADDRESS] berisi address wallet;
 * pola onCreate sama dengan SettingsItemActivity (enableEdgeToEdge wajib
 * sebelum super.onCreate + setContent).
 */
class WalletDetailActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wajib sebelum super.onCreate + setContent (pola MainActivity) agar
        // konten tidak menabrak status bar atas & navigation bar bawah.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val addr = intent?.getStringExtra(EXTRA_ADDRESS)
        if (addr.isNullOrBlank()) {
            // Kontrak pemanggil: extra wajib ada — tanpa itu tidak ada yang
            // bisa ditampilkan, tutup activity saja.
            finish()
            return
        }
        setContent {
            FlopTheme {
                WalletDetailScreen(address = addr, onBack = { finish() })
            }
        }
    }

    companion object {
        /** Extra Intent: address wallet yang detailnya dibuka. */
        const val EXTRA_ADDRESS = "address"
    }
}
