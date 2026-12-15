package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.ManualOps
import com.flop.airdrop.engine.TransferEngine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Unit test ManualOps — facade tombol manual UI (requestFaucet / spendFlop /
 * refill / refreshBalances) dengan seluruh kolaborator mockk (pola
 * FakeEngineParts): store/faucet/agent/transfer di-mock, ManualOps asli
 * dijalankan. State (busyKind/last/history) diverifikasi setelah op.
 */
class ManualOpsTest {

    private val addr = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val dest = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"
    private val wallet = Wallet(id = 1, address = addr, createdAt = Instant.now().toString())

    private fun buildOps(
        wallets: List<Wallet> = listOf(wallet),
        claimOk: Boolean = true,
        balances: Map<String, String> = mapOf(addr to "1.5"),
        spendResult: TransferEngine.TransferResult? = null,
    ): ManualOps {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(accountMode = "automatic")

        val store = mockk<JsonStore>()
        coEvery { store.loadWallets() } returns wallets.toMutableList()
        every { store.saveWallets(any(), any()) } returns Unit

        val faucet = mockk<FaucetEngine>()
        coEvery { faucet.singleClaim(any(), any(), any(), any()) } returns claimOk
        coEvery { faucet.checkAllBalances(any(), any(), any()) } answers {
            balances.entries.associate { (k, v) -> k to BalanceEntry(k, null, v) }
        }

        val agent = mockk<AgentEngine>()
        coEvery { agent.refillAll(any(), any()) } returns 1

        val transfer = mockk<TransferEngine>()
        coEvery { transfer.liveBalanceFlop(any()) } returns 0.0
        if (spendResult != null) {
            coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendResult
        }
        return ManualOps(settings, store, faucet, agent, transfer, mockk(relaxed = true))
    }

    // ================= requestFaucet =================

    @Test
    fun `requestFaucet sukses 1 dari 1 wallet`() = runTest {
        val ops = buildOps()
        val r = ops.requestFaucet()
        assertTrue(r.ok)
        assertTrue("message memuat 1/1: ${r.message}", r.message.contains("1/1"))
        assertEquals("faucet", r.kind)

        // state: hasil terakhir terisi, busy kembali null
        assertNotNull(ops.state.value.last)
        assertNull(ops.state.value.busyKind)
        assertEquals(1, ops.state.value.history.size)
    }

    @Test
    fun `requestFaucet gagal bila singleClaim false`() = runTest {
        val ops = buildOps(claimOk = false)
        val r = ops.requestFaucet()
        assertTrue(!r.ok)
        assertTrue(ops.state.value.last != null && ops.state.value.last!!.ok == false)
    }

    @Test
    fun `requestFaucet tanpa wallet eligible`() = runTest {
        val ops = buildOps(wallets = emptyList())
        val r = ops.requestFaucet()
        assertTrue(!r.ok)
        assertTrue(
            "message: ${r.message}",
            r.message.contains("tidak ada wallet eligible"),
        )
        assertNull(ops.state.value.busyKind)
    }

    // ================= spendFlop =================

    @Test
    fun `spendFlop happy path transfer sukses`() = runTest {
        val ops = buildOps(
            spendResult = TransferEngine.TransferResult(
                ok = true, txHash = "0xtx", spentFlop = 1.0,
                balanceBefore = 2.0, balanceAfter = 1.0,
            ),
        )
        val r = ops.spendFlop(address = addr, destAddress = dest, amountFlop = 1.0)
        assertTrue("spendFlop harus ok: ${r.message}", r.ok)
        assertEquals("0xtx", r.txHash)
        assertTrue("message memuat Spend: ${r.message}", r.message.contains("Spend"))
        assertNull(ops.state.value.busyKind)
    }

    @Test
    fun `spendFlop gagal bila transfer gagal`() = runTest {
        val ops = buildOps(
            spendResult = TransferEngine.TransferResult(ok = false, error = "submit: 1010 bad"),
        )
        val r = ops.spendFlop(address = addr, destAddress = dest, amountFlop = 1.0)
        assertTrue(!r.ok)
        assertTrue("message memuat gagal: ${r.message}", r.message.contains("gagal"))
        assertNull(r.txHash)
    }

    @Test
    fun `spendFlop tanpa address dan saldo kosong ditolak`() = runTest {
        val ops = buildOps() // liveBalanceFlop default 0.0
        val r = ops.spendFlop(address = null, destAddress = dest, amountFlop = 1.0)
        assertTrue(!r.ok)
        assertTrue(r.message.contains("tidak ada wallet dengan saldo cukup"))
    }

    @Test
    fun `spendFlop address tidak dikenal ditolak`() = runTest {
        val ops = buildOps()
        val r = ops.spendFlop(address = "5GukanAda", destAddress = dest, amountFlop = 1.0)
        assertTrue(!r.ok)
        assertTrue(r.message.contains("wallet tidak ditemukan"))
    }

    // ================= refill =================

    @Test
    fun `refill satu address sukses`() = runTest {
        val ops = buildOps(claimOk = true)
        val r = ops.refill(address = addr)
        assertTrue(r.ok)
        assertTrue("message memuat Refill: ${r.message}", r.message.contains("Refill"))
        assertEquals("refill", r.kind)
        assertNull(ops.state.value.busyKind)
    }

    @Test
    fun `refill satu address gagal bila claim false`() = runTest {
        val ops = buildOps(claimOk = false)
        val r = ops.refill(address = addr)
        assertTrue(!r.ok)
    }

    // ================= refreshBalances =================

    @Test
    fun `refreshBalances menampilkan total saldo faucet`() = runTest {
        val ops = buildOps(balances = mapOf(addr to "1.5"))
        val r = ops.refreshBalances()
        assertTrue(r.ok)
        assertEquals("balances", r.kind)
        assertTrue("message memuat 1.5: ${r.message}", r.message.contains("1.5"))
        assertNull(ops.state.value.busyKind)
    }
}
