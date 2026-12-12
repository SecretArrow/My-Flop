package com.flop.airdrop.data

/**
 * Mode multi-account: konfigurasi GLOBAL yang membatasi wallet mana yang
 * boleh diproses seluruh fitur app — Faucet, Miner Spending, Refill, cek
 * saldo, starter sweep, dan background task lain.
 *
 * - AUTOMATIC (default): semua wallet diproses, perilaku lama tetap.
 * - MANUAL: hanya wallet yang dipilih pengguna di Home; tidak ada proses
 *   yang boleh berpindah wallet sendiri.
 * - SELECTED (v1.5): hanya wallet yang di-cek pengguna di Dashboard —
 *   beberapa wallet sekaligus dari daftar (checkbox). Perintah user:
 *   "check box wallet yang ingin dia prosesnya dari list yang ada".
 *
 * Semua engine wajib mengambil daftar wallet lewat [select] (atau
 * [selectOne] untuk proses satu-wallet) — bukan langsung loadWallets().
 * Setting tersimpan di DataStore sehingga bertahan restart app.
 */
object AccountMode {

    const val AUTOMATIC = "automatic"
    const val MANUAL = "manual"
    /** v1.5: hanya wallet ter-cek user (selectedWalletAddresses). */
    const val SELECTED = "selected"

    /** Label tampilan untuk UI (chips mode di Dashboard). */
    fun labelOf(mode: String): String = when (mode) {
        AUTOMATIC -> "Semua Wallet"
        MANUAL -> "Satu Wallet"
        SELECTED -> "Pilih Sendiri"
        else -> mode
    }

    /** True bila snapshot sedang dalam mode manual (satu wallet aktif). */
    fun isManual(cfg: AppSettings.Snapshot): Boolean = cfg.accountMode == MANUAL

    /** True bila snapshot sedang dalam mode selected (checkbox list). */
    fun isSelected(cfg: AppSettings.Snapshot): Boolean = cfg.accountMode == SELECTED

    /**
     * Daftar wallet yang boleh diproses sesuai mode:
     * automatic -> seluruh wallet; manual -> hanya wallet aktif; selected ->
     * wallet yang alamatnya ter-cek user (list kosong bila tidak ada yang
     * ter-cek / wallet terpilih sudah tidak ada — proses jadi no-op aman).
     */
    suspend fun select(cfg: AppSettings.Snapshot, store: JsonStore): List<Wallet> {
        val all = store.loadWallets()
        return when (cfg.accountMode) {
            MANUAL -> {
                val active = cfg.activeWalletAddress
                if (active.isEmpty()) emptyList()
                else all.filter { it.address == active }
            }
            SELECTED -> {
                if (cfg.selectedWalletAddresses.isEmpty()) emptyList()
                else all.filter { it.address in cfg.selectedWalletAddresses }
            }
            else -> all
        }
    }

    /** Pasangan wallet aktif untuk proses satu-wallet (manual mode); null bila tidak valid. */
    suspend fun selectOne(cfg: AppSettings.Snapshot, store: JsonStore): Wallet? =
        select(cfg, store).firstOrNull()
}
