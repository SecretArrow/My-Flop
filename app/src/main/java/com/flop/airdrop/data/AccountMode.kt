package com.flop.airdrop.data

/**
 * Mode multi-account (permintaan #2): konfigurasi GLOBAL yang membatasi
 * wallet mana yang boleh diproses seluruh fitur app — Faucet, Miner
 * Spending, Refill, cek saldo, starter sweep, dan background task lain.
 *
 * - AUTOMATIC (default): semua wallet diproses, perilaku lama tetap.
 * - MANUAL: hanya wallet yang dipilih pengguna di Home; tidak ada proses
 *   yang boleh berpindah wallet sendiri.
 *
 * Semua engine wajib mengambil daftar wallet lewat [select] (atau
 * [selectOne] untuk proses satu-wallet) — bukan langsung loadWallets().
 * Setting tersimpan di DataStore sehingga bertahan restart app.
 */
object AccountMode {

    const val AUTOMATIC = "automatic"
    const val MANUAL = "manual"

    /** True bila snapshot sedang dalam mode manual. */
    fun isManual(cfg: AppSettings.Snapshot): Boolean = cfg.accountMode == MANUAL

    /**
     * Daftar wallet yang boleh diproses sesuai mode:
     * automatic -> seluruh wallet; manual -> hanya wallet aktif (list
     * kosong bila wallet terpilih tidak ada lagi — proses jadi no-op aman).
     */
    suspend fun select(cfg: AppSettings.Snapshot, store: JsonStore): List<Wallet> {
        val all = store.loadWallets()
        if (!isManual(cfg)) return all
        val active = cfg.activeWalletAddress
        if (active.isEmpty()) return emptyList()
        return all.filter { it.address == active }
    }

    /** Pasangan wallet aktif untuk proses satu-wallet (manual mode); null bila tidak valid. */
    suspend fun selectOne(cfg: AppSettings.Snapshot, store: JsonStore): Wallet? =
        select(cfg, store).firstOrNull()
}
