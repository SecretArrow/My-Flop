package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Provider kedua: klien https://openrouter.ai/api/v1 (kompatibel OpenAI).
 *
 * chat() memakai function-calling penuh: body berisi `tools` (dari
 * [ToolSpec] registry) dan `tool_choice:"auto"`; balasan dapat berupa
 * `choices[0].message.content`, `tool_calls[{function:{name,arguments}}]`,
 * atau keduanya — semuanya diparse defensif dan dikembalikan via
 * [AiChatResult] untuk tool-loop AiOrchestrator.
 *
 * Format messages:
 *  - role system/user/assistant dikirim apa adanya;
 *  - assistant dengan toolCalls dikirim dengan array `tool_calls`
 *    [{id,type:"function",function:{name,arguments}}];
 *  - AiChatMessage role=="tool" dikirim {role:"tool", tool_call_id, content}.
 */
class OpenRouterProvider(
    private val cfg: AppSettings.Snapshot,
    /** Base URL override (dipakai unit test MockWebServer; default api resmi). */
    private val baseUrlOverride: String? = null,
) : AiProvider {

    private val baseUrl: String =
        (baseUrlOverride ?: "https://openrouter.ai/api/v1").trim().trimEnd('/')

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    // ================= HTTP =================

    private suspend fun post(path: String, body: String, timeoutSec: Long = 120): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            if (cfg.aiOpenRouterKey.isBlank()) return@withContext -1 to "API key OpenRouter kosong"
            val req = Request.Builder().url("$baseUrl$path")
                .header("Authorization", "Bearer ${cfg.aiOpenRouterKey}")
                .header("Content-Type", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            try {
                val oneShot = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(timeoutSec, TimeUnit.SECONDS)
                    .callTimeout(timeoutSec, TimeUnit.SECONDS)
                    .build()
                oneShot.newCall(req).execute().use { r ->
                    r.code to (r.body?.string() ?: "")
                }
            } catch (e: Exception) {
                -1 to (e.message ?: e.javaClass.simpleName)
            }
        }

    private suspend fun get(path: String, timeoutSec: Long = 30): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            if (cfg.aiOpenRouterKey.isBlank()) return@withContext -1 to "API key OpenRouter kosong"
            val req = Request.Builder().url("$baseUrl$path")
                .header("Authorization", "Bearer ${cfg.aiOpenRouterKey}")
                .get()
                .build()
            try {
                val oneShot = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(timeoutSec, TimeUnit.SECONDS)
                    .callTimeout(timeoutSec, TimeUnit.SECONDS)
                    .build()
                oneShot.newCall(req).execute().use { r ->
                    r.code to (r.body?.string() ?: "")
                }
            } catch (e: Exception) {
                -1 to (e.message ?: e.javaClass.simpleName)
            }
        }

    // ================= AiProvider =================

    override suspend fun health(): Result<Boolean> = withContext(Dispatchers.IO) {
        if (cfg.aiOpenRouterKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("API key OpenRouter kosong"))
        }
        try {
            val (code, body) = get("/models", timeoutSec = 15)
            if (code == 200) Result.success(true)
            else Result.failure(IllegalStateException("health /models http $code ${body.take(120)}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun listModels(): Result<List<AiModelInfo>> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = get("/models")
            if (code != 200) {
                return@withContext Result.failure(IllegalStateException("listModels http $code ${body.take(160)}"))
            }
            val models = try {
                val root = json.parseToJsonElement(body).jsonObject
                val arr = root["data"] as? JsonArray ?: return@withContext Result.failure(
                    IllegalStateException("listModels: format tidak dikenali")
                )
                arr.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val id = (o["id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                    val name = (o["name"] as? JsonPrimitive)?.content ?: id
                    val ctx = (o["context_length"] ?: o["contextWindow"]) as? JsonPrimitive
                    AiModelInfo(
                        id = id,
                        name = name,
                        provider = "openrouter",
                        contextWindow = ctx?.content?.toLongOrNull(),
                    )
                }
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
            if (models.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("listModels: data kosong"))
            }
            Result.success(models)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun chat(
        messages: List<AiChatMessage>,
        tools: List<ToolSpec>,
    ): Result<AiChatResult> = withContext(Dispatchers.IO) {
        if (cfg.aiOpenRouterModel.isBlank()) {
            return@withContext Result.failure(IllegalStateException("model OpenRouter belum dipilih"))
        }
        try {
            val body = buildJson {
                put("model", cfg.aiOpenRouterModel)
                put("messages", messages.toJsonArray())
                if (tools.isNotEmpty()) {
                    put("tools", tools.toToolsJsonArray())
                    put("tool_choice", "auto")
                }
            }
            val (code, respBody) = post("/chat/completions", body)
            if (code != 200) {
                return@withContext Result.failure(
                    IllegalStateException("chat http $code ${respBody.take(200)}")
                )
            }
            val msgObj = try {
                val root = json.parseToJsonElement(respBody).jsonObject
                val choices = root["choices"] as? JsonArray
                    ?: return@withContext Result.failure(
                        IllegalStateException("chat: choices tidak ada: ${respBody.take(160)}")
                    )
                (choices.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
                    ?: return@withContext Result.failure(
                        IllegalStateException("chat: message tidak ada: ${respBody.take(160)}")
                    )
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
            val content = when (val c = msgObj["content"]) {
                is JsonPrimitive -> c.content
                is JsonNull -> null
                else -> null
            }
            val toolCalls = parseToolCalls(msgObj["tool_calls"] as? JsonArray)
            if (content == null && toolCalls.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException("chat: balasan kosong tanpa tool_calls")
                )
            }
            Result.success(
                AiChatResult(
                    text = content?.takeIf { it.isNotBlank() },
                    toolCalls = toolCalls,
                    raw = respBody,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ================= Serialisasi messages/tools =================

    internal fun List<AiChatMessage>.toJsonArray(): JsonArray = buildJsonArray {
        for (m in this@toJsonArray) {
            when (m.role) {
                "tool" -> addJsonObject {
                    put("role", "tool")
                    put("tool_call_id", m.toolCallId ?: "")
                    put("content", m.content)
                }
                "assistant" -> addJsonObject {
                    put("role", "assistant")
                    put("content", m.content)
                    if (m.toolCalls.isNotEmpty()) {
                        put("tool_calls", buildJsonArray {
                            for (tc in m.toolCalls) {
                                addJsonObject {
                                    put("id", tc.id)
                                    put("type", "function")
                                    put("function", buildJsonObject {
                                        put("name", tc.name)
                                        put("arguments", tc.argsJson)
                                    })
                                }
                            }
                        })
                    }
                }
                else -> addJsonObject {
                    put("role", m.role)
                    put("content", m.content)
                }
            }
        }
    }

    internal fun List<ToolSpec>.toToolsJsonArray(): JsonArray = buildJsonArray {
        for (t in this@toToolsJsonArray) {
            addJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", t.name)
                    put("description", t.description)
                    put(
                        "parameters",
                        try {
                            json.parseToJsonElement(t.parametersJsonSchema)
                        } catch (e: Exception) {
                            // skema tak valid: fallback object kosong (masih boleh dipanggil)
                            buildJsonObject { put("type", "object") }
                        },
                    )
                })
            }
        }
    }

    /** Parse tool_calls respons: [{id, function:{name, arguments}}]. */
    internal fun parseToolCalls(arr: JsonArray?): List<ToolCall> {
        if (arr == null) return emptyList()
        val out = ArrayList<ToolCall>()
        for (el in arr) {
            val o = el as? JsonObject ?: continue
            val fn = o["function"] as? JsonObject ?: continue
            val name = (fn["name"] as? JsonPrimitive)?.content ?: continue
            val args = (fn["arguments"] as? JsonPrimitive)?.content ?: "{}"
            val id = (o["id"] as? JsonPrimitive)?.content ?: "call_${out.size}"
            out.add(ToolCall(id = id, name = name, argsJson = args))
        }
        return out
    }

    private fun buildJson(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        kotlinx.serialization.json.buildJsonObject(block).toString()
}
