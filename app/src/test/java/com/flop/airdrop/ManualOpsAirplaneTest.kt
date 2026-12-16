package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AirplaneModeRotator
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.ManualOps
import com.flop.airdrop.engine.TransferEngine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit test v1.17 — jalur tombol manual LAMA (DashboardScreen /
 * WalletDetailScreen → ManualOps.requestFaucet / refill) ikut mode pesawat:
 *  - airplaneEnabled + rotator → rotasi PROAKTIF per wallet SEBELUM
 *    singleClaim (mirror runSerial v1.16.1).
 *  - Rotasi gagal → wallet di-skip (singleClaim tidak dipanggil).
 *  - 2 rotasi gagal berturut-turut → loop dihentikan dengan pesan jelas.
 *  - airplane OFF / rotator null → perilaku lama (tanpa rotasi, test lama
 *    tetap hijau di ManualOpsTest tanpa perubahan fixture).
 *  - refill semua-wallet: jalur loop sendiri (bukan agent.refillAll) saat
 *    rotasi aktif — klaim tetap serial + jeda min interval.
 */
class ManualOpsAirplaneTest {

    private fun wallet(i: Int) =
        Wallet(id = i, address = "5Air${1000 + i}fakeAddressX", createdAt = Instant.now().toString())

    /** Fake rotator (pola ManualTaskOrchestratorTest.FakeRotator). */
    private class FakeRotator(var ok: Boolean = true, var error: String? = null) {
        val calls = AtomicInteger(0)
        val state = MutableStateFlow(AirplaneModeRotator.RotatorState())
        val reasons = mutableListOf<String>()
        fun asMock(): AirplaneModeRotator = mockk {
            coEvery { rotateOnce(any()) } coAnswers {
                calls.incrementAndGet()
                reasons.add(firstArg())
                AirplaneModeRotator.Rotation(
                    seq = calls.get(), reason = firstArg(), startedAtMs = 0,
                    finishedAtMs = 1, ipBefore = "1.1.1.1", ipAfter = "2.2.2.2",
                    ok = ok, methodUsed = "manual", error = if (ok) null else error,
                )
            }
            every { state } returns this@FakeRotator.state
        }
    }

    private fun buildOps(
        wallets: List<Wallet>,
        cfg: AppSettings.Snapshot,
        rotator: FakeRotator? = null,
        claimOk: (Wallet) -> Boolean = { true },
    ): Pair<ManualOps, Pair<AtomicInteger, FaucetEngine>> {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns cfg

        val store = mockk<JsonStore>()
        coEvery { store.loadWallets() } returns wallets.toMutableList()
        every { store.saveWallets(any(), any()) } returns Unit

        val claimCalls = AtomicInteger(0)
        val faucet = mockk<FaucetEngine>()
        coEvery { faucet.singleClaim(any(), any(), any(), any(), any()) } coAnswers {
            claimCalls.incrementAndGet()
            claimOk(firstArg())
        }

        val agent = mockk<AgentEngine>()
        coEvery { agent.refillAll(any(), any()) } returns 0

        val transfer = mockk<TransferEngine>()
        coEvery { transfer.liveBalanceFlop(any(), any()) } returns 0.0

        val ops = ManualOps(
            settings, store, faucet, agent, transfer, mockk(relaxed = true),
            airplane = rotator?.asMock(),
        )
        return ops to (claimCalls to faucet)
    }

    private fun cfg(airplane: Boolean, minInterval: Int = 0) = AppSettings.Snapshot(
        accountMode = "automatic",
        airplaneEnabled = airplane,
        agentFaucetMinIntervalSec = minInterval,
    )

    // ================= requestFaucet =================

    @Test
    fun `requestFaucet rotasi proaktif per wallet sebelum klaim`() = runTest {
        val rot = FakeRotator()
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2), wallet(3)), cfg(airplane = true), rot)
        val r = ops.requestFaucet()
        assertTrue("harus ok: ${r.message}", r.ok)
        // rotasi = jumlah wallet (termasuk pertama — mirror v1.16.1)
        assertEquals(3, rot.calls.get())
        assertEquals(3, counters.first.get())
        // label rotasi memuat id wallet
        assertTrue(rot.reasons.all { it.contains("faucet wallet#") })
    }

    @Test
    fun `requestFaucet tanpa rotator tidak berotasi (perilaku lama)`() = runTest {
        val (ops, counters) = buildOps(listOf(wallet(1), wallet(2)), cfg(airplane = true))
        val r = ops.requestFaucet()
        assertTrue(r.ok)
        assertEquals(2, counters.first.get())
    }

    @Test
    fun `requestFaucet airplane OFF tidak berotasi`() = runTest {
        val rot = FakeRotator()
        val (ops, counters) = buildOps(listOf(wallet(1), wallet(2)), cfg(airplane = false), rot)
        val r = ops.requestFaucet()
        assertTrue(r.ok)
        assertEquals(0, rot.calls.get())
        assertEquals(2, counters.first.get())
    }

    @Test
    fun `rotasi gagal - wallet di-skip klaim tidak dipanggil`() = runTest {
        val rot = FakeRotator(ok = false, error = "IP tidak berubah")
        // wallet #1 rotasi gagal → skip; #2 rotasi gagal → stop (2 berturut)
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2), wallet(3)), cfg(airplane = true), rot)
        val r = ops.requestFaucet()
        assertEquals(0, counters.first.get()) // tidak ada klaim sama sekali
        assertEquals(2, rot.calls.get())      // 2 rotasi gagal berturut → stop
        assertTrue("pesan harus menyebut penghentian: ${r.message}",
            r.message.contains("dihentikan"))
        assertTrue("pesan harus menyebut penyebab rotasi: ${r.message}",
            r.message.contains("rotasi IP gagal 2"))
    }

    @Test
    fun `rotasi gagal lalu sukses - wallet lanjut dihitung ulang`() = runTest {
        val rot = FakeRotator(ok = true)
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2)), cfg(airplane = true), rot,
            claimOk = { w -> w.id != 2 }) // wallet #2 klaim gagal (bukan rotasi)
        val r = ops.requestFaucet()
        assertEquals(2, rot.calls.get())
        assertEquals(2, counters.first.get())
        assertTrue(r.message.contains("1/2"))
    }

    // ================= refill (semua wallet) =================

    @Test
    fun `refill semua wallet rotasi per wallet klaim refill`() = runTest {
        val rot = FakeRotator()
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2)), cfg(airplane = true), rot)
        val r = ops.refill()
        assertTrue("harus ok: ${r.message}", r.ok)
        assertEquals(2, rot.calls.get())
        assertEquals(2, counters.first.get())
        assertTrue(rot.reasons.all { it.contains("refill wallet#") })
    }

    @Test
    fun `refill rotasi gagal 2x berturut berhenti dengan pesan jelas`() = runTest {
        val rot = FakeRotator(ok = false, error = "root tidak tersedia")
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2), wallet(3)), cfg(airplane = true), rot)
        val r = ops.refill()
        assertEquals(0, counters.first.get())
        assertEquals(2, rot.calls.get())
        assertTrue("pesan penghentian: ${r.message}", r.message.contains("dihentikan"))
        assertTrue("pesan penyebab: ${r.message}", r.message.contains("root tidak tersedia"))
    }

    @Test
    fun `refill airplane OFF tetap lewat agent refillAll lama`() = runTest {
        val rot = FakeRotator()
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns cfg(airplane = false)
        val store = mockk<JsonStore>()
        coEvery { store.loadWallets() } returns mutableListOf(wallet(1))
        every { store.saveWallets(any(), any()) } returns Unit
        val faucet = mockk<FaucetEngine>()
        val agent = mockk<AgentEngine>()
        coEvery { agent.refillAll(any(), any()) } returns 1
        val ops = ManualOps(
            settings, store, faucet, agent, mockk(), mockk(relaxed = true),
            airplane = rot.asMock())
        val r = ops.refill()
        assertTrue(r.ok)
        assertEquals(0, rot.calls.get())
        io.mockk.coVerify(exactly = 1) { agent.refillAll(any(), any()) }
    }

    @Test
    fun `refill satu address tidak berotasi (satu klaim satu IP)`() = runTest {
        val rot = FakeRotator()
        val ws = listOf(wallet(1))
        val (ops, _) = buildOps(ws, cfg(airplane = true), rot)
        val r = ops.refill(address = ws[0].address)
        assertTrue(r.ok)
        assertEquals(0, rot.calls.get())
    }

    // ================= requestStop tetap dihormati =================

    @Test
    fun `requestFaucet stop dihormati di antara rotasi wallet`() = runTest {
        val rot = FakeRotator()
        // opsRef di-deklarasi SEBELUM lambda supaya mock bisa meminta stop
        // (val ops tidak bisa self-reference di initializer-nya sendiri).
        var opsRef: ManualOps? = null
        val (ops, counters) = buildOps(
            listOf(wallet(1), wallet(2)), cfg(airplane = true), rot,
            claimOk = { opsRef?.requestStop(); false }) // stop setelah klaim pertama
        opsRef = ops
        val r = ops.requestFaucet()
        // klaim pertama gagal (return false) tapi stop flag terpasang → loop
        // berhenti sebelum wallet #2: rotasi kedua tidak terjadi.
        assertEquals(1, counters.first.get())
        assertEquals(1, rot.calls.get())
        assertTrue("pesan stop: ${r.message}", r.message.contains("dihentikan"))
    }
}
