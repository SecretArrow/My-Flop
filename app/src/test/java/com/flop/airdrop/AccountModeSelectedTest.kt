package com.flop.airdrop

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Unit test AccountMode v1.5 — mode "selected" (checkbox wallet):
 *  - select() memfilter wallet ter-cek user saja,
 *  - list kosong bila tidak ada yang ter-cek / wallet terpilih sudah hilang,
 *  - mode lama (automatic/manual) tidak berubah perilakunya,
 *  - default agentMinFlop turun ke 0.5 (spend minimum low-balance).
 */
class AccountModeSelectedTest {

    private val w1 = Wallet(id = 1, address = "5Sel1fakeAddressA", createdAt = Instant.now().toString())
    private val w2 = Wallet(id = 2, address = "5Sel2fakeAddressB", createdAt = Instant.now().toString())
    private val w3 = Wallet(id = 3, address = "5Sel3fakeAddressC", createdAt = Instant.now().toString())

    private fun store(wallets: List<Wallet>): JsonStore {
        val s = mockk<JsonStore>()
        coEvery { s.loadWallets() } returns wallets.toMutableList()
        return s
    }

    @Test
    fun `mode selected hanya memproses wallet ter-cek`() = runTest {
        val cfg = AppSettings.Snapshot(
            accountMode = AccountMode.SELECTED,
            selectedWalletAddresses = setOf(w2.address, w3.address),
        )
        val picked = AccountMode.select(cfg, store(listOf(w1, w2, w3)))
        assertEquals(listOf(w2.address, w3.address), picked.map { it.address })
        assertTrue(AccountMode.isSelected(cfg))
    }

    @Test
    fun `mode selected tanpa centang = daftar kosong (no-op aman)`() = runTest {
        val cfg = AppSettings.Snapshot(accountMode = AccountMode.SELECTED)
        val picked = AccountMode.select(cfg, store(listOf(w1, w2, w3)))
        assertTrue(picked.isEmpty())
    }

    @Test
    fun `mode selected mengabaikan wallet yang sudah dihapus`() = runTest {
        val cfg = AppSettings.Snapshot(
            accountMode = AccountMode.SELECTED,
            selectedWalletAddresses = setOf(w1.address, "5GoneDeletedAddressZ"),
        )
        val picked = AccountMode.select(cfg, store(listOf(w1, w2)))
        assertEquals(listOf(w1.address), picked.map { it.address })
    }

    @Test
    fun `mode automatic tetap semua wallet`() = runTest {
        val cfg = AppSettings.Snapshot(accountMode = AccountMode.AUTOMATIC)
        val picked = AccountMode.select(cfg, store(listOf(w1, w2, w3)))
        assertEquals(3, picked.size)
        assertFalse(AccountMode.isSelected(cfg))
    }

    @Test
    fun `mode manual tetap satu wallet aktif`() = runTest {
        val cfg = AppSettings.Snapshot(
            accountMode = AccountMode.MANUAL,
            activeWalletAddress = w3.address,
        )
        val picked = AccountMode.select(cfg, store(listOf(w1, w2, w3)))
        assertEquals(listOf(w3.address), picked.map { it.address })
    }

    @Test
    fun `label mode untuk chips UI`() {
        assertEquals("Semua Wallet", AccountMode.labelOf(AccountMode.AUTOMATIC))
        assertEquals("Satu Wallet", AccountMode.labelOf(AccountMode.MANUAL))
        assertEquals("Pilih Sendiri", AccountMode.labelOf(AccountMode.SELECTED))
    }

    @Test
    fun `default snapshot spend minimum 0_5 dan selected kosong`() {
        val d = AppSettings.Snapshot()
        assertEquals(0.5, d.agentMinFlop, 1e-9)
        assertEquals("automatic", d.accountMode)
        assertTrue(d.selectedWalletAddresses.isEmpty())
    }
}
