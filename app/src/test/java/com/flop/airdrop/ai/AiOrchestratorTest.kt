package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.FlopEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Test AiOrchestrator dengan FakeAiProvider (implement [AiProvider] di test):
 *  - path OpenRouter: tool loop — provider minta toolCalls sekali lalu teks;
 *    verifikasi aksi dieksekusi via registry (mockk), hasil tool dikirim
 *    kembali sebagai pesan role "tool", jawaban akhir muncul di UI state.
 *  - path OpenCode: provider mengembalikan teks berisi
 *    "[ACTION: get_status {}]" -> registry.execute dipanggil dan jawaban
 *    berisi hasil aksi.
 */
class AiOrchestratorTest {

    /** Provider scripted: daftar respons diambil berurutan. */
    private class FakeAiProvider(private val responses: List<AiChatResult>) : AiProvider {
        var chatCount = 0
        var lastMessages: List<AiChatMessage> = emptyList()
        var lastTools: List<ToolSpec> = emptyList()

        override suspend fun health(): Result<Boolean> = Result.success(true)
        override suspend fun listModels(): Result<List<AiModelInfo>> =
            Result.success(listOf(AiModelInfo("fake", "Fake", "test")))

        override suspend fun chat(
            messages: List<AiChatMessage>,
            tools: List<ToolSpec>,
        ): Result<AiChatResult> {
            chatCount++
            lastMessages = messages
            lastTools = tools
            val r = responses[(chatCount - 1).coerceAtMost(responses.size - 1)]
            return Result.success(r)
        }
    }

    private lateinit var scope: CoroutineScope

    @Before
    fun setup() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        unmockkObject(AiProviderFactory)
    }

    /** Settings mockk dengan snapshot aiEnabled + provider. */
    private fun mockSettings(provider: String): AppSettings {
        val s = mockk<AppSettings>(relaxed = true)
        coEvery { s.snapshot() } returns AppSettings.Snapshot(
            aiEnabled = true,
            aiProvider = provider,
            aiMaxToolSteps = 6,
        )
        return s
    }

    /** Engine mock dengan stub eksplisit yang dibutuhkan buildSystemPrompt. */
    private fun mockEngine(): FlopEngine {
        val e = mockk<FlopEngine>(relaxed = true)
        val store = mockk<com.flop.airdrop.data.JsonStore>(relaxed = true)
        coEvery { store.loadWallets() } returns mutableListOf()
        coEvery { store.loadBalances() } returns emptyMap()
        coEvery { store.loadRunState() } returns com.flop.airdrop.data.RunState()
        every { e.store } returns store

        val faucet = mockk<com.flop.airdrop.engine.FaucetEngine>(relaxed = true)
        every { faucet.status } returns MutableStateFlow(com.flop.airdrop.engine.FaucetEngine.Status.IDLE)
        every { e.faucet } returns faucet

        val mw = mockk<com.flop.airdrop.engine.MinerWatchEngine>(relaxed = true)
        every { mw.status } returns MutableStateFlow(
            com.flop.airdrop.engine.MinerWatchEngine.WatchStatus(
                running = false, miners = emptyList(), freeCount = 0,
                lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
                lastAutoSpendAt = null, lastAutoSpendInfo = null,
            ),
        )
        every { e.minerWatch } returns mw
        return e
    }

    /** Tunggu state orchestrator memenuhi predikat (Unconfined: send selesai sinkron). */
    private fun awaitState(
        orch: AiOrchestrator,
        pred: (AiUiState) -> Boolean,
    ): AiUiState = runBlocking {
        withTimeout(5000) {
            var st = orch.state.value
            while (!pred(st)) {
                st = orch.state.first { pred(it) }
            }
            st
        }
    }

    // ================= OpenRouter tool loop =================

    @Test
    fun `tool loop openrouter - aksi dieksekusi dan hasil dikirim kembali`() = runBlocking {
        val provider = FakeAiProvider(
            listOf(
                // putaran 1: model minta tool
                AiChatResult(
                    text = null,
                    toolCalls = listOf(ToolCall(id = "c1", name = "get_status", argsJson = "{}")),
                    raw = "r1",
                ),
                // putaran 2: jawaban akhir
                AiChatResult(text = "Sudah saya cek: worker IDLE.", toolCalls = emptyList(), raw = "r2"),
            ),
        )
        val settings = mockSettings("openrouter")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns listOf(
            ToolSpec("get_status", "status app", """{"type":"object"}"""),
        )
        val argsSlot = slot<String>()
        coEvery { registry.execute("get_status", any()) } answers {
            argsSlot.captured = secondArg()
            "STATUS: mode AUTOMATIC, worker IDLE"
        }

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("cek status app dong")

        val st = awaitState(orch) { !it.busy && it.messages.any { m -> m.role == "assistant" && m.text.contains("Sudah saya cek") } }

        // aksi dieksekusi persis sekali dengan args "{}"
        coVerify(exactly = 1) { registry.execute("get_status", "{}") }
        assertEquals("{}", argsSlot.captured)

        // pesan tool dikirim kembali ke provider pada putaran kedua
        assertEquals(2, provider.chatCount)
        val second = provider.lastMessages
        assertTrue(second.any { it.role == "assistant" && it.toolCalls.isNotEmpty() })
        val toolMsg = second.filter { it.role == "tool" }
        assertEquals(1, toolMsg.size)
        assertEquals("c1", toolMsg[0].toolCallId)
        assertEquals("STATUS: mode AUTOMATIC, worker IDLE", toolMsg[0].content)

        // tools diteruskan ke provider
        assertEquals(1, provider.lastTools.size)
        assertEquals("get_status", provider.lastTools[0].name)

        // UI state: lastActions terisi, user+assistant ada
        assertEquals(listOf("✓ get_status"), st.lastActions)
        assertTrue(st.messages.any { it.role == "user" && it.text == "cek status app dong" })
        assertTrue(st.error == null)
    }

    @Test
    fun `tool loop berhenti di max steps`() = runBlocking {
        // provider selalu minta tool — loop harus berhenti pada aiMaxToolSteps
        val provider = FakeAiProvider(
            listOf(
                AiChatResult(
                    null,
                    listOf(ToolCall("c", "get_status", "{}")),
                    "r",
                ),
            ),
        )
        val settings = mockSettings("openrouter")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns listOf(ToolSpec("get_status", "s", "{}"))
        coEvery { registry.execute(any(), any()) } returns "OK"

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("loop tanpa henti")

        val st = awaitState(orch) { !it.busy && it.messages.any { m -> m.role == "assistant" } }
        assertTrue(st.messages.last().text.contains("langkah"))
        // chat dipanggil maksimal = aiMaxToolSteps (6)
        assertTrue("chatCount=${provider.chatCount}", provider.chatCount <= 6)
        coVerify(atLeast = 1) { registry.execute(any(), any()) }
    }

    // ================= OpenCode path =================

    @Test
    fun `opencode path - parse ACTION dan eksekusi registry`() = runBlocking {
        val provider = FakeAiProvider(
            listOf(
                AiChatResult(
                    text = "Baik, saya cek dulu ya.\n[ACTION: get_status {}]\nSebentar.",
                    toolCalls = emptyList(),
                    raw = "r",
                ),
            ),
        )
        val settings = mockSettings("opencode")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns listOf(ToolSpec("get_status", "s", "{}"))
        coEvery { registry.execute("get_status", "{}") } returns "STATUS: 10 wallet, total 5.5 FLOP"

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("cek status")

        val st = awaitState(orch) { !it.busy && it.messages.any { m -> m.role == "assistant" && m.text.contains("STATUS") } }

        coVerify(exactly = 1) { registry.execute("get_status", "{}") }
        val finalMsg = st.messages.last { it.role == "assistant" }
        assertTrue("jawaban memuat hasil aksi: ${finalMsg.text}", finalMsg.text.contains("STATUS: 10 wallet"))
        assertTrue(finalMsg.text.contains("get_status"))
        assertEquals(listOf("✓ get_status"), st.lastActions)
        // opencode: tools list TIDAK dikirim ke provider
        assertTrue(provider.lastTools.isEmpty())
    }

    @Test
    fun `opencode path - ACTION dengan args json nested diparse benar`() = runBlocking {
        val provider = FakeAiProvider(
            listOf(
                AiChatResult(
                    text = "[ACTION: buy_miner_slot {\"offer_id\":\"o-9\",\"wallet_address\":\"5Grwva\"}]",
                    toolCalls = emptyList(),
                    raw = "r",
                ),
            ),
        )
        val settings = mockSettings("opencode")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns listOf(ToolSpec("buy_miner_slot", "s", "{}"))
        coEvery { registry.execute("buy_miner_slot", any()) } returns "Sesi BERHASIL"

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("beli slot o-9")

        awaitState(orch) { !it.busy && it.lastActions.isNotEmpty() }
        val argsSlot = slot<String>()
        coVerify { registry.execute(eq("buy_miner_slot"), capture(argsSlot)) }
        assertEquals("""{"offer_id":"o-9","wallet_address":"5Grwva"}""", argsSlot.captured)
    }

    @Test
    fun `opencode path - tanpa ACTION jawaban apa adanya`() = runBlocking {
        val provider = FakeAiProvider(
            listOf(AiChatResult("Halo! Ada yang bisa dibantu?", emptyList(), "r")),
        )
        val settings = mockSettings("opencode")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns emptyList()

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("hai")

        val st = awaitState(orch) { !it.busy && it.messages.any { m -> m.role == "assistant" } }
        coVerify(exactly = 0) { registry.execute(any(), any()) }
        assertEquals("Halo! Ada yang bisa dibantu?", st.messages.last().text)
    }

    // ================= Error & clear =================

    @Test
    fun `provider gagal - error state terisi`() = runBlocking {
        val provider = object : AiProvider {
            override suspend fun health(): Result<Boolean> = Result.success(true)
            override suspend fun listModels(): Result<List<AiModelInfo>> = Result.success(emptyList())
            override suspend fun chat(messages: List<AiChatMessage>, tools: List<ToolSpec>): Result<AiChatResult> =
                Result.failure(IllegalStateException("server mati"))
        }
        val settings = mockSettings("openrouter")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns emptyList()
        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("halo")

        val st = awaitState(orch) { !it.busy && it.error != null }
        assertTrue(st.error!!.contains("server mati"))
    }

    @Test
    fun `aiEnabled false - pesan penolakan tanpa panggil provider`() = runBlocking {
        val settings = mockk<AppSettings>(relaxed = true)
        coEvery { settings.snapshot() } returns AppSettings.Snapshot(aiEnabled = false)
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns emptyList()

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        orch.send("cek status")

        val st = awaitState(orch) { !it.busy && it.messages.any { m -> m.role == "assistant" } }
        assertTrue(st.messages.last().text.contains("belum diaktifkan"))
    }

    @Test
    fun `clear mengosongkan percakapan`() = runBlocking {
        val provider = FakeAiProvider(listOf(AiChatResult("oke", emptyList(), "r")))
        val settings = mockSettings("opencode")
        val registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.describeAll() } returns emptyList()

        val orch = AiOrchestrator(settings, mockEngine(), registry, scope)
        mockkObject(AiProviderFactory)
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns provider
        orch.send("hai")
        awaitState(orch) { !it.busy && it.messages.isNotEmpty() }
        orch.clear()
        val st = orch.state.value
        assertTrue(st.messages.isEmpty())
        assertTrue(st.lastActions.isEmpty())
        assertEquals(null, st.error)
    }
}
