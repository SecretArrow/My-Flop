package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E2E OpenRouterProvider vs MockWebServer sebagai openrouter.ai.
 *
 * Kontrak nyata (dibaca dari implementasi):
 * - constructor OpenRouterProvider(cfg: AppSettings.Snapshot, baseUrlOverride: String? = null)
 *   — apiKey = cfg.aiOpenRouterKey, model = cfg.aiOpenRouterModel;
 *   baseUrlOverride dipakai unit test untuk mengarah ke MockWebServer.
 * - health()/listModels() -> GET /models (data[].id/name).
 * - chat() -> POST /chat/completions dengan Authorization: Bearer <apiKey>;
 *   balasan: choices[0].message {content, tool_calls[{id, function{name, arguments}}]}.
 * - ToolCall(id, name, argsJson); AiChatResult(text, toolCalls, raw).
 */
class OpenRouterE2eTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun provider(): OpenRouterProvider = OpenRouterProvider(
        AppSettings.Snapshot(
            aiEnabled = true,
            aiProvider = "openrouter",
            aiOpenRouterKey = "sk-or-test",
            aiOpenRouterModel = "qwen/qwen3-14b",
        ),
        baseUrlOverride = baseUrl(),
    )

    private fun userMsg(text: String): AiChatMessage = AiChatMessage(role = "user", content = text)

    // ================= listModels / health =================

    @Test
    fun `listModels membaca katalog dari endpoint models`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"data":[{"id":"qwen/qwen3-14b","name":"Qwen3 14B"}]}"""))
        val models = provider().listModels().getOrDefault(emptyList())
        assertTrue("katalog memuat qwen/qwen3-14b", models.any { it.id == "qwen/qwen3-14b" })
        assertEquals("Qwen3 14B", models.first().name)
        assertEquals("openrouter", models.first().provider)

        val req = server.takeRequest()
        assertEquals("/models", req.path)
        assertEquals("GET", req.method)
        assertEquals("Bearer sk-or-test", req.getHeader("Authorization"))
    }

    @Test
    fun `health ok bila models 200`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"data":[{"id":"m1","name":"M1"}]}"""))
        assertTrue(provider().health().getOrDefault(false))
        server.takeRequest()
    }

    // ================= chat =================

    @Test
    fun `chat parsing teks dan tool_calls sekaligus`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"choices":[{"message":{"role":"assistant","content":"OK saya proses",""" +
                """"tool_calls":[{"id":"tc1","function":{"name":"get_status","arguments":"{}"}}]}}]}"""
        ))
        val res = provider()
            .chat(listOf(userMsg("cek status airdrop")), emptyList())
            .getOrNull()
        assertNotNull(res)
        assertEquals("OK saya proses", res!!.text)
        assertEquals(1, res.toolCalls.size)
        val tc = res.toolCalls.first()
        assertEquals("tc1", tc.id)
        assertEquals("get_status", tc.name)
        assertEquals("{}", tc.argsJson)

        val req = server.takeRequest()
        assertEquals("/chat/completions", req.path)
        assertEquals("POST", req.method)
        assertEquals("Bearer sk-or-test", req.getHeader("Authorization"))
        val body = req.body.readUtf8()
        assertTrue("body memuat id model", body.contains("qwen/qwen3-14b"))
        assertTrue("body memuat pesan user", body.contains("cek status airdrop"))
    }

    @Test
    fun `chat mengirim tools schema bila tersedia`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"choices":[{"message":{"role":"assistant","content":"oke"}}]}"""
        ))
        val tools = listOf(
            ToolSpec(
                name = "get_status",
                description = "cek status",
                parametersJsonSchema = """{"type":"object","properties":{}}""",
            )
        )
        val res = provider().chat(listOf(userMsg("cek")), tools).getOrNull()
        assertNotNull(res)
        assertEquals("oke", res!!.text)
        assertTrue(res.toolCalls.isEmpty())

        val body = server.takeRequest().body.readUtf8()
        assertTrue("body memuat definisi tools", body.contains("get_status"))
        assertTrue("tool_choice auto bila tools dikirim", body.contains("tool_choice"))
    }

    @Test
    fun `chat tanpa tool_calls menghasilkan daftar kosong`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"choices":[{"message":{"role":"assistant","content":"siap"}}]}"""
        ))
        val res = provider().chat(listOf(userMsg("halo")), emptyList()).getOrNull()
        assertNotNull(res)
        assertEquals("siap", res!!.text)
        assertTrue("toolCalls kosong bila tidak ada di respons", res.toolCalls.isEmpty())
        server.takeRequest()
    }

    @Test
    fun `chat gagal rapi bila api key kosong`() = runTest {
        val p = OpenRouterProvider(
            AppSettings.Snapshot(
                aiProvider = "openrouter",
                aiOpenRouterKey = "",
                aiOpenRouterModel = "qwen/qwen3-14b",
            ),
            baseUrlOverride = baseUrl(),
        )
        val res = p.chat(listOf(userMsg("halo")), emptyList())
        assertTrue(res.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `chat gagal rapi bila http 401`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"invalid key"}}"""))
        val res = provider().chat(listOf(userMsg("halo")), emptyList())
        assertTrue(res.isFailure)
        server.takeRequest()
    }

    @Test
    fun `factory memilih provider berdasar aiProvider`() {
        val cfgOpencode = AppSettings.Snapshot(aiProvider = "opencode", aiOpenCodeUrl = "http://localhost:1")
        assertTrue(
            "opencode -> OpenCodeServeProvider",
            AiProviderFactory.providerOf(cfgOpencode) is OpenCodeServeProvider,
        )
        val cfgOpenRouter = AppSettings.Snapshot(aiProvider = "openrouter", aiOpenRouterKey = "k")
        assertTrue(
            "openrouter -> OpenRouterProvider",
            AiProviderFactory.providerOf(cfgOpenRouter) is OpenRouterProvider,
        )
    }
}
