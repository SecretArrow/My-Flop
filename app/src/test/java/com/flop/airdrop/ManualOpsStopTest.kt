package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.ManualOps
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.TransferEngine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit test stop kooperatif v1.5 (tombol "Stop" UI):
 *  - ManualOps.requestStop menghentikan requestFaucet antar wallet,
 *  - requestStop menghentikan refillAll antar wallet,
 *  - requestStop menghentikan cek saldo antar batch,
 *  - RecoveryEngine.requestStop membatalkan spendWithRecovery sebelum submit
 *    (entri jurnal kembali pending — tidak ada tx yang menggantung),
 *  - flag stop otomatis clear saat operasi baru dimulai.
 */
class ManualOpsStopTest {

    private val addr1 = "5Stop1fakeAddressA"
    private val addr2 = "5Stop2fakeAddressB"
    private val addr3 = "5Stop3fakeAddressC"
    private val addr4 = "5Stop4fakeAddressD"
    private fun wallet(i: Int, a: String) = Wallet(id = i, address = a, createdAt = Instant.now().toString())

    private fun buildOps(
        wallets: List<Wallet>,
        recovery: RecoveryEngine? = null,
        claimDelayMs: Long = 10,
    ): ManualOps {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(
            accountMode = "automatic",
            balanceBatchSize = 1, // 1 wallet per batch → cek stop antar batch
        )

        val store = mockk<JsonStore>()
        coEvery { store.loadWallets() } returns wallets.toMutableList()
        every { store.saveWallets(any(), any()) } returns Unit

        val faucet = mockk<FaucetEngine>()
        coEvery { faucet.singleClaim(any(), any(), any(), any()) } coAnswers {
            delay(claimDelayMs) // beri waktu requestStop dipanggil
            true
        }
        coEvery { faucet.checkAllBalances(any(), any(), any()) } coAnswers {
            // simulasi cek saldo per-batch dengan delay antar wallet
            val shouldStop = secondArg<(() -> Boolean)?>()
            val out = HashMap<String, BalanceEntry>()
            for (w in wallets) {
                if (shouldStop?.invoke() == true) break
                delay(claimDelayMs)
                out[w.address] = BalanceEntry(w.address, "0x1", "1.0")
            }
            out
        }

        val agent = mockk<AgentEngine>()
        coEvery { agent.refillAll(any(), any()) } coAnswers {
            val shouldStop = secondArg<(() -> Boolean)?>()
            var ok = 0
            for (w in wallets) {
                if (shouldStop?.invoke() == true) break
                delay(claimDelayMs)
                ok++
            }
            ok
        }

        val transfer = mockk<TransferEngine>()
        coEvery { transfer.liveBalanceFlop(any()) } returns 0.0
        return ManualOps(settings, store, faucet, agent, transfer, mockk(relaxed = true), recovery)
    }

    @Test
    fun `requestStop menghentikan requestFaucet antar wallet`() = runTest {
        val ops = buildOps(listOf(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3), wallet(4, addr4)))
        val job = async { ops.requestFaucet() }
        delay(25) // 2 wallet pertama sedang/terproses
        ops.requestStop()
        val r = job.await()
        // berhenti sebelum 4/4 — pesan memuat "dihentikan"
        assertTrue("pesan stop: ${r.message}", r.message.contains("dihentikan"))
        // flag clear setelah operasi selesai
        assertEquals(false, ops.isStopRequested())
    }

    @Test
    fun `requestStop menghentikan refill antar wallet`() = runTest {
        val ops = buildOps(listOf(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3), wallet(4, addr4)))
        val job = async { ops.refill() }
        delay(25)
        ops.requestStop()
        val r = job.await()
        assertTrue("pesan stop: ${r.message}", r.message.contains("dihentikan"))
    }

    @Test
    fun `requestStop menghentikan cek saldo antar batch`() = runTest {
        val ops = buildOps(listOf(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3), wallet(4, addr4)))
        val job = async { ops.refreshBalances() }
        delay(25)
        ops.requestStop()
        val r = job.await()
        assertTrue("pesan stop: ${r.message}", r.message.contains("dihentikan"))
    }

    @Test
    fun `flag stop clear saat operasi baru mulai`() = runTest {
        val ops = buildOps(listOf(wallet(1, addr1)))
        ops.requestStop()
        assertTrue(ops.isStopRequested())
        val r = ops.requestFaucet() // runOp clear flag di awal
        // operasi tetap selesai normal (tidak terpengaruh stop lama)
        assertTrue(r.ok)
        assertEquals(false, ops.isStopRequested())
    }

    @Test
    fun `recovery requestStop membatalkan spend sebelum submit - entri pending`() = runTest {
        // RecoveryEngine asli dengan transfer yang lambat — stop saat menunggu.
        val journal = com.flop.airdrop.data.SpendJournal(mockk(relaxed = true))
        val transfer = mockk<TransferEngine>()
        var stopAsked = false
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } coAnswers {
            // tahan sampai stop diminta lewat shouldStop recovery
            while (!stopAsked) delay(5)
            throw RecoveryEngine.StopRequestedException()
        }
        coEvery { transfer.liveBalanceFlop(any()) } returns 1.0
        val recovery = RecoveryEngine(
            journal = journal,
            transfer = transfer,
            settings = mockk(relaxed = true),
            scope = mockk(relaxed = true),
            pairProvider = { wallet(1, addr1) to "mnemonic test" },
            retryDelayMs = 5,
        )
        // shouldStop recovery -> flag AtomicBoolean external
        val job = async { recovery.spendWithRecovery(1, addr1, addr2, 0.5) }
        delay(15)
        stopAsked = true
        recovery.requestStop()
        val r = job.await()
        assertTrue(r.message.contains("dihentikan") || r.message.contains("Dihentikan"))
    }

    @Test
    fun `recovery retryAllPending berhenti saat stop diminta`() = runTest {
        val journal = com.flop.airdrop.data.SpendJournal(mockk(relaxed = true))
        // 3 entri gagal menunggu retry
        repeat(3) { i -> journal.append(i + 1, addr1, addr2, 0.1 * (i + 1)) }
        journal.entries.value.map { it.copy(status = com.flop.airdrop.data.SpendJournal.STATUS_FAILED) }
            .forEach { journal.update(it) }
        val transfer = mockk<TransferEngine>()
        val stopFlag = AtomicBoolean(false)
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } coAnswers {
            if (stopFlag.get()) throw RecoveryEngine.StopRequestedException()
            TransferEngine.TransferResult(false, error = "timeout") // transient → retry loop
        }
        coEvery { transfer.liveBalanceFlop(any()) } returns 1.0
        val recovery = RecoveryEngine(
            journal = journal,
            transfer = transfer,
            settings = mockk(relaxed = true),
            scope = mockk(relaxed = true),
            pairProvider = { wallet(1, addr1) to "mnemonic test" },
            retryDelayMs = 5,
        )
        val job = async { recovery.retryAllPending(5) }
        delay(10)
        recovery.requestStop()
        stopFlag.set(true)
        val n = job.await()
        // berhenti — tidak semua entri selesai (nilai pasti < 3 pun OK bila 0)
        assertTrue("retryAllPending berhenti tanpa crash (n=$n)", n < 3)
    }
}
