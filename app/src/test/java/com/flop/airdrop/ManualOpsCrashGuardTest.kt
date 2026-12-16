package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * REGRESI v1.14.2 (crash fix tombol manual): operasi ManualOps WAJIB tidak
 * melempar exception ke pemanggil (scope.launch UI di Main = app mati).
 * runOpGuarded mengubah kegagalan engine apa pun (faucet melempar RPC error,
 * store korup, dst.) menjadi OpResult gagal.
 *
 * Tiga skenario crash nyata yang dilaporkan user:
 *  1. faucet.singleClaim melempar (jaringan/decode/ProxyUnavailable).
 *  2. refreshBalances: checkAllBalances melempar (alamat SS58 korup).
 *  3. refill: agent.refillAll melempar.
 * Semua harus mengembalikan OpResult(ok=false) — TIDAK exception.
 */
class ManualOpsCrashGuardTest {

    private val addr = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"

    private fun buildOps(
        claimBehavior: suspend () -> Boolean = { true },
        balancesBehavior: suspend () -> Map<String, com.flop.airdrop.data.BalanceEntry> =
            { emptyMap() },
        refillAllBehavior: suspend () -> Int = { 1 },
    ): ManualOps {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(accountMode = "automatic")

        val store = mockk<JsonStore>()
        coEvery { store.loadWallets() } returns mutableListOf(
            Wallet(id = 1, address = addr, createdAt = Instant.now().toString())
        )
        every { store.saveWallets(any(), any()) } returns Unit

        val faucet = mockk<FaucetEngine>()
        coEvery { faucet.singleClaim(any(), any(), any(), any()) } coAnswers { claimBehavior() }

        val agent = mockk<AgentEngine>()
        coEvery { agent.refillAll(any(), any()) } coAnswers { refillAllBehavior() }

        val faucet2 = faucet
        coEvery { faucet2.checkAllBalances(any(), any(), any()) } coAnswers { balancesBehavior() }

        val transfer = mockk<TransferEngine>()
        coEvery { transfer.liveBalanceFlop(any()) } returns 0.0

        return ManualOps(settings, store, faucet2, agent, transfer, mockk(relaxed = true))
    }

    @Test
    fun `singleClaim melempar - requestFaucet jadi OpResult gagal bukan crash`() = runTest {
        val ops = buildOps(claimBehavior = { throw IllegalStateException("boom network") })
        val r = ops.requestFaucet()
        assertTrue("harus OpResult gagal, bukan exception", !r.ok)
        assertTrue("message memuat penyebab: ${r.message}", r.message.contains("boom network"))
        assertTrue(ops.state.value.busyKind == null) // busy di-clear — UI tidak macet
    }

    @Test
    fun `checkAllBalances melempar - refreshBalances jadi OpResult gagal bukan crash`() = runTest {
        val ops = buildOps(
            balancesBehavior = { throw IllegalArgumentException("invalid ss58 checksum") }
        )
        val r = ops.refreshBalances()
        assertTrue("harus OpResult gagal, bukan exception", !r.ok)
        assertTrue(ops.state.value.busyKind == null)
    }

    @Test
    fun `refillAll melempar - refill semua wallet jadi OpResult gagal bukan crash`() = runTest {
        val ops = buildOps(refillAllBehavior = { throw RuntimeException("faucet unreachable") })
        val r = ops.refill()
        assertTrue("harus OpResult gagal, bukan exception", !r.ok)
        assertTrue(ops.state.value.busyKind == null)
    }

    @Test
    fun `recovery null dan store sehat - op sukses tetap normal (no regression)`() = runTest {
        val ops = buildOps()
        val r = ops.requestFaucet()
        assertTrue(r.ok)
        assertTrue(r.message.contains("1/1"))
    }
}
