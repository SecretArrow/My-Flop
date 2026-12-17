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
 * v1.18 — MULTI-KEY + MODEL POLICY + AUTO-SWITCH:
 *  - [keyRing]: rotasi key (LRU) dengan auto-switch saat 401 (key mati),
 *    402/403 (saldo habis), 429 kuota harian (free-models-per-day). Pola
 *    error diverifikasi LIVE 2026-12-17.
 *  - [modelPolicy]: rantai kandidat model sesuai mode (manual/always_free/
 *    favorites); 429 "rate-limited upstream" / "Provider returned error"
 *    = model sibuk → lanjut model berikutnya, key tidak dihukum.
 *  - Retry maksimal: 3 putaran ganti key × kandidat model (hanya bila ring
 *    aktif & aiKeyAutoSwitch; mode legacy single-key = 1 putaran, perilaku
 *    lama — kompatibel unit test E2E).
 *
 * chat() memakai function-calling penuh: body berisi `tools` (dari
 * [ToolSpec] registry) dan `tool_choice:"auto"`; balasan dapat berupa
 * `choices[0].message.content`, `tool_calls[{function:{name,arguments}}]`,
 * atau keduanya — semuanya diparse defensif dan dikembalikan via
 * [AiChatResult] untuk tool-loop AiOrchestrator.
 */
class OpenRouterProvider(
    private val cfg: AppSettings.Snapshot,
    /** Base URL override (dipakai unit test MockWebServer; default api resmi). */
    private val baseUrlOverride: String? = null,
    /** v1.18: ring multi-key (null = perilaku lama single-key). */
    private val keyRing: OpenRouterKeyRing? = null,
    /** v1.18: policy model + fallback (null = model tunggal cfg). */
    private val modelPolicy: AiModelPolicy? = null,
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

    private suspend fun post(path: String, body: String, apiKey: String, timeoutSec: Long = 120): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url("$baseUrl$path")
                .header("Authorization", "Bearer $apiKey")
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

    private suspend fun get(path: String, apiKey: String, timeoutSec: Long = 30): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url("$baseUrl$path")
                .header("Authorization", "Bearer $apiKey")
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

    /** Kandidat key: ring LRU bila ada, else single-key lama. */
    private fun nextApiKey(): Pair<String, Int>? {
        if (keyRing != null) {
            val picked = keyRing.pick() ?: return null
            return picked.entry.key to picked.index
        }
        if (cfg.aiOpenRouterKey.isBlank()) return null
        return cfg.aiOpenRouterKey to -1
    }

    private fun reportKey(index: Int, code: Int, body: String?): OpenRouterKeyRing.ChatFailure {
        if (keyRing != null && index >= 0) return keyRing.report(index, code, body)
        return OpenRouterKeyRing.CompanionClassifiers.classify(code, body)
    }

    // ================= AiProvider =================

    override suspend fun health(): Result<Boolean> = withContext(Dispatchers.IO) {
        val key = cfg.aiOpenRouterKey.ifBlank {
            keyRing?.let { ring ->
                ring.syncEntries(cfg)
                ring.pick()?.entry?.key
            } ?: ""
        }
        if (key.isBlank()) {
            return@withContext Result.failure(IllegalStateException("API key OpenRouter kosong"))
        }
        try {
            val (code, body) = get("/models", key, timeoutSec = 15)
            if (code == 200) Result.success(true)
            else Result.failure(IllegalStateException("health /models http $code ${body.take(120)}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun listModels(): Result<List<AiModelInfo>> = withContext(Dispatchers.IO) {
        try {
            val key = cfg.aiOpenRouterKey.ifBlank {
                keyRing?.let { ring ->
                    ring.syncEntries(cfg)
                    ring.pick()?.entry?.key
                } ?: ""
            }
            val (code, body) = get("/models", key)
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
        // v1.18: rantai kandidat model (policy) × rotasi key.
        val candidates: List<String> = if (modelPolicy != null) {
            modelPolicy.candidateChain(cfg).ifEmpty {
                listOf(cfg.aiOpenRouterModel).filter { it.isNotBlank() }
            }
        } else {
            if (cfg.aiOpenRouterModel.isBlank()) {
                return@withContext Result.failure(IllegalStateException("model OpenRouter belum dipilih"))
            }
            listOf(cfg.aiOpenRouterModel)
        }
        if (candidates.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("model OpenRouter belum dipilih"))
        }

        // v1.18: round = kombinasi key×model. Tanpa ring (legacy single-key)
        // TIDAK ada key lain utk switch — maksimal 1 round; key-failure
        // langsung gagal (perilaku lama, kompatibel test E2E 401).
        val maxRounds = if (keyRing != null && cfg.aiKeyAutoSwitch) 3 else 1
        var lastError = "tidak ada percobaan"
        var triedModels = 0

        for (round in 0 until maxRounds) {
            val apiKeyPair = nextApiKey()
                ?: return@withContext Result.failure(IllegalStateException("semua API key tidak siap — cek Settings AI"))
            val (apiKey, keyIndex) = apiKeyPair

            for (modelId in candidates) {
                triedModels++
                val body = buildJson {
                    put("model", modelId)
                    put("messages", messages.toJsonArray())
                    if (tools.isNotEmpty()) {
                        put("tools", tools.toToolsJsonArray())
                        put("tool_choice", "auto")
                    }
                }
                val (code, respBody) = post("/chat/completions", body, apiKey)
                if (code == 200) {
                    val parsed = parseChatOk(respBody)
                    if (parsed != null) {
                        modelPolicy?.clearBusy(modelId)
                        return@withContext Result.success(parsed)
                    }
                    lastError = "chat 200 tapi format balasan aneh: ${respBody.take(120)}"
                } else {
                    val failure = reportKey(keyIndex, code, respBody)
                    when (failure) {
                        OpenRouterKeyRing.ChatFailure.NONE,
                        OpenRouterKeyRing.ChatFailure.OTHER -> {
                            lastError = "chat http $code ${respBody.take(160)}"
                        }
                        OpenRouterKeyRing.ChatFailure.MODEL_BUSY -> {
                            modelPolicy?.markBusy(modelId)
                            lastError = "model $modelId sibuk (429 upstream) — coba model lain"
                        }
                        OpenRouterKeyRing.ChatFailure.KEY_INVALID,
                        OpenRouterKeyRing.ChatFailure.KEY_NO_CREDIT,
                        OpenRouterKeyRing.ChatFailure.KEY_DAILY_QUOTA -> {
                            // key ini tidak bisa — ganti key (round berikutnya)
                            lastError = "key #${keyIndex + 1} ${failure.name.lowercase()} — switch key"
                            break // keluar loop model → round berikutnya pakai key lain
                        }
                    }
                    if (failure == OpenRouterKeyRing.ChatFailure.MODEL_BUSY) continue // model lain
                }
            }
            if (!cfg.aiKeyAutoSwitch) break
        }
        Result.failure(IllegalStateException("chat gagal setelah $triedModels percobaan model — $lastError"))
    }

    /** Parse balasan 200 → AiChatResult (null bila format tak dikenali). */
    private fun parseChatOk(respBody: String): AiChatResult? {
        val msgObj = try {
            val root = json.parseToJsonElement(respBody).jsonObject
            val choices = root["choices"] as? JsonArray ?: return null
            (choices.firstOrNull() as? JsonObject)?.get("message") as? JsonObject ?: return null
        } catch (e: Exception) {
            return null
        }
        val content = when (val c = msgObj["content"]) {
            is JsonPrimitive -> c.content
            is JsonNull -> null
            else -> null
        }
        val toolCalls = parseToolCalls(msgObj["tool_calls"] as? JsonArray)
        if ((content == null || content.isBlank()) && toolCalls.isEmpty()) return null
        return AiChatResult(
            text = content?.takeIf { it.isNotBlank() },
            toolCalls = toolCalls,
            raw = respBody,
        )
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
