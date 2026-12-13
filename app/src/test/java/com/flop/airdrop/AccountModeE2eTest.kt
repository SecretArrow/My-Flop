package com.flop.airdrop

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2E AccountMode.select — aturan multi-account (automatic vs manual).
 *
 * AccountMode adalah object final di main source; satu-satunya titik uji
 * injeksi adalah JsonStore.loadWallets() (dimoq), sisanya logika nyata.
 * Signature nyata: suspend fun select(cfg: AppSettings.Snapshot, store: JsonStore): List<Wallet>.
 */
class AccountModeE2eTest {

    private val addr1 = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val addr2 = "5D34dL5prEUaGNQtPPZ3yN5Y6BnkfXunKXXz6fo7ZJbLwRRH"
    private val addr3 = "5EFb84yH9tpcFuiKUcsmdoF7xeeY3ajG1ZLQimxQoFt9HMKR"

    private fun wallet(id: Int, address: String): Wallet = Wallet(
        id = id,
        mnemonic = null,
        derivation = null,
        address = address,
        createdAt = "2026-12-11T00:00:00Z",
        userAgent = null,
        keystorePassword = "",
        did = null,
        didPublicKey = null,
        didAddress = null,
        didPrivateKey = null,
        didCreatedAt = null,
        faucetStatus = null,
        faucetTxHash = null,
        faucetHttp = null,
        faucetReason = null,
        faucetAttempts = null,
        faucetRequests = null,
        faucetLastAt = null,
    )

    private fun storeWith(vararg wallets: Wallet): JsonStore = mockk<JsonStore>().also {
        coEvery { it.loadWallets() } returns wallets.toMutableList()
    }

    @Test
    fun `mode automatic memproses semua wallet`() = runTest {
        val store = storeWith(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3))
        val cfg = AppSettings.Snapshot(accountMode = "automatic")
        val sel = AccountMode.select(cfg, store)
        assertEquals(listOf(addr1, addr2, addr3), sel.map { it.address })
    }

    @Test
    fun `mode manual hanya wallet aktif`() = runTest {
        val store = storeWith(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3))
        val cfg = AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = addr2)
        val sel = AccountMode.select(cfg, store)
        assertEquals(1, sel.size)
        assertEquals(addr2, sel.first().address)
        assertEquals(2, sel.first().id)
    }

    @Test
    fun `mode manual tanpa wallet aktif menghasilkan kosong`() = runTest {
        val store = storeWith(wallet(1, addr1), wallet(2, addr2))
        val cfg = AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = "")
        val sel = AccountMode.select(cfg, store)
        assertTrue("manual tanpa pilihan = no-op aman", sel.isEmpty())
    }

    @Test
    fun `mode manual wallet aktif tidak ada lagi menghasilkan kosong`() = runTest {
        val store = storeWith(wallet(1, addr1), wallet(2, addr2))
        val cfg = AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = addr3)
        val sel = AccountMode.select(cfg, store)
        assertTrue("wallet terpilih sudah dihapus = list kosong", sel.isEmpty())
    }

    @Test
    fun `isManual membaca accountMode snapshot`() {
        assertTrue(AccountMode.isManual(AppSettings.Snapshot(accountMode = "manual")))
        assertTrue(!AccountMode.isManual(AppSettings.Snapshot(accountMode = "automatic")))
    }

    @Test
    fun `selectOne mengembalikan wallet pertama hasil select`() = runTest {
        val store = storeWith(wallet(1, addr1), wallet(2, addr2))
        val cfg = AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = addr2)
        val one = AccountMode.selectOne(cfg, store)
        assertEquals(addr2, one?.address)
        // manual tanpa pilihan -> null (no-op aman untuk proses satu-wallet)
        val none = AccountMode.selectOne(
            AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = ""),
            store,
        )
        assertEquals(null, none)
    }
}
