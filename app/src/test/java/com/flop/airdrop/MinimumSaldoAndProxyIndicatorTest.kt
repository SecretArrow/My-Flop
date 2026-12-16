package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyRouter
import com.flop.airdrop.network.ProxySpec
import com.flop.airdrop.network.RpcResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Unit test v1.17.3 — dua fitur baru:
 *
 *  1. SALDO MINIMUM WALLET (default 2 FLOP) — semua jalur spend wajib
 *     menghormati lantai ini: saldo tidak boleh turun di bawahnya.
 *     Dicover:
 *       - TransferEngine.planSpend (belanja manual): reserve kini
 *         minimumSaldoWallet + reserve fee lama per mode akun.
 *       - AgentEngine.computeSpend: need = max(minFlop, minEscrow) hanya
 *         boleh bila balance - minimumSaldoWallet - agentSpendReserve >= need.
 *       - AppSettings.Snapshot default 2.0 (kontrak UI "default 2 FLOP").
 *
 *  2. INDIKATOR PROXY HIDUP/MATI di dashboard — data berasal dari
 *     ProxyRouter.blockedSummary (blacklist TTL 5 menit). Test memverifikasi
 *     kontrak router: markFailed → blockedSummary bertambah (proxy MATI),
 *     hidup = total - dead, dan redaksi host:port tanpa kredensial.
 *
 * Pola fixture mengikuti SpendSemanticsTest (AgentEngine mock relaxed) dan
 * ProxyManagementTest (JsonStore mock dengan dir nyata).
 */
class MinimumSaldoAndProxyIndicatorTest {

    // ================= Fixture =================

    private val srcAddress = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val destAddress = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"

    private fun wallet(): Wallet = Wallet(
        id = 1, address = srcAddress, createdAt = "2026-12-11T00:00:00Z",
    )

    /** Snapshot dengan minimumSaldoWallet configurable (default 2.0). */
    private fun snap(
        minimumSaldo: Double = 2.0,
        mode: String = "manual",
        agentSpendReserve: Double = 0.1,
        agentMinFlop: Double = 0.5,
    ) = AppSettings.Snapshot(
        accountMode = mode,
        minimumSaldoWallet = minimumSaldo,
        agentSpendReserve = agentSpendReserve,
        agentMinFlop = agentMinFlop,
    )

    private fun settingsMock(s: AppSettings.Snapshot = snap()): AppSettings {
        val m = mockk<AppSettings>()
        coEvery { m.snapshot() } returns s
        return m
    }

    /** AgentEngine dengan seluruh kolaborator mock relaxed — computeSpend
     *  murni fungsi, kolaborator tak tersentuh (pola SpendSemanticsTest). */
    private fun agentEngine(): AgentEngine = AgentEngine(
        app = mockk(relaxed = true),
        settings = mockk(relaxed = true),
        store = mockk(relaxed = true),
        walletManager = mockk(relaxed = true),
        network = mockk(relaxed = true),
        faucetEngine = mockk(relaxed = true),
    )

    /** Mock FlopNetwork dengan saldo live (FLOP) tetap. */
    private fun networkMock(balanceFlop: Double): FlopNetwork {
        val n = mockk<FlopNetwork>()
        coEvery { n.freeBalance(any()) } returns RpcResult("0xdeadbeef", null)
        coEvery { n.decodeFreeBalance(any()) } returns "123"
        coEvery { n.formatUnits(any(), any()) } returns balanceFlop.toBigDecimal().toPlainString()
        return n
    }

    /** JsonStore mock dengan dir nyata (pola ProxyManagementTest) — cukup
     *  untuk ProxyRouter yang hanya butuh store.dir utk persist rotasi. */
    private fun newStore(dir: File): JsonStore = mockk<JsonStore>().also {
        every { it.dir } returns dir
    }

    private fun spec(host: String, port: Int = 8080, user: String? = null, pass: String? = null) =
        ProxySpec(
            raw = "http://$host:$port" + if (user != null) "@$user:$pass" else "",
            scheme = "http", host = host, port = port, username = user, password = pass,
        )

    // ================= 1. Saldo minimum wallet =================

    @Test
    fun `default minimumSaldoWallet adalah 2 FLOP`() {
        // Kontrak UI v1.17.3: "atur batas minimum saldo wallet (default 2 FLOP)".
        assertEquals(2.0, AppSettings.Snapshot().minimumSaldoWallet, 0.0)
    }

    @Test
    fun `planSpend menolak spend yang menyisakan saldo di bawah minimum`() = runTest {
        // Saldo 5 FLOP, minimum 2 FLOP, mode manual (reserve fee 0.001).
        // Spend 3.5 → sisa 1.5 < 2.0 → DITOLAK.
        val eng = TransferEngine(settingsMock(snap(minimumSaldo = 2.0)), mockk(relaxed = true), networkMock(5.0))
        val res = eng.planSpend(wallet(), destAddress, 3.5)
        assertTrue(res.isFailure)
        val msg = res.exceptionOrNull()!!.message!!
        assertTrue("pesan memuat 'saldo': $msg", msg.contains("saldo"))
        assertTrue("pesan memuat reserve: $msg", msg.contains("reserve"))
    }

    @Test
    fun `planSpend lolos bila sisa saldo tepat di minimum`() = runTest {
        // Saldo 5, minimum 2, spend 2.999 → sisa 2.001 >= 2.0 → lolos
        // (reserve fee manual 0.001 ikut dihitung: 5 - 2.999 = 2.001).
        val eng = TransferEngine(settingsMock(snap(minimumSaldo = 2.0)), mockk(relaxed = true), networkMock(5.0))
        val res = eng.planSpend(wallet(), destAddress, 2.999)
        assertTrue("harus sukses: ${res.exceptionOrNull()}", res.isSuccess)
    }

    @Test
    fun `planSpend minimum 0 membuat lantai nonaktif (perilaku lama)`() = runTest {
        // User boleh mematikan lantai dengan 0 — spend 4.9 dari 5 lolos
        // (hanya terkena reserve fee manual 0.001).
        val eng = TransferEngine(settingsMock(snap(minimumSaldo = 0.0)), mockk(relaxed = true), networkMock(5.0))
        assertTrue(eng.planSpend(wallet(), destAddress, 4.9).isSuccess)
    }

    @Test
    fun `computeSpend menghormati lantai minimum saldo`() {
        // Saldo 3.0, lantai 2.0, reserve agent 0.1 → anggaran efektif 0.9.
        // Offer murah (escrow 0.5, minFlop 0.5) masih terjangkau…
        val cfg = snap(minimumSaldo = 2.0, agentMinFlop = 0.5, agentSpendReserve = 0.1)
        val e = agentEngine()
        val ok = e.computeSpend(3.0, 0.5, cfg)
        assertNotNull("0.5 harus terjangkau dari 3.0 (budget 0.9)", ok)
        assertEquals(0.5, ok!!, 0.0)

        // …tapi escrow 1.0 (butuh 1.0) TIDAK terjangkau: 3.0 - 2.0 - 0.1 = 0.9 < 1.0.
        val reject = e.computeSpend(3.0, 1.0, cfg)
        assertTrue("1.0 tidak boleh terjangkau dari 3.0 dengan lantai 2.0", reject == null)
    }

    @Test
    fun `computeSpend tanpa lantai (0) memakai reserve agent saja`() {
        // Lantai 0: budget = 3.0 - 0 - 0.1 = 2.9 → escrow 1.0 terjangkau.
        val cfg = snap(minimumSaldo = 0.0, agentMinFlop = 0.5, agentSpendReserve = 0.1)
        val ok = agentEngine().computeSpend(3.0, 1.0, cfg)
        assertNotNull(ok)
        assertEquals(1.0, ok!!, 0.0)
    }

    // ================= 2. Indikator proxy hidup/mati =================

    @Test
    fun `blockedSummary menghitung proxy mati per aktivitas dengan redaksi kredensial`() {
        val dir = Files.createTempDirectory("proxy-indicator").toFile()
        try {
            val router = ProxyRouter(newStore(dir))
            val p1 = spec("10.0.0.1", user = "userA", pass = "passA")
            val p2 = spec("10.0.0.2", user = "userB", pass = "passB")
            val p3 = spec("10.0.0.3")

            // Awal: tidak ada proxy mati.
            assertTrue(router.blockedSummary(ProxyActivity.FAUCET).isEmpty())

            // Dua proxy FAUCET gagal → MATI; p3 di aktivitas lain tidak terhitung.
            router.markFailed(ProxyActivity.FAUCET, p1)
            router.markFailed(ProxyActivity.FAUCET, p2)
            router.markFailed(ProxyActivity.SPEND, p3)

            val deadFaucet = router.blockedSummary(ProxyActivity.FAUCET)
            assertEquals(2, deadFaucet.size)
            // Redaksi: hanya host:port, tanpa username/password.
            assertTrue(deadFaucet.contains("10.0.0.1:8080"))
            assertTrue(deadFaucet.contains("10.0.0.2:8080"))
            assertFalse(deadFaucet.any { it.contains("userA") || it.contains("passA") })
            assertEquals(listOf("10.0.0.3:8080"), router.blockedSummary(ProxyActivity.SPEND))

            // Rumus dashboard: hidup = total - dead → 3 proxy faucet, 2 mati → 1 hidup.
            val total = 3
            val dead = deadFaucet.size
            assertEquals(1, total - dead)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `proxy mati dibebaskan setelah TTL habis (auto-recover 5 menit)`() {
        val dir = Files.createTempDirectory("proxy-ttl").toFile()
        try {
            val router = ProxyRouter(newStore(dir))
            val p = spec("10.0.0.9", user = "u", pass = "p")
            // Blokir dengan TTL pendek (1 ms) — pola RootProbeTtlTest.
            router.markFailed(ProxyActivity.FAUCET, p, ttlMs = 1)
            assertEquals(1, router.blockedSummary(ProxyActivity.FAUCET).size)
            Thread.sleep(5)
            assertTrue("TTL habis → proxy hidup lagi", router.blockedSummary(ProxyActivity.FAUCET).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
