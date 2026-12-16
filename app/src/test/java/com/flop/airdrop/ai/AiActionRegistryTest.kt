package com.flop.airdrop.ai

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.RunState
import com.flop.airdrop.data.SpendEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.VoucherWalletEntry
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AirplaneModeRotator
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.engine.ManualOps
import com.flop.airdrop.engine.ManualTaskOrchestrator
import com.flop.airdrop.engine.MinerWatchEngine
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.WalletManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Test AiActionRegistry dengan mockk<AppSettings> + mockk<FlopEngine>
 * (relaxed) — tidak memakai Context/DataStore nyata. Verifikasi:
 *  - set_autorun memanggil settings.setAutorun(true)
 *  - get_status mengembalikan teks berisi "mode"
 *  - aksi tak dikenal / args invalid -> "ERROR: ..." bukan exception
 *  - describeAll memuat aksi wajib lama + aksi baru v1.14.4
 *    (generate/import/delete/export/detail wallet, worker, transfer, settings,
 *    progress, proxy).
 */
class AiActionRegistryTest {

    private lateinit var settings: AppSettings
    private lateinit var engine: FlopEngine
    private lateinit var store: JsonStore
    private lateinit var faucet: FaucetEngine
    private lateinit var agent: AgentEngine
    private lateinit var minerWatch: MinerWatchEngine
    // v1.14.4: mock aksi baru — wallet, manual ops, orchestrator, ip-guard,
    // rotator pesawat, jurnal spend, recovery.
    private lateinit var walletManager: WalletManager
    private lateinit var manualOps: ManualOps
    private lateinit var orchestrator: ManualTaskOrchestrator
    private lateinit var ipGuard: IpGuard
    private lateinit var airplane: AirplaneModeRotator
    private lateinit var spendJournal: SpendJournal
    private lateinit var recovery: RecoveryEngine
    // v1.17: mock engine kirim massal (aksi send_flop_batch).
    private lateinit var sendEngine: com.flop.airdrop.engine.SendEngine
    private lateinit var registry: AiActionRegistry

    /** Flow status miner-watch bersama (bisa dimutasi per-test). */
    private val watchStatus = MutableStateFlow(
        MinerWatchEngine.WatchStatus(
            running = false, miners = emptyList(), freeCount = 0,
            lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
            lastAutoSpendAt = null, lastAutoSpendInfo = null,
        ),
    )

    /** State ManualOps + progress orchestrator (bisa dimutasi per-test). */
    private val manualState = MutableStateFlow(ManualOps.ManualState())
    private val orchProgress = MutableStateFlow<ManualTaskOrchestrator.TaskProgress?>(null)
    private val journalEntries = MutableStateFlow<List<SpendEntry>>(emptyList())

    private val wallets = listOf(
        Wallet(id = 1, address = "5GrwvaFSPOTdz8s2k6xKFYqLx9SyGv4yM", createdAt = "2026-01-01T00:00:00Z"),
        Wallet(id = 2, address = "5FakeAddressAAAAAAAAAAAAAAAAAA", createdAt = "2026-01-02T00:00:00Z"),
    )

    // v1.14.4 (fix CI): relaxed mock TIDAK menyimpan assignment properti var
    // (getter selalu balik nilai kosong) — stub getter/setter
    // recovery.ownWalletAddresses manual agar write/read round-trip.
    private val ownWalletsCapture = mutableListOf<Set<String>>()

    @Before
    fun setup() {
        settings = mockk<AppSettings>(relaxed = true)
        engine = mockk<FlopEngine>(relaxed = true)
        store = mockk<JsonStore>(relaxed = true)
        faucet = mockk<FaucetEngine>(relaxed = true)
        agent = mockk<AgentEngine>(relaxed = true)
        minerWatch = mockk<MinerWatchEngine>(relaxed = true)
        walletManager = mockk<WalletManager>(relaxed = true)
        manualOps = mockk<ManualOps>(relaxed = true)
        orchestrator = mockk<ManualTaskOrchestrator>(relaxed = true)
        ipGuard = mockk<IpGuard>(relaxed = true)
        airplane = mockk<AirplaneModeRotator>(relaxed = true)
        spendJournal = mockk<SpendJournal>(relaxed = true)
        ownWalletsCapture.clear()
        recovery = mockk<RecoveryEngine>(relaxed = true)
        // v1.14.4 (fix CI): relaxed mock tidak menyimpan assignment var —
        // getter membaca capture terakhir (properti di RecoveryEngine nullable
        // dengan custom getter emptySet, jadi null <=> kosong).
        every { recovery.ownWalletAddresses } answers {
            ownWalletsCapture.lastOrNull() ?: emptySet<String>()
        }
        every { recovery.ownWalletAddresses = capture(ownWalletsCapture) } just runs

        every { engine.store } returns store
        every { engine.faucet } returns faucet
        every { engine.agent } returns agent
        every { engine.minerWatch } returns minerWatch
        // v1.14.4: stub eksplisit engine baru (jangan andalkan relaxed mock).
        every { engine.walletManager } returns walletManager
        every { engine.manualOps } returns manualOps
        every { engine.orchestrator } returns orchestrator
        every { engine.ipGuard } returns ipGuard
        every { engine.airplane } returns airplane
        every { engine.spendJournal } returns spendJournal
        every { engine.recovery } returns recovery
        // v1.17: stub eksplisit sendEngine (jangan andalkan relaxed mock).
        sendEngine = mockk(relaxed = true)
        every { engine.sendEngine } returns sendEngine
        every { manualOps.state } returns manualState
        every { orchestrator.progress } returns orchProgress
        every { ipGuard.state } returns MutableStateFlow(IpGuard.GuardState())
        every { airplane.state } returns MutableStateFlow(AirplaneModeRotator.RotatorState())
        every { spendJournal.entries } returns journalEntries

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

        manualState.value = ManualOps.ManualState()
        orchProgress.value = null
        journalEntries.value = emptyList()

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
            // v1.14.4: aksi kontrol penuh.
            "generate_wallets", "import_wallet", "delete_wallet", "export_wallets",
            "get_wallet_detail", "worker_start", "worker_stop", "set_miner_watch",
            "transfer_flop", "set_ai_settings", "set_app_settings",
            "get_task_progress", "get_proxy_status",
            "get_spend_advice", "buy_best_miner",
            // v1.17: aksi kirim massal pane Send.
            "send_flop_batch",
        )
        for (r in required) assertTrue("aksi $r hilang", r in names)
        assertTrue(registry.describeAll().size >= 33)
        // aksi baca HARUS berprefix get_/list_ (klasifikasi paralel orchestrator)
        val readOnly = listOf("get_wallet_detail", "get_task_progress", "get_proxy_status")
        for (r in readOnly) assertTrue(r.startsWith("get_") || r.startsWith("list_"))
        // setiap ToolSpec punya skema JSON valid
        for (spec in registry.describeAll()) {
            assertTrue(spec.parametersJsonSchema.startsWith("{\"type\""))
            assertTrue(spec.description.isNotBlank())
        }
        // aksi destruktif wajib menyebut DESTRUKTIF di deskripsi
        val deleteSpec = registry.describeAll().first { it.name == "delete_wallet" }
        assertTrue("delete_wallet harus menyebut DESTRUKTIF", deleteSpec.description.contains("DESTRUKTIF"))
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

    // ================= v1.14.4: generate_wallets =================

    @Test
    fun `generate_wallets menambah wallet via ensureWallets`() = runBlocking {
        val live = wallets.toMutableList()
        // v1.14.4 (fix CI): loadWallets HARUS balik COPY per panggilan — kalau
        // instance sama, `before` dan hasil ensureWallets alias satu list dan
        // `made = after.size - before.size` selalu 0 (produksi: list baru tiap
        // baca file, jadi aliasing ini hanya bug test).
        coEvery { store.loadWallets() } answers { live.toMutableList() }
        coEvery { walletManager.ensureWallets(any(), any(), any(), any(), any(), any()) } coAnswers {
            val target = firstArg<Int>()
            while (live.size < target) {
                live.add(
                    Wallet(
                        id = live.size,
                        address = "5GenerateNewWalletAddress00001111222233334444",
                        createdAt = "2026-01-03T00:00:00Z",
                        keystorePassword = "a".repeat(64),
                    ),
                )
            }
            live
        }
        coEvery {
            manualOps.runUnderMutex<Pair<Int, List<Wallet>>>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Pair<Int, List<Wallet>>).invoke()
        }

        val res = registry.execute("generate_wallets", """{"count":1}""")
        assertTrue("hasil: $res", res.contains("1 wallet baru dibuat"))
        assertTrue("hasil: $res", res.contains("5GenerateNewWalletAddress"))
        coVerify(exactly = 1) { walletManager.ensureWallets(any(), any(), any(), any(), any(), any()) }
    }

    // ================= v1.14.4: import_wallet =================

    @Test
    fun `import_wallet menambah wallet dan refresh recovery`() = runBlocking {
        val m12 = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
        val newAddr = "5ImportWalletAddressXXXXXXXXXXXXXXXXXXXX"
        val live = wallets.toMutableList()
        // v1.14.4 (fix CI): balik COPY per panggilan (lihat catatan di test
        // generate_wallets — aliasing membuat hitungan sebelum/sesudah meleset).
        coEvery { store.loadWallets() } answers { live.toMutableList() }
        coEvery { walletManager.importFromText(any(), any(), any(), any()) } coAnswers {
            val list = secondArg<MutableList<Wallet>>()
            list.add(
                Wallet(
                    id = 10, mnemonic = m12, address = newAddr,
                    createdAt = "2026-01-03T00:00:00Z", keystorePassword = "a".repeat(64),
                ),
            )
            Pair(1, 0)
        }
        coEvery {
            manualOps.runUnderMutex<Triple<Int, Int, MutableList<Wallet>>>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Triple<Int, Int, MutableList<Wallet>>).invoke()
        }

        val res = registry.execute("import_wallet", """{"mnemonic":"$m12"}""")
        assertTrue("hasil: $res", res.contains("1 wallet baru"))
        assertTrue("hasil: $res", res.contains(newAddr))
        assertEquals(
            setOf(wallets[0].address, wallets[1].address, newAddr),
            recovery.ownWalletAddresses,
        )
    }

    @Test
    fun `import_wallet dedup tidak mengubah recovery dan tanpa arg error`() = runBlocking {
        coEvery {
            manualOps.runUnderMutex<Triple<Int, Int, MutableList<Wallet>>>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Triple<Int, Int, MutableList<Wallet>>).invoke()
        }
        coEvery { walletManager.importFromText(any(), any(), any(), any()) } returns Pair(0, 1)
        val res = registry.execute("import_wallet", """{"mnemonic":"bogus phrase text"}""")
        assertTrue(res.contains("0 wallet baru"))
        // v1.14.4 (fix CI): properti recovery nullable (Set<String>?) —
        // cek null/empty dengan isNullOrEmpty.
        assertTrue(recovery.ownWalletAddresses.isNullOrEmpty())
        assertTrue(registry.execute("import_wallet", "{}").startsWith("ERROR"))
    }

    // ================= v1.14.4: delete_wallet =================

    @Test
    fun `delete_wallet menghapus wallet dan membersihkan data`() = runBlocking {
        val live = wallets.toMutableList()
        // v1.14.4 (fix CI): balik COPY per panggilan (anti-aliasing).
        coEvery { store.loadWallets() } answers { live.toMutableList() }
        coEvery { store.loadVouchers() } returns mapOf(
            wallets[1].address to VoucherWalletEntry(voucherFlop = 0.5),
        )
        coEvery { store.loadClaimStates() } returns mutableMapOf(
            wallets[1].address to WalletClaimState(success = true, attempts = 2),
        )
        coEvery {
            manualOps.runUnderMutex<Wallet?>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Wallet?).invoke()
        }

        val res = registry.execute("delete_wallet", """{"address":"${wallets[1].address}"}""")
        assertTrue("hasil: $res", res.contains("DIHAPUS"))
        assertTrue("hasil: $res", res.contains("DESTRUKTIF"))

        val saved = slot<List<Wallet>>()
        verify(exactly = 1) { store.saveWallets(capture(saved), true) }
        assertEquals(1, saved.captured.size)
        assertEquals(wallets[0].address, saved.captured[0].address)

        val savedBal = slot<Map<String, BalanceEntry>>()
        verify(exactly = 1) { store.saveBalances(capture(savedBal)) }
        assertFalse(savedBal.captured.containsKey(wallets[1].address))
        assertTrue(savedBal.captured.containsKey(wallets[0].address))

        val savedVch = slot<Map<String, VoucherWalletEntry>>()
        verify(exactly = 1) { store.saveVouchers(capture(savedVch)) }
        assertFalse(savedVch.captured.containsKey(wallets[1].address))

        val savedSt = slot<Map<String, WalletClaimState>>()
        verify(exactly = 1) { store.saveClaimStates(capture(savedSt)) }
        assertFalse(savedSt.captured.containsKey(wallets[1].address))

        assertEquals(setOf(wallets[0].address), recovery.ownWalletAddresses)
    }

    @Test
    fun `delete_wallet address tidak dikenal error`() = runBlocking {
        coEvery {
            manualOps.runUnderMutex<Wallet?>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Wallet?).invoke()
        }
        val res = registry.execute("delete_wallet", """{"address":"tidak-ada"}""")
        assertTrue(res.startsWith("ERROR"))
        coVerify(exactly = 0) { store.saveWallets(any(), any()) }
    }

    // ================= v1.14.4: export_wallets =================

    @Test
    fun `export_wallets semua mode render konten sesuai`() = runBlocking {
        val m12 = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
        val m12b = "veteran oyster this wagon canyon tape velvet mixed hero sand dilemma purse"
        val w1 = Wallet(
            id = 1, mnemonic = m12, address = "5ExportWalletAddressAAAAAAAAAAAAAAAAA",
            createdAt = "2026-01-01T00:00:00Z", keystorePassword = "a".repeat(64),
        )
        val w2 = Wallet(
            id = 2, mnemonic = m12b, address = "5ExportWalletAddressBBBBBBBBBBBBBBBBBBBBB",
            createdAt = "2026-01-02T00:00:00Z", keystorePassword = "b".repeat(64),
        )
        coEvery { store.loadWallets() } returns mutableListOf(w1, w2)
        // hanya w1 bersaldo > 0 (mode WITH_BALANCE subset)
        coEvery { store.loadBalances() } returns mapOf(
            w1.address to BalanceEntry(w1.address, flop = "3.5"),
            w2.address to BalanceEntry(w2.address, flop = "0"),
        )
        // w1 pernah belanja miner (jurnal confirmed — mode MINER_SPEND_FLOP)
        journalEntries.value = listOf(
            SpendEntry(
                id = 1, walletId = 1, address = w1.address,
                dest = "5DestinationAddressXXXXXXXXXXXXXXXXXXXXXX",
                amountFlop = 1.0, status = SpendJournal.STATUS_CONFIRMED,
                createdAtMs = 1L, updatedAtMs = 1L,
            ),
        )

        val enc = registry.execute("export_wallets", """{"mode":"full_encrypted"}""")
        assertTrue("hasil: $enc", enc.contains("jumlah wallet: 2"))
        assertFalse("seed tidak boleh polos di mode encrypted: $enc", enc.contains(m12))
        assertTrue(enc.contains("enc:v2"))

        val plain = registry.execute("export_wallets", """{"mode":"plaintext"}""")
        assertTrue("hasil: $plain", plain.contains(m12))
        assertTrue(plain.contains("SEED PHRASE POLOS"))

        val csv = registry.execute("export_wallets", """{"mode":"csv"}""")
        assertTrue("hasil: $csv", csv.contains("id,address,derivation,mnemonic,createdAt"))

        val withBalance = registry.execute("export_wallets", """{"mode":"with_balance"}""")
        assertTrue("hasil: $withBalance", withBalance.contains("jumlah wallet: 1"))

        val minerSpend = registry.execute("export_wallets", """{"mode":"miner_spend_flop"}""")
        assertTrue("hasil: $minerSpend", minerSpend.contains("jumlah wallet: 1"))

        val bad = registry.execute("export_wallets", """{"mode":"ngaco"}""")
        assertTrue(bad.startsWith("ERROR"))

        // tanpa arg → mode default full_encrypted
        val def = registry.execute("export_wallets", "{}")
        assertTrue(def.contains("full_encrypted"))
    }

    // ================= v1.14.4: get_wallet_detail =================

    @Test
    fun `get_wallet_detail menampilkan data dan seed hanya bila diminta`() = runBlocking {
        val m12 = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
        val w = Wallet(
            id = 3, mnemonic = m12, address = "5DetailWalletAddressXXXXXXXXXXXXXXXX",
            createdAt = "2026-01-03T00:00:00Z", did = "did:flop:abc",
            keystorePassword = "c".repeat(64),
        )
        coEvery { store.loadWallets() } returns mutableListOf(w)
        coEvery { store.loadVouchers() } returns mapOf(
            w.address to VoucherWalletEntry(voucherFlop = 0.25, checkedAt = "2026-01-05T10:00:00Z"),
        )
        coEvery { store.loadClaimStates() } returns mutableMapOf(
            w.address to WalletClaimState(success = true, attempts = 2),
        )

        val withSeed = registry.execute(
            "get_wallet_detail",
            """{"address":"${w.address}","include_seed":true}""",
        )
        assertTrue(withSeed.contains("SEED PLAINTEXT"))
        assertTrue(withSeed.contains(m12))
        assertTrue(withSeed.contains("did:flop:abc"))
        assertTrue(withSeed.contains("0.2500"))
        assertTrue(withSeed.contains("success=true"))

        val noSeed = registry.execute("get_wallet_detail", """{"address":"${w.address}"}""")
        assertFalse("seed tidak boleh bocor tanpa include_seed: $noSeed", noSeed.contains(m12))
        assertTrue(noSeed.contains("tersimpan"))

        assertTrue(registry.execute("get_wallet_detail", "{}").startsWith("ERROR"))
        assertTrue(registry.execute("get_wallet_detail", """{"address":"ngawur"}""").startsWith("ERROR"))
    }

    // ================= v1.14.4: worker_start / worker_stop =================

    @Test
    fun `worker_start claim menjalankan faucetTask orchestrator`() = runBlocking {
        coEvery { orchestrator.faucetTask(any(), any(), any()) } returns ManualTaskOrchestrator.TaskResult(
            ManualTaskOrchestrator.TaskKind.FAUCET,
            ManualTaskOrchestrator.ExecMode.DIRECT_SERIAL,
            okCount = 2,
            total = 3,
            message = "Faucet OK: 2/3 wallet",
        )
        val res = registry.execute("worker_start", """{"task":"claim"}""")
        assertTrue("hasil: $res", res.contains("Faucet OK: 2/3 wallet"))
        coVerify(exactly = 1) { orchestrator.faucetTask(any(), any(), any()) }
    }

    @Test
    fun `worker_start voucher total voucher terhitung`() = runBlocking {
        coEvery {
            manualOps.runUnderMutex<Map<String, Double>>(any(), any(), any())
        } coAnswers {
            (thirdArg() as suspend () -> Map<String, Double>).invoke()
        }
        coEvery { faucet.checkAllVouchers(any(), any(), any()) } returns mapOf(
            wallets[0].address to 1.5,
            wallets[1].address to 0.25,
        )
        val res = registry.execute("worker_start", """{"task":"voucher"}""")
        assertTrue("hasil: $res", res.contains("2 wallet"))
        assertTrue("hasil: $res", res.contains("1.7500"))
    }

    @Test
    fun `worker_start ditolak bila operasi manual berjalan`() = runBlocking {
        manualState.value = ManualOps.ManualState(busyKind = "faucet")
        val res = registry.execute("worker_start", """{"task":"claim"}""")
        assertTrue(res.startsWith("ERROR"))
        assertTrue(res.contains("sedang berjalan"))
        coVerify(exactly = 0) { orchestrator.faucetTask(any(), any(), any()) }
        manualState.value = ManualOps.ManualState()
    }

    @Test
    fun `worker_start task tidak dikenal error`() = runBlocking {
        val res = registry.execute("worker_start", """{"task":"ngaco"}""")
        assertTrue(res.startsWith("ERROR"))
        assertTrue(res.contains("claim|refill|balances|voucher"))
    }

    @Test
    fun `worker_stop meminta stop ke manualOps dan orchestrator`() = runBlocking {
        manualState.value = ManualOps.ManualState(busyKind = "refill")
        orchProgress.value = ManualTaskOrchestrator.TaskProgress(
            kind = ManualTaskOrchestrator.TaskKind.REFILL,
            running = true,
            done = 1,
            total = 4,
        )
        val res = registry.execute("worker_stop", "{}")
        verify(exactly = 1) { manualOps.requestStop() }
        verify(exactly = 1) { orchestrator.requestStop() }
        assertTrue(res.contains("Stop diminta"))
        assertTrue(res.contains("REFILL"))
        assertTrue(res.contains("1/4"))
        manualState.value = ManualOps.ManualState()
        orchProgress.value = null
    }

    // ================= v1.14.4: set_miner_watch =================

    @Test
    fun `set_miner_watch start stop dan arg invalid`() = runBlocking {
        val on = registry.execute("set_miner_watch", """{"running":true}""")
        verify(exactly = 1) { minerWatch.start() }
        assertTrue(on.contains("dimulai"))

        val off = registry.execute("set_miner_watch", """{"running":false}""")
        verify(exactly = 1) { minerWatch.stop() }
        assertTrue(off.contains("dihentikan"))

        assertTrue(registry.execute("set_miner_watch", "{}").startsWith("ERROR"))
    }

    // ================= v1.14.4: transfer_flop =================

    @Test
    fun `transfer_flop sukses dan gagal via manualOps spendFlop`() = runBlocking {
        val dest = "5TransferDestinationAddressXXXXXXXXXXXXXX"
        coEvery { manualOps.spendFlop(any(), any(), any()) } returns ManualOps.OpResult(
            "spend", true, "Spend 1.000000 FLOP → terkirim", txHash = "0xabc123",
        )
        val ok = registry.execute("transfer_flop", """{"amount":1.0,"to_address":"$dest"}""")
        assertTrue("hasil: $ok", ok.contains("Spend 1.000000"))
        assertTrue(ok.contains("txHash: 0xabc123"))

        coEvery { manualOps.spendFlop(any(), any(), any()) } returns ManualOps.OpResult(
            "spend", false, "saldo tidak cukup",
        )
        val fail = registry.execute("transfer_flop", """{"amount":1.0,"to_address":"$dest"}""")
        assertTrue(fail.startsWith("ERROR"))
        assertTrue(fail.contains("saldo tidak cukup"))

        assertTrue(registry.execute("transfer_flop", "{}").startsWith("ERROR"))
        assertTrue(
            registry.execute("transfer_flop", """{"amount":-1,"to_address":"$dest"}""")
                .startsWith("ERROR"),
        )
    }

    @Test
    fun `transfer_flop from_address diteruskan ke spendFlop`() = runBlocking {
        val dest = "5TransferDestinationAddressXXXXXXXXXXXXXX"
        val from = wallets[0].address
        coEvery { manualOps.spendFlop(any(), any(), any()) } returns ManualOps.OpResult("spend", true, "OK")
        registry.execute("transfer_flop", "{\"amount\":0.5,\"to_address\":\"$dest\",\"from_address\":\"$from\"}")
        val addrSlot = slot<String>()
        coVerify(exactly = 1) { manualOps.spendFlop(capture(addrSlot), eq(dest), eq(0.5)) }
        assertEquals(from, addrSlot.captured)
    }

    // ================= v1.17: send_flop_batch =================

    @Test
    fun `send_flop_batch runSend dipanggil dengan spec dan wallet yang benar`() = runBlocking {
        val dest = "5TransferDestinationAddressXXXXXXXXXXXXXX"
        coEvery { sendEngine.runSend(any(), any()) } returns com.flop.airdrop.engine.SendEngine.SendSummary(
            okCount = 2, failCount = 0, skipCount = 0,
            totalSentFlop = 2.0, firstTxHash = "0xfirst",
        )

        val res = registry.execute(
            "send_flop_batch",
            "{\"mode\":\"all_to_one\",\"to_address\":\"$dest\",\"amount\":1.0}",
        )

        // Spec yang diteruskan: mode ALL_TO_ONE + dest + amount tetap.
        val specSlot = slot<com.flop.airdrop.engine.SendEngine.SendSpec>()
        val walletsSlot = slot<List<Wallet>>()
        coVerify(exactly = 1) {
            sendEngine.runSend(capture(specSlot), capture(walletsSlot))
        }
        assertEquals(com.flop.airdrop.engine.SendEngine.SendMode.ALL_TO_ONE, specSlot.captured.mode)
        assertEquals(dest, specSlot.captured.destAddress)
        assertEquals(1.0, specSlot.captured.amountFlop!!, 0.0)
        assertFalse(specSlot.captured.maxSaldo)
        // Wallet eligible = AccountMode.select (automatic → semua wallet fixture).
        assertEquals(wallets.map { it.address }, walletsSlot.captured.map { it.address })
        // Ringkasan konvensi string.
        assertTrue("hasil: $res", res.contains("2/2 sukses"))
        assertTrue(res.contains("2.000000 FLOP"))
        assertTrue(res.contains("txHash pertama: 0xfirst"))
    }

    @Test
    fun `send_flop_batch parsing to_addresses newline koma dan max_saldo`() = runBlocking {
        coEvery { sendEngine.runSend(any(), any()) } returns com.flop.airdrop.engine.SendEngine.SendSummary(
            okCount = 1, failCount = 0, skipCount = 0, totalSentFlop = 5.0,
        )

        val res = registry.execute(
            "send_flop_batch",
            "{\"mode\":\"batch_20\",\"to_addresses\":\"a1,\\nb2, c3\",\"max_saldo\":true}",
        )

        val specSlot = slot<com.flop.airdrop.engine.SendEngine.SendSpec>()
        coVerify(exactly = 1) { sendEngine.runSend(capture(specSlot), any()) }
        assertEquals(com.flop.airdrop.engine.SendEngine.SendMode.BATCH_20_TO_LIST, specSlot.captured.mode)
        assertEquals(listOf("a1", "b2", "c3"), specSlot.captured.recipients)
        assertTrue(specSlot.captured.maxSaldo)
        assertNull(specSlot.captured.amountFlop)
        assertTrue("hasil: $res", res.contains("1/1 sukses"))
    }

    @Test
    fun `send_flop_batch error bila arg kurang atau invalid`() = runBlocking {
        // mode hilang
        assertTrue(registry.execute("send_flop_batch", "{}").startsWith("ERROR"))
        // mode tidak dikenal
        assertTrue(
            registry.execute("send_flop_batch", "{\"mode\":\"ship_it\"}").startsWith("ERROR"),
        )
        // all_to_one tanpa to_address
        assertTrue(
            registry.execute("send_flop_batch", "{\"mode\":\"all_to_one\",\"amount\":1.0}").startsWith("ERROR"),
        )
        // batch_20 tanpa to_addresses
        assertTrue(
            registry.execute("send_flop_batch", "{\"mode\":\"batch_20\",\"amount\":1.0}").startsWith("ERROR"),
        )
        // amount tidak ada / <= 0 tanpa max_saldo
        assertTrue(
            registry.execute("send_flop_batch", "{\"mode\":\"one_to_many\",\"to_addresses\":\"a,b\"}")
                .startsWith("ERROR"),
        )
        assertTrue(
            registry.execute(
                "send_flop_batch",
                "{\"mode\":\"one_to_many\",\"to_addresses\":\"a,b\",\"amount\":0}",
            ).startsWith("ERROR"),
        )
        // tidak ada pemanggilan runSend untuk arg invalid
        coVerify(exactly = 0) { sendEngine.runSend(any(), any()) }
    }

    // ================= v1.14.4: set_ai_settings =================

    @Test
    fun `set_ai_settings menulis setter sesuai provider dan menyembunyikan secret`() = runBlocking {
        val res = registry.execute(
            "set_ai_settings",
            """{"provider":"openrouter","model":"deepseek/deepseek-chat","openrouter_key":"sk-rahasia","max_tool_steps":40}""",
        )
        coVerify(exactly = 1) { settings.setAiProvider("openrouter") }
        coVerify(exactly = 1) { settings.setAiOpenRouterModel("deepseek/deepseek-chat") }
        coVerify(exactly = 1) { settings.setAiOpenRouterKey("sk-rahasia") }
        coVerify(exactly = 1) { settings.setAiMaxToolSteps(30) }
        assertTrue(res.contains("provider=openrouter"))
        assertFalse("secret tidak boleh di-echo: $res", res.contains("sk-rahasia"))

        // model tanpa provider → field model provider aktif (default opencode)
        val res2 = registry.execute("set_ai_settings", """{"model":"qwen/qwen3-14b"}""")
        coVerify(exactly = 1) { settings.setAiOpenCodeModel("qwen/qwen3-14b") }
        assertTrue(res2.contains("model_opencode=qwen/qwen3-14b"))

        assertTrue(registry.execute("set_ai_settings", """{"provider":"chatgpt"}""").startsWith("ERROR"))
        assertTrue(registry.execute("set_ai_settings", "{}").startsWith("ERROR"))
    }

    // ================= v1.14.4: set_app_settings =================

    @Test
    fun `set_app_settings menulis setter yang ada`() = runBlocking {
        val res = registry.execute(
            "set_app_settings",
            """{"autorun":true,"miner_watch_enabled":false,"miner_auto_spend":false,"faucet_interval_sec":120}""",
        )
        coVerify(exactly = 1) { settings.setAutorun(true) }
        coVerify(exactly = 1) { settings.setMinerWatchEnabled(false) }
        coVerify(exactly = 1) { settings.setMinerAutoSpend(false) }
        coVerify(exactly = 1) { settings.setLoopIntervalSec(120) }
        assertTrue(res.contains("autorun=true"))
        assertTrue(res.contains("faucet_interval_sec=120"))
        assertTrue(registry.execute("set_app_settings", "{}").startsWith("ERROR"))
    }

    // ================= v1.14.4: get_task_progress =================

    @Test
    fun `get_task_progress melaporkan progres orchestrator dan worker`() = runBlocking {
        orchProgress.value = ManualTaskOrchestrator.TaskProgress(
            kind = ManualTaskOrchestrator.TaskKind.FAUCET,
            running = true,
            done = 2,
            total = 5,
            currentIndex = 3,
            statusLine = "Faucet wallet #3…",
            mode = ManualTaskOrchestrator.ExecMode.DIRECT_SERIAL,
            perWallet = listOf(
                ManualTaskOrchestrator.WalletProgress(
                    1, wallets[0].address, ManualTaskOrchestrator.WalletTaskStatus.OK,
                ),
            ),
        )
        manualState.value = ManualOps.ManualState(
            last = ManualOps.OpResult("refill", true, "Refill selesai: 3/3 wallet sukses"),
        )
        val res = registry.execute("get_task_progress", "{}")
        assertTrue(res.contains("FAUCET"))
        assertTrue(res.contains("2/5"))
        assertTrue(res.contains("DIRECT_SERIAL"))
        assertTrue(res.contains("Refill selesai"))
        assertTrue(res.contains("OK"))
        manualState.value = ManualOps.ManualState()
        orchProgress.value = null
    }

    @Test
    fun `get_task_progress idle bila belum ada task`() = runBlocking {
        val res = registry.execute("get_task_progress", "{}")
        assertTrue(res.contains("idle"))
        assertTrue(res.contains("IDLE"))
    }

    // ================= v1.14.4: get_proxy_status =================

    @Test
    fun `get_proxy_status melaporkan mode dan ip-guard`() = runBlocking {
        every { ipGuard.state } returns MutableStateFlow(
            IpGuard.GuardState(
                enabled = true,
                currentIp = "10.1.2.3",
                currentWallet = wallets[0].address,
                currentTask = "faucet",
                lastBlockedReason = "IP dipakai wallet lain",
            ),
        )
        val res = registry.execute("get_proxy_status", "{}")
        assertTrue(res.contains("PROXY AKTIF"))
        assertTrue(res.contains("10.1.2.3"))
        assertTrue(res.contains("faucet=ON"))
        assertTrue(res.contains("IP dipakai wallet lain"))
        assertTrue(res.contains("fase=IDLE"))

        coEvery { settings.snapshot() } returns AppSettings.Snapshot(useProxy = false)
        val res2 = registry.execute("get_proxy_status", "{}")
        assertTrue(res2.contains("direct (tanpa proxy)"))
    }

    // ================= v1.15: toggle tugas =================

    @Test
    fun `set_task_toggles menulis setter yang benar`() = runBlocking {
        val res = registry.execute(
            "set_task_toggles",
            """{"faucet":false,"buy_miner":false,"recovery":false}""",
        )
        assertTrue("hasil: $res", res.contains("faucet=OFF"))
        assertTrue("hasil: $res", res.contains("belanja=OFF"))
        assertTrue("hasil: $res", res.contains("recovery=OFF"))
        // setter Dashboard/Worker yang sama dipanggil (bukan field paralel)
        coVerify { settings.setTaskFaucetEnabled(false) }
        coVerify { settings.setTaskSpendEnabled(false) }
        coVerify { settings.setTaskRecoveryEnabled(false) }
    }

    @Test
    fun `set_task_toggles tanpa arg dikenal error`() = runBlocking {
        val res = registry.execute("set_task_toggles", "{}")
        assertTrue(res.startsWith("ERROR"))
        coVerify(exactly = 0) { settings.setTaskFaucetEnabled(any()) }
    }

    @Test
    fun `get_task_toggles menampilkan status toggle dan tugas berjalan`() = runBlocking {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(taskFaucetEnabled = false)
        manualState.value = ManualOps.ManualState(busyKind = "refill")
        val res = registry.execute("get_task_toggles", "{}")
        assertTrue("hasil: $res", res.contains("faucet: OFF"))
        assertTrue("hasil: $res", res.contains("belanja miner: ON"))
        assertTrue("hasil: $res", res.contains("sedang berjalan: refill"))
        manualState.value = ManualOps.ManualState()
    }

    @Test
    fun `get_task_progress memuat baris toggle tugas`() = runBlocking {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(taskSpendEnabled = false)
        val res = registry.execute("get_task_progress", "{}")
        assertTrue("hasil: $res", res.contains("toggle tugas"))
        assertTrue("hasil: $res", res.contains("buy=OFF"))
        assertTrue("hasil: $res", res.contains("faucet=ON"))
    }

    @Test
    fun `buy_miner_slot diblokir dengan pesan ramah bila toggle spend OFF`() = runBlocking {
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(taskSpendEnabled = false)
        val res = registry.execute("buy_miner_slot", """{"offer_id":"o-1"}""")
        assertTrue(res.startsWith("ERROR"))
        assertTrue("hasil: $res", res.contains("Belanja Miner"))
        // tidak ada offer di-fetch — gate sebelum jalur belanja
        coVerify(exactly = 0) { agent.fetchOffers(any()) }
    }
}
