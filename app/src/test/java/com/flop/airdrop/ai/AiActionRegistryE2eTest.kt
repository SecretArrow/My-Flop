package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.engine.MinerWatchEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E2E AiActionRegistry — aksi AI dieksekusi nyata terhadap engine mockk.
 *
 * Kontrak nyata (dibaca dari implementasi):
 * - AiActionRegistry(engine: FlopEngine, settings: AppSettings) — urutan (engine, settings).
 * - describeAll(): List<ToolSpec> — 16 aksi (>= 16 sesuai permintaan).
 * - execute(name, argsJson): String — error dikembalikan "ERROR: ...", bukan exception.
 * - get_status membaca settings.snapshot + store.loadWallets/loadBalances/loadRunState
 *   + engine.minerWatch.status.value + engine.faucet.status.value.
 * - set_autorun memanggil settings.setAutorun(enabled).
 * - claim_faucet: automatic = semua wallet eligible via AccountMode.select;
 *   manual = wallet aktif; singleClaim via engine.faucet.
 * - get_logs membaca LogHub.logs terakhir.
 */
class AiActionRegistryE2eTest {

    private val addr1 = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val addr2 = "5D34dL5prEUaGNQtPPZ3yN5Y6BnkfXunKXXz6fo7ZJbLwRRH"
    private val addr3 = "5EFb84yH9tpcFuiKUcsmdoF7xeeY3ajG1ZLQimxQoFt9HMKR"

    private lateinit var settings: AppSettings
    private lateinit var store: JsonStore
    private lateinit var faucet: FaucetEngine
    private lateinit var engine: FlopEngine
    private lateinit var registry: AiActionRegistry

    private fun wallet(id: Int, address: String): Wallet = Wallet(
        id = id,
        mnemonic = null,
        derivation = null,
        address = address,
        createdAt = "2026-12-11T00:00:00Z",
    )

    private val wallets = listOf(wallet(1, addr1), wallet(2, addr2), wallet(3, addr3))

    @Before
    fun setUp() {
        LogHub.clear()

        settings = mockk<AppSettings>(relaxed = true)
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(accountMode = "automatic")

        store = mockk<JsonStore>(relaxed = true)
        coEvery { store.loadWallets() } returns wallets.toMutableList()
        every { store.loadBalances() } returns emptyMap()
        every { store.loadRunState() } returns com.flop.airdrop.data.RunState()
        every { store.agentRunsFile } returns java.io.File("/tmp/kcheck/agent_runs_test.jsonl")

        faucet = mockk<FaucetEngine>(relaxed = true)
        coEvery { faucet.singleClaim(any(), any(), any()) } returns true
        every { faucet.status } returns MutableStateFlow(FaucetEngine.Status.IDLE)

        val minerWatch = mockk<MinerWatchEngine>(relaxed = true)
        every { minerWatch.status } returns MutableStateFlow(
            MinerWatchEngine.WatchStatus(
                running = false,
                miners = emptyList(),
                freeCount = 0,
                lastSweepAt = 0,
                autoSpendCount = 0,
                autoSpendOkCount = 0,
                lastAutoSpendAt = null,
                lastAutoSpendInfo = null,
            )
        )

        engine = mockk<FlopEngine>(relaxed = true)
        every { engine.settings } returns settings
        every { engine.store } returns store
        every { engine.faucet } returns faucet
        every { engine.minerWatch } returns minerWatch

        registry = AiActionRegistry(engine, settings)
    }

    // ================= get_status =================

    @Test
    fun `get_status melaporkan mode dan jumlah wallet`() = runTest {
        val out = registry.execute("get_status", "{}")
        assertTrue("memuat mode AUTOMATIC; dapat: $out", out.contains("AUTOMATIC"))
        assertTrue("memuat jumlah wallet 3; dapat: $out", out.contains("jumlah wallet: 3"))
        assertTrue("memuat status worker faucet; dapat: $out", out.contains("IDLE"))
    }

    @Test
    fun `get_status mode manual menampilkan wallet aktif`() = runTest {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(
            accountMode = "manual",
            activeWalletAddress = addr2,
        )
        val out = registry.execute("get_status", "{}")
        assertTrue("memuat mode MANUAL; dapat: $out", out.contains("MANUAL"))
        assertTrue("memuat wallet aktif; dapat: $out", out.contains(addr2))
    }

    // ================= set_autorun =================

    @Test
    fun `set_autorun enabled memanggil settings`() = runTest {
        val out = registry.execute("set_autorun", """{"enabled":true}""")
        coVerify(atLeast = 1) { settings.setAutorun(true) }
        assertTrue("konfirmasi aksi; dapat: $out", out.contains("diaktifkan"))
    }

    @Test
    fun `set_autorun disabled memanggil settings false`() = runTest {
        val out = registry.execute("set_autorun", """{"enabled":false}""")
        coVerify(atLeast = 1) { settings.setAutorun(false) }
        assertTrue(out.contains("dinonaktifkan"))
    }

    @Test
    fun `set_autorun tanpa arg enabled error rapi`() = runTest {
        val out = registry.execute("set_autorun", "{}")
        assertTrue("error dalam teks, bukan exception; dapat: $out", out.startsWith("ERROR"))
    }

    // ================= claim_faucet =================

    @Test
    fun `claim_faucet mode automatic memproses semua wallet`() = runTest {
        val out = registry.execute("claim_faucet", "{}")
        // 3 wallet eligible -> singleClaim per wallet (paralel Semaphore 4)
        coVerify(exactly = 3) { faucet.singleClaim(any(), any(), any()) }
        assertTrue("ringkasan klaim; dapat: $out", out.contains("3 sukses"))
    }

    @Test
    fun `claim_faucet mode manual hanya wallet aktif`() = runTest {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(
            accountMode = "manual",
            activeWalletAddress = addr3,
        )
        registry.execute("claim_faucet", "{}")
        coVerify(exactly = 1) { faucet.singleClaim(any(), any(), any()) }
        val arg = io.mockk.slot<Wallet>()
        coVerify(exactly = 1) { faucet.singleClaim(capture(arg), any(), any()) }
        assertEquals(addr3, arg.captured.address)
    }

    @Test
    fun `claim_faucet arg address menarget wallet spesifik`() = runTest {
        val out = registry.execute("claim_faucet", """{"wallet_address":"$addr2"}""")
        coVerify(exactly = 1) { faucet.singleClaim(any(), any(), any()) }
        assertTrue(out.isNotBlank())
    }

    @Test
    fun `claim_faucet manual tanpa wallet aktif error rapi`() = runTest {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(
            accountMode = "manual",
            activeWalletAddress = "",
        )
        val out = registry.execute("claim_faucet", "{}")
        assertTrue(out.startsWith("ERROR"))
    }

    // ================= get_logs =================

    @Test
    fun `get_logs mengembalikan teks log terakhir`() = runTest {
        LogHub.ok("log uji dari AiActionRegistryE2eTest")
        val out = registry.execute("get_logs", """{"last":5}""")
        assertTrue("memuat isi log; dapat: $out", out.contains("log uji"))
    }

    // ================= aksi tak dikenal =================

    @Test
    fun `aksi tak dikenal error rapi tanpa crash`() = runTest {
        val out = registry.execute("aksi_tidak_ada", "{}")
        assertTrue("ERROR + daftar aksi; dapat: $out", out.startsWith("ERROR") && out.contains("get_status"))
    }

    // ================= describeAll =================

    @Test
    fun `describeAll memuat katalog minimal 16 aksi`() {
        val catalog = registry.describeAll()
        assertTrue("katalog >= 16 aksi; terhitung ${catalog.size}", catalog.size >= 16)
        val names = catalog.map { it.name }
        assertTrue(names.contains("get_status"))
        assertTrue(names.contains("set_autorun"))
        assertTrue(names.contains("claim_faucet"))
        assertTrue(names.contains("get_logs"))
        assertTrue(
            "tiap aksi punya skema JSON; contoh kosong: " + catalog.filter { it.parametersJsonSchema.isBlank() }.map { it.name },
            catalog.all { it.parametersJsonSchema.isNotBlank() },
        )
    }

    // ================= aksi lain ringan =================

    @Test
    fun `get_balances dengan store kosong error rapi`() = runTest {
        val out = registry.execute("get_balances", "{}")
        assertTrue("balances kosong dijelaskan; dapat: $out", out.isNotBlank())
    }

    @Test
    fun `set_account_mode validasi nilai mode`() = runTest {
        val bad = registry.execute("set_account_mode", """{"mode":"gibberish"}""")
        assertTrue("mode tak dikenal ditolak; dapat: $bad", bad.startsWith("ERROR"))
        val ok = registry.execute("set_account_mode", """{"mode":"manual"}""")
        coVerify(atLeast = 1) { settings.setAccountMode("manual") }
        assertTrue("konfirmasi; dapat: $ok", ok.contains("MANUAL"))
    }
}
