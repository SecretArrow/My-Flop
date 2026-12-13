package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Test OpenRouterProvider terhadap MockWebServer: /models, /chat/completions
 * (content + tool_calls), format messages (assistant tool_calls, role tool),
 * dan header Authorization Bearer.
 */
class OpenRouterProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var provider: OpenRouterProvider

    private val key = "sk-or-test"
    private val model = "test/model-x"

    private fun cfg() = AppSettings.Snapshot(
        aiProvider = "openrouter",
        aiOpenRouterKey = key,
        aiOpenRouterModel = model,
    )

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        provider = OpenRouterProvider(cfg(), baseUrlOverride = server.url("/api/v1").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ================= health & listModels =================

    @Test
    fun `health 200`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        assertTrue(provider.health().isSuccess)
        val req = server.takeRequest()
        assertEquals("Bearer $key", req.getHeader("Authorization"))
        assertEquals("/api/v1/models", req.path)
    }

    @Test
    fun `health gagal bila key kosong`() = runBlocking {
        val p = OpenRouterProvider(AppSettings.Snapshot(aiOpenRouterKey = ""))
        assertTrue(p.health().isFailure)
    }

    @Test
    fun `listModels parse data array`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {"data":[
                  {"id":"a/b","name":"Model A","context_length":128000},
                  {"id":"c/d"}
                ]}
                """.trimIndent(),
            ),
        )
        val models = provider.listModels().getOrThrow()
        assertEquals(2, models.size)
        assertEquals("a/b", models[0].id)
        assertEquals("Model A", models[0].name)
        assertEquals("openrouter", models[0].provider)
        assertEquals(128000L, models[0].contextWindow)
        assertEquals("c/d", models[1].id)
    }

    // ================= chat =================

    @Test
    fun `chat content saja`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"choices":[{"message":{"role":"assistant","content":"Halo! Semua baik."}}]}""",
            ),
        )
        val res = provider.chat(
            listOf(AiChatMessage("system", "sys"), AiChatMessage("user", "hai")),
            emptyList(),
        )
        assertTrue(res.isSuccess)
        assertEquals("Halo! Semua baik.", res.getOrNull()?.text)
        assertTrue(res.getOrNull()?.toolCalls.isNullOrEmpty())

        val req = server.takeRequest()
        assertEquals("/api/v1/chat/completions", req.path)
        assertEquals("Bearer $key", req.getHeader("Authorization"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(model, body["model"]!!.toString().trim('"'))
        val messages = body["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].jsonObject["role"]!!.toString().trim('"'))
        assertEquals("user", messages[1].jsonObject["role"]!!.toString().trim('"'))
    }

    @Test
    fun `chat dengan tool_calls diparse`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {"choices":[{"message":{"role":"assistant","content":null,
                  "tool_calls":[
                    {"id":"call_1","type":"function",
                     "function":{"name":"get_status","arguments":"{}"}},
                    {"id":"call_2","type":"function",
                     "function":{"name":"claim_faucet","arguments":"{\"wallet_address\":\"abc\"}"}}
                  ]}}]}
                """.trimIndent(),
            ),
        )
        val tools = listOf(
            ToolSpec("get_status", "status", """{"type":"object"}"""),
            ToolSpec("claim_faucet", "klaim", """{"type":"object"}"""),
        )
        val res = provider.chat(listOf(AiChatMessage("user", "cek status")), tools)
        val calls = res.getOrNull()?.toolCalls!!
        assertEquals(2, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("get_status", calls[0].name)
        assertEquals("{}", calls[0].argsJson)
        assertEquals("claim_faucet", calls[1].name)
        assertEquals("abc", Json.parseToJsonElement(calls[1].argsJson).jsonObject["wallet_address"]!!.toString().trim('"'))

        // verifikasi tools terkirim + tool_choice auto
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("auto", body["tool_choice"]!!.toString().trim('"'))
        val toolsArr = body["tools"]!!.jsonArray
        assertEquals(2, toolsArr.size)
        val fn = toolsArr[0].jsonObject["function"]!!.jsonObject
        assertEquals("get_status", fn["name"]!!.toString().trim('"'))
        assertEquals("object", fn["parameters"]!!.jsonObject["type"]!!.toString().trim('"'))
    }

    @Test
    fun `format messages assistant dengan tool_calls dan role tool`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"choices":[{"message":{"role":"assistant","content":"selesai"}}]}""",
            ),
        )
        provider.chat(
            listOf(
                AiChatMessage("system", "sys"),
                AiChatMessage("user", "klaim dong"),
                AiChatMessage(
                    "assistant", "",
                    toolCalls = listOf(ToolCall("call_9", "claim_faucet", "{}")),
                ),
                AiChatMessage("tool", "Klaim selesai: 1 sukses.", toolCallId = "call_9"),
            ),
            emptyList(),
        )
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val messages = body["messages"]!!.jsonArray
        assertEquals(4, messages.size)

        val assistant = messages[2].jsonObject
        val tc = assistant["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("call_9", tc["id"]!!.toString().trim('"'))
        assertEquals("function", tc["type"]!!.toString().trim('"'))
        assertEquals("claim_faucet", tc["function"]!!.jsonObject["name"]!!.toString().trim('"'))

        val tool = messages[3].jsonObject
        assertEquals("tool", tool["role"]!!.toString().trim('"'))
        assertEquals("call_9", tool["tool_call_id"]!!.toString().trim('"'))
        assertEquals("Klaim selesai: 1 sukses.", tool["content"]!!.toString().trim('"'))
    }

    @Test
    fun `chat gagal http 500`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        val res = provider.chat(listOf(AiChatMessage("user", "x")), emptyList())
        assertTrue(res.isFailure)
    }

    @Test
    fun `chat gagal bila model kosong`() = runBlocking {
        val p = OpenRouterProvider(AppSettings.Snapshot(aiOpenRouterKey = "k", aiOpenRouterModel = ""))
        assertTrue(p.chat(listOf(AiChatMessage("user", "x")), emptyList()).isFailure)
    }

    @Test
    fun `skema json invalid fallback object`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""),
        )
        provider.chat(
            listOf(AiChatMessage("user", "x")),
            listOf(ToolSpec("t", "d", "bukan json skema")),
        )
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val fn = body["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        assertEquals("object", fn["parameters"]!!.jsonObject["type"]!!.toString().trim('"'))
    }
}
