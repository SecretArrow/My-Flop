package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.SendEngine
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.engine.NetworkLease
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test SendEngine (v1.17) — orkestrator kirim massal:
 *  - ALL_TO_ONE: semua wallet → satu dest dengan amount benar.
 *  - maxSaldo: amount = saldoLive − fee − 0.001; saldo tipis → SKIP.
 *  - BATCH_20_TO_LIST: 45 wallet → chunk 20/20/5; chunk k → penerima
 *    recipients[k % recipients.size].
 *  - ONE_TO_MANY: wallet aktif → setiap penerima; maxSaldo dibagi rata.
 *  - Stop-flag mid-run → parsial (2/3 diproses, stopped=true).
 *  - Dest invalid → item error, batch LANJUT (tidak abort).
 * TransferEngine di-mock penuh (spend/liveBalanceFlop/estimateFeeFlop) —
 * keypair nyata tidak dibutuhkan; store/settings/network mockk relaxed.
 */
class SendEngineTest {

    private lateinit var settings: AppSettings
    private lateinit var network: FlopNetwork
    private lateinit var transfer: TransferEngine
    private lateinit var walletManager: WalletManager
    private lateinit var engine: SendEngine

    private val wallets = (1..3).map { i ->
        Wallet(id = i, address = "5Wallet$i-AAAAAAAAAAAAAAAAAAAAAAAAAAA", createdAt = "2026-12-01T00:00:00Z")
    }
    private val dest = "5DestAddrBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    private val dest2 = "5DestAddrCCCCCCCCCCCCCCCCCCCCCCCCCC"

    @Before
    fun setup() {
        settings = mockk<AppSettings>(relaxed = true)
        network = mockk<FlopNetwork>(relaxed = true)
        transfer = mockk<TransferEngine>(relaxed = true)
        walletManager = mockk<WalletManager>(relaxed = true)
        engine = SendEngine(settings, mockk(relaxed = true), network, transfer, walletManager, null, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
    }

    private fun spendOk() = TransferEngine.TransferResult(
        ok = true, txHash = "0xabc", spentFlop = 0.0,
        balanceBefore = 0.0, balanceAfter = 0.0, verified = true,
    )

    // ================= ALL_TO_ONE =================

    @Test
    fun `ALL_TO_ONE 3 wallet mengirim amount fixed ke dest`() = runTest {
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendOk()

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = dest,
                recipients = emptyList(),
                amountFlop = 0.5,
                maxSaldo = false,
            ),
            wallets,
        )

        assertEquals(3, s.okCount)
        assertNull(s.error)
        assertEquals(1.5, s.totalSentFlop, 1e-9)
        val dList = mutableListOf<String>()
        val aList = mutableListOf<Double>()
        coVerify(exactly = 3) {
            transfer.spend(any(), capture(dList), capture(aList), any(), any())
        }
        assertEquals(List(3) { dest }, dList)
        assertEquals(List(3) { 0.5 }, aList.map { it })
    }

    @Test
    fun `ALL_TO_ONE spec tanpa amount dan tanpa maxSaldo error`() = runTest {
        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = dest,
                amountFlop = null,
                maxSaldo = false,
            ),
            wallets,
        )
        assertNotNull(s.error)
        assertEquals(0, s.results.size)
        coVerify(exactly = 0) { transfer.spend(any(), any(), any(), any(), any()) }
    }

    // ================= maxSaldo =================

    @Test
    fun `maxSaldo amount = saldo - fee - reserve dan wallet tipis di-skip`() = runTest {
        // Fee estimasi live: 0.00002 FLOP. Saldo: w1=0.01, w2=0.0005 (tipis), w3=0.02.
        coEvery { transfer.estimateFeeFlop(any(), any(), any()) } returns 0.00002
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendOk()
        coEvery { transfer.liveBalanceFlop(wallets[0].address, any()) } returns 0.01
        coEvery { transfer.liveBalanceFlop(wallets[1].address, any()) } returns 0.0005
        coEvery { transfer.liveBalanceFlop(wallets[2].address, any()) } returns 0.02

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = dest,
                amountFlop = null,
                maxSaldo = true,
                feeAuto = true,
            ),
            wallets,
        )

        // w1: 0.01 − 0.00002 − 0.001 = 0.00898 ; w2: 0.0005 − … < 0 → skip ;
        // w3: 0.02 − 0.00002 − 0.001 = 0.01898.
        assertEquals(2, s.okCount)
        assertEquals(1, s.skipCount)
        assertEquals(0.00898 + 0.01898, s.totalSentFlop, 1e-9)
        assertTrue(s.results.first { it.skipped }.error!!.contains("dilewati"))
        assertEquals(0.00898, s.results.first { it.ok }.amountFlop!!, 1e-9)
        assertEquals(0.01898, s.results.last { it.ok }.amountFlop!!, 1e-9)
    }

    @Test
    fun `maxSaldo fallback fee bila estimasi live null`() = runTest {
        coEvery { transfer.estimateFeeFlop(any(), any(), any()) } returns null
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendOk()
        coEvery { transfer.liveBalanceFlop(any(), any()) } returns 0.01

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = dest,
                amountFlop = null,
                maxSaldo = true,
            ),
            listOf(wallets[0]),
        )
        // amount = 0.01 − 0.0001 (fallback) − 0.001 = 0.0089.
        assertEquals(0.0089, s.totalSentFlop, 1e-9)
        assertEquals(0.0001, s.feeEstimateFlop!!, 1e-12)
    }

    // ================= BATCH_20_TO_LIST =================

    @Test
    fun `BATCH_20 45 wallet chunk 20-20-5 dan mapping recipient modulo`() = runTest {
        val many = (1..45).map { i ->
            Wallet(id = i, address = "5W$i-$i-${"A".repeat(20)}", createdAt = "2026-12-01T00:00:00Z")
        }
        val calls = mutableListOf<Pair<Int, String>>()
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } answers {
            calls.add(firstArg<Wallet>().id to secondArg())
            spendOk()
        }

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.BATCH_20_TO_LIST,
                recipients = listOf(dest, dest2),
                amountFlop = 0.1,
                maxSaldo = false,
            ),
            many,
        )

        assertEquals(45, s.okCount)
        // chunk 0 (w1..w20) → dest ; chunk 1 (w21..w40) → dest2 ; chunk 2 (w41..w45) → dest.
        assertEquals(45, calls.size)
        assertTrue("chunk 0 semua ke dest", calls.take(20).all { it.second == dest })
        assertTrue("chunk 1 semua ke dest2", calls.subList(20, 40).all { it.second == dest2 })
        assertTrue("chunk 2 semua ke dest", calls.drop(40).all { it.second == dest })
    }

    // ================= ONE_TO_MANY =================

    @Test
    fun `ONE_TO_MANY wallet pertama kirim ke setiap penerima`() = runTest {
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendOk()

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ONE_TO_MANY,
                recipients = listOf(dest, dest2),
                amountFlop = 0.25,
                maxSaldo = false,
            ),
            wallets,
        )

        assertEquals(2, s.okCount)
        // MockK: slot tunggal + exactly=2 dilarang — pakai coVerify per dest
        // (jumlah panggilan 2, tiap dest 1x, wallet sumber = wallet pertama).
        coVerify(exactly = 2) { transfer.spend(any(), any(), eq(0.25), any(), any()) }
        coVerify(exactly = 1) { transfer.spend(any(), eq(dest), any(), any(), any()) }
        coVerify(exactly = 1) { transfer.spend(any(), eq(dest2), any(), any(), any()) }
        assertEquals(wallets[0].id, s.results.first().walletId)
    }

    @Test
    fun `ONE_TO_MANY maxSaldo dibagi rata setelah fee kali N dan reserve`() = runTest {
        coEvery { transfer.estimateFeeFlop(any(), any(), any()) } returns 0.00002
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } returns spendOk()
        coEvery { transfer.liveBalanceFlop(any(), any()) } returns 0.10

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ONE_TO_MANY,
                recipients = listOf(dest, dest2),
                amountFlop = null,
                maxSaldo = true,
            ),
            listOf(wallets[0]),
        )
        // per penerima = (0.10 − 0.00002*2 − 0.001) / 2 = 0.09896/2 = 0.04948.
        assertEquals(2, s.okCount)
        assertEquals(2 * 0.04948, s.totalSentFlop, 1e-9)
        val amounts = mutableListOf<Double>()
        coVerify(exactly = 2) { transfer.spend(any(), any(), capture(amounts), any(), any()) }
        assertEquals(2, amounts.size)
        assertTrue(amounts.all { kotlin.math.abs(it - 0.04948) < 1e-9 })
    }

    // ================= Stop & error per-item =================

    @Test
    fun `stop flag mid-run menghasilkan parsial`() = runTest {
        var calls = 0
        coEvery { transfer.spend(any(), any(), any(), any(), any()) } answers {
            calls++
            if (calls == 2) engine.requestStop() // stop setelah tx ke-2 selesai
            spendOk()
        }

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = dest,
                amountFlop = 0.5,
                maxSaldo = false,
            ),
            wallets,
        )
        // 2 diproses; wallet ke-3 tidak terkirim karena stop sebelum item 3.
        assertEquals(2, s.okCount)
        assertTrue(s.stopped)
        coVerify(exactly = 2) { transfer.spend(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `dest invalid jadi item error dan batch lanjut`() = runTest {
        val badDest = "bukan-alamat-ss58"
        coEvery { transfer.spend(any(), eq(badDest), any(), any(), any()) } returns
            TransferEngine.TransferResult(false, error = "alamat tujuan tidak valid (SS58)")
        coEvery { transfer.spend(any(), eq(dest), any(), any(), any()) } returns spendOk()

        val s = engine.runSend(
            SendEngine.SendSpec(
                mode = SendEngine.SendMode.ALL_TO_ONE,
                destAddress = badDest,
                amountFlop = 0.5,
                maxSaldo = false,
            ),
            wallets,
        )
        // Semua item memakai dest invalid → 3 gagal, tidak ada abort.
        assertEquals(3, s.failCount)
        assertEquals(0, s.okCount)
        assertNotNull(s.firstError)
    }
}
