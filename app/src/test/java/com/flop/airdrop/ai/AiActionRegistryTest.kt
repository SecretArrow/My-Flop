package com.flop.airdrop.ai

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.RunState
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.engine.MinerWatchEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Test AiActionRegistry dengan mockk<AppSettings> + mockk<FlopEngine>
 * (relaxed) — tidak memakai Context/DataStore nyata. Verifikasi:
 *  - set_autorun memanggil settings.setAutorun(true)
 *  - get_status mengembalikan teks berisi "mode"
 *  - aksi tak dikenal / args invalid -> "ERROR: ..." bukan exception
 *  - describeAll memuat 17 aksi wajib.
 */
class AiActionRegistryTest {

    private lateinit var settings: AppSettings
    private lateinit var engine: FlopEngine
    private lateinit var store: JsonStore
    private lateinit var faucet: FaucetEngine
    private lateinit var agent: AgentEngine
    private lateinit var minerWatch: MinerWatchEngine
    private lateinit var registry: AiActionRegistry

    /** Flow status miner-watch bersama (bisa dimutasi per-test). */
    private val watchStatus = MutableStateFlow(
        MinerWatchEngine.WatchStatus(
            running = false, miners = emptyList(), freeCount = 0,
            lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
            lastAutoSpendAt = null, lastAutoSpendInfo = null,
        ),
    )

    private val wallets = listOf(
        Wallet(id = 1, address = "5GrwvaFSPOTdz8s2k6xKFYqLx9SyGv4yM", createdAt = "2026-01-01T00:00:00Z"),
        Wallet(id = 2, address = "5FakeAddressAAAAAAAAAAAAAAAAAA", createdAt = "2026-01-02T00:00:00Z"),
    )

    @Before
    fun setup() {
        settings = mockk<AppSettings>(relaxed = true)
        engine = mockk<FlopEngine>(relaxed = true)
        store = mockk<JsonStore>(relaxed = true)
        faucet = mockk<FaucetEngine>(relaxed = true)
        agent = mockk<AgentEngine>(relaxed = true)
        minerWatch = mockk<MinerWatchEngine>(relaxed = true)

        every { engine.store } returns store
        every { engine.faucet } returns faucet
        every { engine.agent } returns agent
        every { engine.minerWatch } returns minerWatch

        // StateFlow engine: stub eksplisit (jangan andalkan relaxed mock enum)
        val faucetStatus = MutableStateFlow(FaucetEngine.Status.IDLE)
        every { faucet.status } returns faucetStatus
        watchStatus.value =
            MinerWatchEngine.WatchStatus(
                running = false, miners = emptyList(), freeCount = 0,
                lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
                lastAutoSpendAt = null, lastAutoSpendInfo = null,
            )
        every { minerWatch.status } returns watchStatus

        // snapshot default untuk registry
        coEvery { settings.snapshot() } returns AppSettings.Snapshot()
        // data store
        coEvery { store.loadWallets() } returns wallets.toMutableList()
        coEvery { store.loadBalances() } returns mapOf(
            wallets[0].address to BalanceEntry(wallets[0].address, raw = "1", flop = "3.5"),
            wallets[1].address to BalanceEntry(wallets[1].address, raw = "2", flop = "1.25"),
        )
        coEvery { store.loadRunState() } returns RunState()
        every { store.agentRunsFile } returns java.io.File("/tmp/agent_runs_test.jsonl")

        registry = AiActionRegistry(engine, settings)
    }

    // ================= describeAll =================

    @Test
    fun `describeAll memuat semua aksi wajib`() {
        val names = registry.describeAll().map { it.name }
        val required = listOf(
            "get_status", "list_wallets", "get_balances", "refresh_balances",
            "claim_faucet", "refill_wallets", "list_miner_offers", "buy_miner_slot",
            "miner_watch_refresh", "get_miner_watch_status", "set_autorun",
            "set_account_mode", "set_active_wallet", "get_settings",
            "set_spend_settings", "get_logs", "get_airdrop_readiness",
        )
        for (r in required) assertTrue("aksi $r hilang", r in names)
        assertTrue(registry.describeAll().size >= 16)
        // setiap ToolSpec punya skema JSON valid
        for (spec in registry.describeAll()) {
            assertTrue(spec.parametersJsonSchema.startsWith("{\"type\""))
            assertTrue(spec.description.isNotBlank())
        }
    }

    // ================= get_status =================

    @Test
    fun `get_status mengembalikan ringkasan berisi mode`() = runBlocking {
        val res = registry.execute("get_status", "{}")
        assertTrue(res.contains("mode akun"))
        assertTrue(res.contains("AUTOMATIC"))
        assertTrue(res.contains("jumlah wallet: 2"))
        assertTrue(res.contains("4.75")) // 3.5 + 1.25
        assertTrue(res.contains("IDLE")) // faucet status default flow
    }

    // ================= set_autorun =================

    @Test
    fun `set_autorun memanggil settings setAutorun true`() = runBlocking {
        val res = registry.execute("set_autorun", """{"enabled":true}""")
        coVerify(exactly = 1) { settings.setAutorun(true) }
        assertTrue(res.contains("diaktifkan"))
    }

    @Test
    fun `set_autorun memanggil settings setAutorun false`() = runBlocking {
        val res = registry.execute("set_autorun", """{"enabled":false}""")
        coVerify(exactly = 1) { settings.setAutorun(false) }
        assertTrue(res.contains("dinonaktifkan"))
    }

    // ================= set_account_mode =================

    @Test
    fun `set_account_mode valid dan invalid`() = runBlocking {
        assertTrue(registry.execute("set_account_mode", """{"mode":"manual"}""").contains("MANUAL"))
        coVerify(exactly = 1) { settings.setAccountMode("manual") }

        val bad = registry.execute("set_account_mode", """{"mode":"ganda"}""")
        assertTrue(bad.startsWith("ERROR"))
    }

    // ================= set_active_wallet =================

    @Test
    fun `set_active_wallet sukses bila address ada`() = runBlocking {
        val res = registry.execute("set_active_wallet", """{"address":"${wallets[0].address}"}""")
        coVerify(exactly = 1) { settings.setActiveWalletAddress(wallets[0].address) }
        assertTrue(res.contains("di-set"))
    }

    @Test
    fun `set_active_wallet error bila address tidak dikenal`() = runBlocking {
        val res = registry.execute("set_active_wallet", """{"address":"tidak-ada"}""")
        assertTrue(res.startsWith("ERROR"))
    }

    // ================= wallet & balance =================

    @Test
    fun `list_wallets menampilkan wallet dari store`() = runBlocking {
        val res = registry.execute("list_wallets", """{"limit":5}""")
        assertTrue(res.contains("#1"))
        assertTrue(res.contains("#2"))
    }

    @Test
    fun `get_balances menjumlahkan total`() = runBlocking {
        val res = registry.execute("get_balances", "{}")
        assertTrue(res.contains("TOTAL: 4.7500 FLOP"))
    }

    // ================= claim_faucet / refill =================

    @Test
    fun `claim_faucet satu wallet address spesifik`() = runBlocking {
        coEvery { faucet.singleClaim(any<Wallet>(), any(), any()) } returns true
        val res = registry.execute("claim_faucet", """{"wallet_address":"${wallets[0].address}"}""")
        coVerify(exactly = 1) { faucet.singleClaim(wallets[0], any(), any()) }
        assertTrue(res.contains("1 sukses"))
    }

    @Test
    fun `claim_faucet manual mode pakai wallet aktif`() = runBlocking {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(accountMode = "manual", activeWalletAddress = wallets[1].address)
        coEvery { faucet.singleClaim(any<Wallet>(), any(), any()) } returns true
        val res = registry.execute("claim_faucet", "{}")
        coVerify(exactly = 1) { faucet.singleClaim(wallets[1], any(), any()) }
        assertTrue(res.contains("1 sukses"))
    }

    @Test
    fun `claim_faucet address tidak dikenal error`() = runBlocking {
        val res = registry.execute("claim_faucet", """{"wallet_address":"xxx"}""")
        assertTrue(res.startsWith("ERROR"))
    }

    // ================= miner =================

    @Test
    fun `buy_miner_slot offer tidak ditemukan error`() = runBlocking {
        coEvery { agent.fetchOffers(any()) } returns emptyList()
        val res = registry.execute("buy_miner_slot", """{"offer_id":"nope"}""")
        assertTrue(res.startsWith("ERROR"))
        assertTrue(res.contains("tidak ditemukan"))
    }

    @Test
    fun `miner_watch_refresh dan status`() = runBlocking {
        val flow = MutableStateFlow(
            MinerWatchEngine.WatchStatus(
                running = true,
                miners = listOf(
                    MinerWatchEngine.MinerInfo("m1", "miner-1", MinerWatchEngine.MinerState.KOSONG, 2, 1.5, 0L),
                ),
                freeCount = 1,
                lastSweepAt = 1L,
                autoSpendCount = 3,
                autoSpendOkCount = 2,
                lastAutoSpendAt = null,
                lastAutoSpendInfo = null,
            ),
        )
        every { minerWatch.status } returns flow
        coEvery { minerWatch.refreshOnce() } returns Unit

        val resRefresh = registry.execute("miner_watch_refresh", "{}")
        coVerify(exactly = 1) { minerWatch.refreshOnce() }
        assertTrue(resRefresh.contains("Sapuan miner-watch selesai"))

        val resStatus = registry.execute("get_miner_watch_status", "{}")
        assertTrue("harus running=true: $resStatus", resStatus.contains("running=true"))
        assertTrue("harus ada KOSONG: $resStatus", resStatus.contains("KOSONG"))
        assertTrue("harus 2 ok: $resStatus", resStatus.contains("2 ok"))
    }

    // ================= spend settings & logs =================

    @Test
    fun `set_spend_settings memanggil semua setter yang diberikan`() = runBlocking {
        val res = registry.execute(
            "set_spend_settings",
            """{"offer_max_escrow":1.5,"min_flop":3.0,"auto_spend_flop":0.7}""",
        )
        coVerify(exactly = 1) { settings.setAgentOfferMaxEscrow(1.5) }
        coVerify(exactly = 1) { settings.setAgentMinFlop(3.0) }
        coVerify(exactly = 1) { settings.setMinerAutoSpendFlop(0.7) }
        assertTrue(res.contains("offer_max_escrow=1.50"))
    }

    @Test
    fun `set_spend_settings tanpa arg error`() = runBlocking {
        assertTrue(registry.execute("set_spend_settings", "{}").startsWith("ERROR"))
    }

    @Test
    fun `get_logs mengembalikan entri LogHub`() = runBlocking {
        LogHub.clear()
        LogHub.info("uji log A")
        LogHub.ok("uji log B")
        // entri pertama hasil get_logs adalah log aksi itu sendiri -> minta 3 terakhir
        val res = registry.execute("get_logs", """{"last":3}""")
        assertTrue(res.contains("uji log A"))
        assertTrue(res.contains("uji log B"))
    }

    // ================= readiness =================

    @Test
    fun `get_airdrop_readiness ringkasan dari store`() = runBlocking {
        val res = registry.execute("get_airdrop_readiness", "{}")
        assertTrue(res.contains("KESIAPAN AIRDROP"))
        assertTrue(res.contains("jumlah wallet: 2"))
        assertTrue(res.contains("4.75"))
    }

    // ================= Validasi & error =================

    @Test
    fun `aksi tak dikenal error dengan daftar aksi`() = runBlocking {
        val res = registry.execute("aksi_ngaco", "{}")
        assertTrue(res.startsWith("ERROR: aksi"))
        assertTrue(res.contains("get_status"))
    }

    @Test
    fun `args json invalid tidak crash - fallback args kosong`() = runBlocking {
        val res = registry.execute("get_status", "bukan-json{{{")
        // get_status tidak butuh arg -> tetap sukses meski args rusak
        assertTrue(res.contains("STATUS APP"))
    }

    @Test
    fun `set_autorun tanpa arg enabled error`() = runBlocking {
        val res = registry.execute("set_autorun", "{}")
        assertTrue(res.startsWith("ERROR"))
    }

    @Test
    fun `exception aksi ditangkap jadi ERROR teks`() = runBlocking {
        coEvery { store.loadBalances() } throws IllegalStateException("disk rusak")
        val res = registry.execute("get_balances", "{}")
        assertTrue(res.startsWith("ERROR"))
        coEvery { store.loadBalances() } returns mapOf()
        Unit
    }
}
