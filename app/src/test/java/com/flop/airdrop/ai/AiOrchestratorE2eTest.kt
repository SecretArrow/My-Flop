package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.RunState
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.MinerWatchEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E2E AiOrchestrator full loop (tool path OpenRouter + ACTION path opencode)
 * dengan provider palsu yang diinjeksi via mockkObject(AiProviderFactory)
 * karena orchestrator membangun provider lewat factory dari snapshot.
 *
 * Kontrak nyata (dibaca dari implementasi):
 * - AiOrchestrator(settings, engine, registry, scope); val state: StateFlow<AiUiState>;
 *   send(text) non-blocking; clear(); AiUiState(messages: List<AiUiMessage>, busy, error, lastActions).
 * - Tool loop (aiProvider="openrouter"): chat -> toolCalls -> registry.execute(name, argsJson)
 *   -> pesan role "tool" -> chat ulang hingga jawaban teks.
 * - ACTION path (aiProvider="opencode"): chat sekali -> parse "[ACTION: nama {json}]"
 *   -> registry.execute -> hasil ditempel ke jawaban.
 * - System prompt dibangun dari engine.store/minerWatch/faucet (semua dimock).
 */
class AiOrchestratorE2eTest {

    /** Provider palsu dengan skrip jawaban berurutan. */
    private class FakeAiProvider(private val scripted: List<AiChatResult>) : AiProvider {
        var chatCalls = 0

        override suspend fun health(): Result<Boolean> = Result.success(true)

        override suspend fun listModels(): Result<List<AiModelInfo>> =
            Result.success(listOf(AiModelInfo(id = "fake-1", name = "Fake", provider = "fake")))

        override suspend fun chat(messages: List<AiChatMessage>, tools: List<ToolSpec>): Result<AiChatResult> {
            chatCalls++
            val idx = (chatCalls - 1).coerceAtMost(scripted.size - 1)
            return Result.success(scripted[idx])
        }
    }

    private lateinit var registry: AiActionRegistry
    private lateinit var engine: FlopEngine

    @Before
    fun setUp() {
        registry = mockk<AiActionRegistry>(relaxed = true)
        coEvery { registry.execute("get_status", any()) } returns "mode=automatic, wallets=3"
        every { registry.describeAll() } returns listOf(
            ToolSpec("get_status", "cek status app", """{"type":"object"}"""),
        )

        engine = mockk<FlopEngine>(relaxed = true)
        every { engine.store } returns mockk(relaxed = true) {
            every { loadWallets() } returns mutableListOf()
            every { loadBalances() } returns emptyMap()
            every { loadRunState() } returns RunState()
        }
        // StateFlow.status WAJIB stub eksplisit: relaxed mock menghasilkan Object
        // yang tidak bisa di-cast ke WatchStatus saat buildSystemPrompt membacanya.
        every { engine.minerWatch } returns mockk<MinerWatchEngine>(relaxed = true) {
            every { status } returns MutableStateFlow(
                MinerWatchEngine.WatchStatus(
                    running = false, miners = emptyList(), freeCount = 0,
                    lastSweepAt = 0, autoSpendCount = 0, autoSpendOkCount = 0,
                    lastAutoSpendAt = null, lastAutoSpendInfo = null,
                ),
            )
        }
        every { engine.faucet } returns mockk<FaucetEngine>(relaxed = true) {
            every { status } returns MutableStateFlow(FaucetEngine.Status.IDLE)
        }

        mockkObject(AiProviderFactory)
    }

    @After
    fun tearDown() {
        unmockkObject(AiProviderFactory)
    }

    private fun settings(provider: String): AppSettings = mockk<AppSettings>(relaxed = true).also {
        coEvery { it.snapshot() } returns AppSettings.Snapshot(
            aiEnabled = true,
            aiProvider = provider,
            aiMaxToolSteps = 4,
        )
    }

    private fun orchestrator(provider: String, scope: CoroutineScope): AiOrchestrator =
        AiOrchestrator(settings(provider), engine, registry, scope)

    // ================= Skenario 1: tool-call loop (openrouter) =================

    @Test
    fun `tool path menjalankan aksi lalu menjawab final`() = runTest {
        val fake = FakeAiProvider(
            listOf(
                AiChatResult(text = null, toolCalls = listOf(ToolCall(id = "tc1", name = "get_status", argsJson = "{}")), raw = ""),
                AiChatResult(text = "Selesai: mode=automatic, wallets=3", toolCalls = emptyList(), raw = ""),
            )
        )
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns fake

        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = orchestrator("openrouter", scope)

        orchestrator.send("cek status")
        advanceUntilIdle()

        coVerify(exactly = 1) { registry.execute("get_status", "{}") }
        assertTrue("provider minimal 2x chat (tool + final)", fake.chatCalls >= 2)

        val last = orchestrator.state.value.messages.lastOrNull()
        assertTrue("pesan terakhir harus terisi", last != null)
        assertTrue(
            "jawaban final memuat hasil tool; dapat: \"${last!!.text}\"",
            last.text.contains("Selesai"),
        )
        assertTrue("aksi tercatat di lastActions", orchestrator.state.value.lastActions.isNotEmpty())
        assertTrue("tidak ada error", orchestrator.state.value.error == null)
        assertTrue("tidak lagi busy", !orchestrator.state.value.busy)
    }

    // ================= Skenario 2: ACTION path (opencode) =================

    @Test
    fun `action path parse ACTION dan tempel hasil aksi`() = runTest {
        val fake = FakeAiProvider(
            listOf(
                AiChatResult(text = "Baik, saya cek. [ACTION: get_status {}]", toolCalls = emptyList(), raw = ""),
            )
        )
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns fake

        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = orchestrator("opencode", scope)

        orchestrator.send("cek status")
        advanceUntilIdle()

        coVerify(atLeast = 1) { registry.execute("get_status", any()) }
        val last = orchestrator.state.value.messages.lastOrNull()
        assertTrue(last != null)
        assertTrue(
            "jawaban final menempelkan hasil aksi; dapat: \"${last!!.text}\"",
            last.text.contains("mode=automatic"),
        )
        assertTrue("aksi get_status tercatat", orchestrator.state.value.lastActions.any { it.contains("get_status") })
    }

    // ================= Skenario pendukung =================

    @Test
    fun `send tanpa tool langsung menampilkan jawaban`() = runTest {
        val fake = FakeAiProvider(
            listOf(AiChatResult(text = "Halo, My Flop siap.", toolCalls = emptyList(), raw = ""))
        )
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns fake

        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = orchestrator("opencode", scope)

        orchestrator.send("halo")
        advanceUntilIdle()

        coVerify(exactly = 0) { registry.execute(any(), any()) }
        val last = orchestrator.state.value.messages.lastOrNull()
        assertTrue(last != null && last.text.contains("Halo, My Flop siap."))
    }

    @Test
    fun `aiEnabled false menolak send dengan pesan`() = runTest {
        val fake = FakeAiProvider(emptyList())
        coEvery { AiProviderFactory.providerOf(any(), any()) } returns fake

        val settingsOff = mockk<AppSettings>(relaxed = true).also {
            coEvery { it.snapshot() } returns AppSettings.Snapshot(aiEnabled = false)
        }
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = AiOrchestrator(settingsOff, engine, registry, scope)

        orchestrator.send("cek status")
        advanceUntilIdle()

        coVerify(exactly = 0) { registry.execute(any(), any()) }
        val last = orchestrator.state.value.messages.lastOrNull()
        assertTrue(last != null && last.text.contains("Settings"))
    }

    @Test
    fun `clear mengosongkan percakapan`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = orchestrator("opencode", scope)

        orchestrator.clear()
        assertTrue(orchestrator.state.value.messages.isEmpty())
        assertTrue(!orchestrator.state.value.busy)
    }

    @Test
    fun `parser ACTION membaca nested json dan beberapa direktif`() = runTest {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val orchestrator = orchestrator("opencode", scope)
        val parsed = orchestrator.parseActionDirectives(
            "A [ACTION: get_status {}] lalu [ACTION: set_autorun {\"enabled\":true, \"x\":{\"y\":1}}] selesai",
        )
        assertTrue("dua direktif terbaca; dapat: $parsed", parsed.size == 2)
        assertTrue(parsed[0].first == "get_status" && parsed[0].second == "{}")
        assertTrue(
            "nested JSON utuh; dapat: ${parsed[1].second}",
            parsed[1].first == "set_autorun" &&
                parsed[1].second.contains("\"enabled\"") &&
                parsed[1].second.contains("\"x\""),
        )
    }
}
