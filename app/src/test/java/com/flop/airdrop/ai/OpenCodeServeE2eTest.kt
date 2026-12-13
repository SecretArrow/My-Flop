package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E2E OpenCodeServeProvider vs MockWebServer yang berperan sebagai `opencode serve`.
 *
 * Kontrak nyata (dibaca dari implementasi):
 * - constructor OpenCodeServeProvider(cfg: AppSettings.Snapshot) —
 *   baseUrl = cfg.aiOpenCodeUrl, password = cfg.aiOpenCodePassword, model = cfg.aiOpenCodeModel.
 * - health() -> GET /api/info (200 = true).
 * - listModels() -> GET /api/model (array {modelID, providerID, name} dibaca longgar).
 * - chat() -> POST /api/session -> POST /api/session/{id}/model (bila model terisi)
 *   -> POST /api/session/{id}/prompt -> POST /api/experimental/session/{id}/wait
 *   (loop hingga 204) -> GET /api/session/{id}/message -> teks assistant TERAKHIR.
 * - Auth: `Authorization: Bearer <password>` bila password terisi (tanpa password = tanpa header).
 */
class OpenCodeServeE2eTest {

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

    private fun provider(
        password: String = "testpass",
        model: String = "gpt-41",
    ): OpenCodeServeProvider = OpenCodeServeProvider(
        AppSettings.Snapshot(
            aiEnabled = true,
            aiProvider = "opencode",
            aiOpenCodeUrl = baseUrl(),
            aiOpenCodePassword = password,
            aiOpenCodeModel = model,
        )
    )

    private fun userMsg(text: String): AiChatMessage = AiChatMessage(role = "user", content = text)

    /** Satu siklus chat penuh: 4 respons (session, set model, prompt, wait) + message list. */
    private fun enqueueChatResponses() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"sess-123"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"msg-1"}"""))
        server.enqueue(MockResponse().setResponseCode(204)) // wait selesai langsung
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"items":[""" +
                """{"id":"m1","role":"user","text":"halo"},""" +
                """{"id":"m2","role":"assistant","text":"Halo! Saya siap membantu mengoperasikan My Flop."}]}"""
        ))
    }

    // ================= health =================

    @Test
    fun `health ok bila api info 200`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"name":"opencode","version":"x"}"""))
        val ok = provider().health().getOrDefault(false)
        assertTrue(ok)
        val req = server.takeRequest()
        assertEquals("/api/info", req.path)
        assertEquals("Bearer testpass", req.getHeader("Authorization"))
    }

    @Test
    fun `health gagal bila api info 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        val res = provider().health()
        assertTrue(res.isFailure)
        server.takeRequest()
    }

    @Test
    fun `tanpa password request tanpa header Authorization`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"name":"opencode"}"""))
        assertTrue(provider(password = "").health().getOrDefault(false))
        val req = server.takeRequest()
        assertNull(req.getHeader("Authorization"))
    }

    // ================= listModels =================

    @Test
    fun `listModels membaca modelID dari api model`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""[{"modelID":"gpt-41","providerID":"openai","name":"GPT-41"}]"""))
        val models = provider().listModels().getOrDefault(emptyList())
        assertTrue("katalog memuat gpt-41", models.any { it.id == "gpt-41" })
        val first = models.first()
        assertEquals("GPT-41", first.name)
        assertEquals("openai", first.provider)
        val req = server.takeRequest()
        assertEquals("/api/model", req.path)
        assertEquals("Bearer testpass", req.getHeader("Authorization"))
    }

    // ================= chat full cycle =================

    @Test
    fun `chat siklus penuh dan balasan assistant terakhir`() = runTest {
        enqueueChatResponses()
        val res = provider().chat(listOf(userMsg("halo")), emptyList()).getOrNull()
        assertNotNull(res)
        assertEquals(
            "Halo! Saya siap membantu mengoperasikan My Flop.",
            res!!.text,
        )
        assertTrue("provider opencode tidak menghasilkan tool calls", res.toolCalls.isEmpty())

        val session = server.takeRequest()
        assertEquals("/api/session", session.path)
        assertEquals("POST", session.method)
        assertEquals("Bearer testpass", session.getHeader("Authorization"))

        val setModel = server.takeRequest()
        assertEquals("/api/session/sess-123/model", setModel.path)
        assertTrue("body set model memuat modelID", setModel.body.readUtf8().contains("gpt-41"))

        val prompt = server.takeRequest()
        assertEquals("/api/session/sess-123/prompt", prompt.path)
        assertTrue("body prompt memuat teks user", prompt.body.readUtf8().contains("halo"))

        val wait = server.takeRequest()
        assertEquals("/api/experimental/session/sess-123/wait", wait.path)
        assertEquals("Bearer testpass", wait.getHeader("Authorization"))

        val message = server.takeRequest()
        assertTrue(
            "baca pesan memakai endpoint message",
            message.path!!.startsWith("/api/session/sess-123/message"),
        )
        assertEquals("GET", message.method)
    }

    @Test
    fun `chat tanpa model terisi melewati set model`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"sess-456"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"msg-2"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """[{"id":"m1","role":"assistant","parts":[{"type":"text","text":"siap membantu"}]}]"""
        ))

        val res = provider(model = "").chat(listOf(userMsg("halo")), emptyList()).getOrNull()
        assertNotNull(res)
        assertEquals("siap membantu", res!!.text)

        val session = server.takeRequest()
        assertEquals("/api/session", session.path)
        val prompt = server.takeRequest() // request kedua langsung prompt — tanpa set model
        assertEquals("/api/session/sess-456/prompt", prompt.path)
    }

    @Test
    fun `chat gagal rapi bila session ditolak`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"internal"}"""))
        val res = provider().chat(listOf(userMsg("halo")), emptyList())
        assertTrue("error dikembalikan lewat Result.failure, bukan exception", res.isFailure)
        server.takeRequest()
    }

    @Test
    fun `chat gagal bila tidak ada pesan assistant`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"sess-1"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"msg-9"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"items":[{"id":"m1","role":"user","text":"halo"}]}"""
        ))
        val res = provider().chat(listOf(userMsg("halo")), emptyList())
        assertTrue(res.isFailure)
    }
}
