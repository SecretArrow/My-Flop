package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Test OpenCodeServeProvider terhadap MockWebServer: alur multi-langkah
 * (session -> model -> prompt -> wait -> message), parsing model & pesan,
 * serta header Authorization Bearer (retry X-API-Key saat 401).
 */
class OpenCodeServeProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var provider: OpenCodeServeProvider

    private val password = "secret-token"

    private fun cfg(url: String = server.url("/").toString().trimEnd('/')) =
        AppSettings.Snapshot(
            aiProvider = "opencode",
            aiOpenCodeUrl = url,
            aiOpenCodePassword = password,
            aiOpenCodeModel = "test-model-1",
        )

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        provider = OpenCodeServeProvider(cfg())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recordedPath(index: Int): String =
        server.takeRequest().path ?: ""

    // ================= health =================

    @Test
    fun `health 200 dengan bearer token`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"version":"1.0.0"}"""))
        val res = provider.health()
        assertTrue(res.isSuccess)
        assertEquals(true, res.getOrNull())

        val req = server.takeRequest()
        assertEquals("Bearer $password", req.getHeader("Authorization"))
        assertEquals("/api/info", req.path)
    }

    @Test
    fun `health non-200 gagal`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
        val res = provider.health()
        assertTrue(res.isFailure)
    }

    // ================= listModels =================

    @Test
    fun `listModels parse id modelID providerID defensif`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"modelID":"test-model-1","providerID":"anthropic","name":"Claude"},
                  {"id":"test-model-2","provider_id":"openai"},
                  {"bogus":"ignored"},
                  "bukan-object"
                ]
                """.trimIndent(),
            ),
        )
        val models = provider.listModels().getOrThrow()
        assertEquals(2, models.size)
        assertEquals("test-model-1", models[0].id)
        assertEquals("Claude", models[0].name)
        assertEquals("anthropic", models[0].provider)
        assertEquals("test-model-2", models[1].id)
        assertEquals("/api/model", recordedPath(0))
    }

    @Test
    fun `listModels envelope data`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[{"modelID":"m-1","providerID":"p","contextWindow":200000}]}""",
            ),
        )
        val models = provider.listModels().getOrThrow()
        assertEquals(1, models.size)
        assertEquals(200000L, models[0].contextWindow)
    }

    // ================= chat multi-langkah =================

    @Test
    fun `chat alur session model prompt wait message`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"data":{"id":"sess_123","title":"My Flop Assistant"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(204)) // set model
        server.enqueue(
            MockResponse().setBody("""{"data":{"messageID":"m1"}}"""), // prompt queued
        )
        server.enqueue(MockResponse().setResponseCode(204)) // wait selesai
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"id":"m1","type":"user","role":"user","parts":[{"type":"text","text":"hai"}]},
                  {"id":"m2","type":"assistant","role":"assistant",
                   "info":{"role":"assistant"},
                   "parts":[{"type":"text","text":"Status OK. "},{"type":"text","text":"Semua baik."}]}
                ]
                """.trimIndent(),
            ),
        )

        val res = provider.chat(
            listOf(
                AiChatMessage("system", "Kamu asisten My Flop."),
                AiChatMessage("user", "hai, apa kabar app?"),
            ),
            emptyList(),
        )

        assertTrue(res.isSuccess)
        assertEquals("Status OK. Semua baik.", res.getOrNull()?.text)
        assertTrue(res.getOrNull()?.toolCalls.isNullOrEmpty())

        // verifikasi urutan path
        assertEquals("/api/session", recordedPath(0))
        val modelReq = server.takeRequest()
        assertEquals("/api/session/sess_123/model", modelReq.path)
        val modelBody = modelReq.body.readUtf8()
        assertTrue("model terkirim: $modelBody", modelBody.contains("test-model-1"))
        val promptReq = server.takeRequest()
        assertEquals("/api/session/sess_123/prompt", promptReq.path)
        val promptBody = promptReq.body.readUtf8()
        assertTrue("system text masuk prompt", promptBody.contains("Kamu asisten My Flop."))
        assertTrue("pesan user masuk prompt", promptBody.contains("hai, apa kabar app?"))
        assertEquals("POST", promptReq.method)
        assertEquals("/api/experimental/session/sess_123/wait", recordedPath(0))
        assertEquals("/api/session/sess_123/message?limit=50&order=asc", recordedPath(0))
    }

    @Test
    fun `chat ambil pesan assistant terakhir dari banyak`() = runBlocking {
        provider = OpenCodeServeProvider(cfg().copy(aiOpenCodeModel = ""))
        server.enqueue(MockResponse().setBody("""{"id":"sess_9"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"m0"}"""))
        server.enqueue(MockResponse().setResponseCode(204)) // wait
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"type":"assistant","role":"assistant","parts":[{"text":"jawaban lama"}]},
                  {"type":"assistant","role":"assistant","parts":[{"text":"jawaban TERAKHIR"}]}
                ]
                """.trimIndent(),
            ),
        )
        val res = provider.chat(listOf(AiChatMessage("user", "tanya")), emptyList())
        assertEquals("jawaban TERAKHIR", res.getOrNull()?.text)
    }

    @Test
    fun `chat gagal bila tidak ada balasan assistant`() = runBlocking {
        provider = OpenCodeServeProvider(cfg().copy(aiOpenCodeModel = ""))
        server.enqueue(MockResponse().setBody("""{"id":"sess_x"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"m0"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(
            MockResponse().setBody("""[{"type":"user","role":"user","parts":[{"text":"echo"}]}]"""),
        )
        val res = provider.chat(listOf(AiChatMessage("user", "tanya")), emptyList())
        assertTrue(res.isFailure)
    }

    // ================= auth retry =================

    @Test
    fun `401 bearer retry dengan x-api-key`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        server.enqueue(MockResponse().setBody("""{"version":"1.0.0"}"""))

        val res = provider.health()
        assertTrue(res.isSuccess)

        val first = server.takeRequest()
        assertEquals("Bearer $password", first.getHeader("Authorization"))
        val second = server.takeRequest()
        assertNullBearer(second)
        assertEquals(password, second.getHeader("X-API-Key"))
    }

    private fun assertNullBearer(req: okhttp3.mockwebserver.RecordedRequest) {
        assertEquals(null, req.getHeader("Authorization"))
    }

    @Test
    fun `health gagal bila url kosong`() = runBlocking {
        val p = OpenCodeServeProvider(AppSettings.Snapshot(aiOpenCodeUrl = ""))
        assertTrue(p.health().isFailure)
        assertTrue(p.listModels().isFailure)
        assertTrue(
            p.chat(listOf(AiChatMessage("user", "hi")), emptyList()).isFailure,
        )
    }

    // ================= buildPromptText =================

    @Test
    fun `buildPromptText menaruh system di depan dan user terakhir di akhir`() {
        val text = provider.buildPromptText(
            listOf(
                AiChatMessage("system", "S:identitas"),
                AiChatMessage("user", "u1"),
                AiChatMessage("assistant", "a1"),
                AiChatMessage("user", "u2 terakhir"),
            ),
        )
        assertTrue(text.startsWith("[INSTRUKSI SISTEM APP"))
        assertTrue(text.contains("S:identitas"))
        assertTrue(text.contains("[riwayat] Pengguna: u1"))
        assertTrue(text.contains("[riwayat] Asisten: a1"))
        assertTrue(text.endsWith("u2 terakhir"))
    }
}
