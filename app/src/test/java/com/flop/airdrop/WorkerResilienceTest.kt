package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.RunState
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Unit test RESILIENSI WORKER v1.5.1 (permintaan user: "worker sering error
 * berhenti sendiri tanpa di pause; buat agar run terus jika di start
 * mengerjakan dompet terpilih").
 *
 * FaucetEngine ASLI dijalankan dengan FaucetClient/FlopNetwork/JsonStore/
 * WalletManager mock — membuktikan perilaku runLoop yang baru:
 *  1. claim error exception -> worker TIDAK mati; tetap RUNNING & retry.
 *  2. start tanpa wallet eligible (mode selected kosong) -> worker SIAGA
 *     (tetap RUNNING), bukan STOPPED diam-diam.
 *  3. saat siaga, user mencentang wallet -> worker langsung mengerjakan
 *     wallet terpilih itu tanpa restart.
 *  4. loop selesai semua wallet -> tetap hidup menunggu siklus berikutnya
 *     (claim-state tidak menghalangi siklus ulang).
 *  5. pause saat menunggu interval loop -> cepat efektif (waitWithControl
 *     responsive pause).
 *
 * Waktu dijalankan di TestScope virtual; delay 30s/300s di-advance manual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkerResilienceTest {

    private fun wallet(i: Int) =
        Wallet(id = i, address = "5Wk$i${"X".repeat(20)}", createdAt = Instant.now().toString())

    /** Harness: FaucetEngine asli + semua kolaborator mock. */
    private class Harness(
        scope: CoroutineScope,
        wallets: MutableList<Wallet>,
    ) {
        val settings = mockk<AppSettings>()
        val store = mockk<JsonStore>(relaxed = true)
        val network = mockk<FlopNetwork>()
        val faucetClient = mockk<FaucetClient>()
        val walletManager = mockk<WalletManager>()
        val ipGuard = mockk<IpGuard>(relaxed = true)

        var cfg: AppSettings.Snapshot
        var wall: MutableList<Wallet> = wallets

        init {
            cfg = AppSettings.Snapshot(
                accountMode = "selected",
                selectedWalletAddresses = wallets.map { it.address }.toSet(),
                batchSize = 10,
                concurrency = 2,
                requestDelaySec = 0.0,
                faucetMaxRounds = 1,
                maxRetryAttempts = 1,
                autoRetryUntilSuccess = false,
                loop = true,
                loopIntervalSec = 300,
                faucetCacheSec = 0,
                ipGuardEnabled = false,
            )
            coEvery { settings.snapshot() } answers { cfg }

            every { store.loadWallets() } answers { wall }
            every { store.loadRunState() } answers { RunState() }
            every { store.saveRunState(any()) } returns Unit
            every { store.loadClaimStates() } answers { mutableMapOf<String, WalletClaimState>() }
            every { store.saveClaimStates(any()) } returns Unit
            every { store.saveWallets(any(), any()) } returns Unit
            every { store.loadProxyLines() } returns emptyList()

            // genesis chain: null OK (engine fallback ke cfg.genesisHash)
            coEvery { network.faucetChain(any(), any(), any()) } returns null

            // IP-Guard off via cfg — tapi engine tetap memanggil acquire bila
            // objek non-null; stub guard selalu allow.
            coEvery { ipGuard.acquire(any(), any()) } returns true
            coEvery { ipGuard.release(any(), any()) } returns Unit
            every { ipGuard.state } returns MutableStateFlow(IpGuard.GuardState())

            // sign selalu sukses (hasil dummy)
            every { faucetClient.signClaimPayload(any(), any(), any(), any()) } returns "0xsig"
            every { faucetClient.canonicalNonce(any()) } answers { "1" }

            // pair wallet untuk signing (mock — isi tidak dipakai FaucetClient mock)
            every { walletManager.pairOf(any()) } returns mockk(relaxed = true)
        }

        val engine = FaucetEngine(
            app = mockk(relaxed = true),
            settings = settings,
            store = store,
            walletManager = walletManager,
            network = network,
            faucetClient = faucetClient,
            scope = scope,
            ipGuard = ipGuard,
        )

        /** Stub respons claim per pemanggilan: set sebelum run. */
        fun claimResponds(block: suspend () -> FaucetClient.ClaimResult) {
            coEvery { faucetClient.claim(any(), any(), any(), any(), any(), any()) } coAnswers { block() }
            // outcome mengikuti hasil claim (OK bila ok=true, NET bila gagal)
            every { faucetClient.classifyOutcome(any()) } answers {
                val r = firstArg<FaucetClient.ClaimResult>()
                when {
                    r.ok -> "OK"
                    r.httpCode <= 0 -> "NET"
                    else -> "FAIL"
                }
            }
        }
    }

    private fun okResult() = FaucetClient.ClaimResult(200, ok = true, txHash = "0xabc", body = "{}")
    private fun netResult() = FaucetClient.ClaimResult(-1, refusal = "retry_later", body = "")

    @Test
    fun `claim melempar exception - worker tetap RUNNING dan tidak mati`() = runTest {
        val h = Harness(backgroundScope, mutableListOf(wallet(1)))
        h.claimResponds { throw java.io.IOException("connection reset oleh server") }
        h.engine.start()
        runCurrent()
        // error di-handle runLoop: backoff 15s lalu retry — status tetap RUNNING
        assertTrue("worker mati padahal harus auto-recover: ${h.engine.status.value}",
            h.engine.status.value == FaucetEngine.Status.RUNNING)
        advanceTimeBy(120_000) // beberapa ronde backoff (15s,30s,60s…) — masih hidup
        assertTrue(h.engine.status.value == FaucetEngine.Status.RUNNING)
        h.engine.stop()
        advanceTimeBy(1_000)
        assertEquals(FaucetEngine.Status.STOPPED, h.engine.status.value)
    }

    @Test
    fun `start tanpa wallet eligible - worker siaga tidak mati diam-diam`() = runTest {
        val h = Harness(backgroundScope, mutableListOf())
        // selected kosong -> tidak ada wallet eligible
        h.cfg = h.cfg.copy(selectedWalletAddresses = emptySet())
        h.claimResponds { okResult() }
        h.engine.start()
        runCurrent()
        // v1.5.1: start TIDAK lagi langsung STOPPED; worker siaga & RUNNING
        assertTrue("harus RUNNING saat siaga: ${h.engine.status.value}",
            h.engine.status.value == FaucetEngine.Status.RUNNING)
        advanceTimeBy(65_000) // 2 ronde cek ulang 30s — tetap hidup
        assertTrue(h.engine.status.value == FaucetEngine.Status.RUNNING)
        h.engine.stop()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(FaucetEngine.Status.STOPPED, h.engine.status.value)
    }

    @Test
    fun `siaga lalu user mencentang wallet - langsung dikerjakan tanpa restart`() = runTest {
        val w1 = wallet(1); val w2 = wallet(2)
        val h = Harness(backgroundScope, mutableListOf(w1, w2))
        h.cfg = h.cfg.copy(selectedWalletAddresses = emptySet())
        var claimed = 0
        h.claimResponds {
            claimed++
            okResult()
        }
        h.engine.start()
        runCurrent()
        assertEquals(0, claimed) // siaga, belum ada yang dikerjakan

        // user mencentang w2 saja
        h.cfg = h.cfg.copy(selectedWalletAddresses = setOf(w2.address))
        advanceTimeBy(31_000) // lewat satu ronde cek ulang 30s
        runCurrent()
        assertEquals("wallet terpilih dikerjakan", 1, claimed)
        h.engine.stop()
        advanceTimeBy(1_000)
    }

    @Test
    fun `semua wallet selesai - worker tetap hidup untuk siklus berikutnya`() = runTest {
        val w1 = wallet(1); val w2 = wallet(2)
        val h = Harness(backgroundScope, mutableListOf(w1, w2))
        var claimed = 0
        h.claimResponds { claimed++; okResult() }
        h.engine.start()
        runCurrent()
        assertEquals(2, claimed) // siklus 1 selesai
        // worker hidup menunggu interval; setelah 300s mengerjakan ulang
        advanceTimeBy(301_000)
        runCurrent()
        assertEquals("siklus 2 mengerjakan ulang daftar terpilih", 4, claimed)
        h.engine.stop()
        advanceTimeBy(1_000)
    }

    @Test
    fun `pause saat menunggu interval loop - cepat efektif lalu resume lanjut`() = runTest {
        val w1 = wallet(1)
        val h = Harness(backgroundScope, mutableListOf(w1))
        var claimed = 0
        h.claimResponds { claimed++; okResult() }
        h.engine.start()
        runCurrent()
        assertEquals(1, claimed) // siklus 1 selesai; menunggu interval 300s

        h.engine.pause()
        advanceTimeBy(1_000)
        runCurrent()
        // v1.5.1: keluar dari wait interval cepat (responsive pause) → PAUSED
        assertEquals("pause harus efektif dalam <1s virtual", FaucetEngine.Status.PAUSED, h.engine.status.value)

        h.engine.resume()
        runCurrent()
        // v1.5.1 fix: resume() dari PAUSED memulai start() (lanjut checkpoint)
        assertTrue("resume harus menghidupkan worker: ${h.engine.status.value}",
            h.engine.status.value == FaucetEngine.Status.RUNNING)
        h.engine.stop()
        advanceTimeBy(1_000)
        assertEquals(FaucetEngine.Status.STOPPED, h.engine.status.value)
    }
}
