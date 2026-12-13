package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Provider UTAMA: klien OkHttp untuk server agent lokal `opencode serve`
 * (https://opencode.ai/docs/server) berjalan di perangkat/komputer pengguna
 * (contoh: http://192.168.1.5:4096).
 *
 * opencode serve = server agent penuh: ia menjalankan agent-nya sendiri
 * (LLM + tools milik opencode). Karena itu app TIDAK memakai function-calling
 * API untuk provider ini — [chat] hanya mengirim instruksi bahasa alami dan
 * menunggu jawaban. Aksi app dipicu lewat konvensi teks yang disisipkan
 * orchestrator pada system text: model diminta membalas dengan baris
 * `[ACTION: nama_aksi {json args}]`; AiOrchestrator mem-parse balasan,
 * mengeksekusi aksi via AiActionRegistry, lalu melaporkan hasilnya pada
 * putaran percakapan berikutnya. Ini integrasi penuh yang mungkin tanpa
 * function-calling API.
 *
 * Alur [chat] (multi-langkah):
 *  1. POST /api/session  {title:"My Flop Assistant"} -> sessionID (idempotent).
 *  2. POST /api/session/{id}/model {modelID} bila cfg.aiOpenCodeModel terisi.
 *  3. POST /api/session/{id}/prompt {text} -> pesan user masuk antrian agent.
 *     System prompt app (identitas + status real-time + daftar aksi) dikirim
 *     sebagai bagian pertama text dengan penanda jelas; riwayat ringkas
 *     ditambahkan sebagai konteks.
 *  4. POST /api/experimental/session/{id}/wait (poll hingga 204, timeout 120s).
 *  5. GET  /api/session/{id}/message?limit=50&order=asc -> ambil pesan
 *     assistant TERAKHIR (concat semua text parts).
 *
 * Autentikasi: `Authorization: Bearer <password>` bila password diisi
 * (dokumentasi opencode menyebut session token pairing dipakai sebagai
 * password); bila 401 terdeteksi, retry sekali dengan header `X-API-Key`.
 * Token pairing disimpan in-memory bila flow pairing dipakai nanti.
 */
class OpenCodeServeProvider(private val cfg: AppSettings.Snapshot) : AiProvider {

    /** Base URL tanpa trailing slash (mis. http://192.168.1.5:4096). */
    private val baseUrl: String = cfg.aiOpenCodeUrl.trim().trimEnd('/')

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Client dasar: connect 15s, read/call 120s; per-request timeout via newBuilder (shared pool). */
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    private fun clientFor(timeoutSec: Long): OkHttpClient =
        baseClient.newBuilder()
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(timeoutSec, TimeUnit.SECONDS)
            .build()

    /** Header auth yang dicoba, urutan preferensi: Bearer lalu X-API-Key. */
    private var useApiKeyHeader: Boolean = false

    /** Session token pairing (in-memory) bila flow /auth/connect dipakai. */
    private var pairedToken: String? = null

    private val password: String?
        get() = pairedToken ?: cfg.aiOpenCodePassword.takeIf { it.isNotEmpty() }

    // ================= HTTP dasar =================

    private suspend fun call(
        method: String,
        path: String,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutSec: Long = 120,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) return@withContext -1 to "AI: aiOpenCodeUrl kosong"
        val builder = Request.Builder().url("$baseUrl$path")
        password?.let { pw ->
            if (useApiKeyHeader) builder.header("X-API-Key", pw)
            else builder.header("Authorization", "Bearer $pw")
        }
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        val media = "application/json".toMediaType()
        builder.method(
            method,
            when {
                body != null -> body.toRequestBody(media)
                method == "POST" || method == "PUT" || method == "PATCH" ->
                    ByteArray(0).toRequestBody(media)
                else -> null
            },
        )
        // callTimeout per-request: wait memakai polling bertahap, request lain singkat
        try {
            clientFor(timeoutSec).newCall(builder.build()).execute().use { r ->
                r.code to (r.body?.string() ?: "")
            }
        } catch (e: Exception) {
            -1 to (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Request dengan retry auth: bila respons 401 dan belum memakai X-API-Key,
     * ulangi sekali dengan header X-API-Key (beberapa build opencode memakai
     * key header alih-alih Bearer).
     */
    private suspend fun callWithAuthRetry(
        method: String,
        path: String,
        body: String? = null,
        timeoutSec: Long = 120,
    ): Pair<Int, String> {
        var res = call(method, path, body, timeoutSec = timeoutSec)
        if (res.first == 401 && password != null && !useApiKeyHeader) {
            LogHub.net("AI opencode: 401 Bearer — coba header X-API-Key")
            useApiKeyHeader = true
            res = call(method, path, body, timeoutSec = timeoutSec)
        }
        return res
    }

    // ================= AiProvider =================

    override suspend fun health(): Result<Boolean> = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) return@withContext Result.failure(IllegalStateException("aiOpenCodeUrl kosong"))
        try {
            val (code, body) = callWithAuthRetry("GET", "/api/info", timeoutSec = 15)
            if (code == 200) Result.success(true)
            else Result.failure(IllegalStateException("health /api/info http $code ${body.take(120)}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun listModels(): Result<List<AiModelInfo>> = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) return@withContext Result.failure(IllegalStateException("aiOpenCodeUrl kosong"))
        try {
            val (code, body) = callWithAuthRetry("GET", "/api/model", timeoutSec = 30)
            if (code != 200) {
                return@withContext Result.failure(IllegalStateException("listModels http $code ${body.take(160)}"))
            }
            val models = parseModels(body)
            if (models.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("listModels: tidak ada model terbaca"))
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
        if (baseUrl.isBlank()) return@withContext Result.failure(IllegalStateException("aiOpenCodeUrl kosong"))
        if (messages.isEmpty()) return@withContext Result.failure(IllegalStateException("chat: pesan kosong"))
        try {
            // 1) buat/join session
            val (codeCreate, bodyCreate) =
                callWithAuthRetry("POST", "/api/session", """{"title":"My Flop Assistant"}""")
            if (codeCreate != 200) {
                return@withContext Result.failure(
                    IllegalStateException("buat session http $codeCreate ${bodyCreate.take(160)}")
                )
            }
            val sessionId = extractSessionId(bodyCreate)
                ?: return@withContext Result.failure(
                    IllegalStateException("session id tidak ditemukan: ${bodyCreate.take(160)}")
                )

            // 2) pilih model bila dikonfigurasi (sebelum prompt, sesuai kontrak API)
            val model = cfg.aiOpenCodeModel.trim()
            if (model.isNotEmpty()) {
                val (codeModel, bodyModel) = callWithAuthRetry(
                    "POST", "/api/session/$sessionId/model",
                    """{"modelID":"${escape(model)}"}""",
                )
                // 204 sukses tanpa body; 404/409 hanya di-log, prompt tetap lanjut
                if (codeModel != 204 && codeModel != 200) {
                    LogHub.warn("AI opencode: set model '$model' http $codeModel — pakai default session")
                }
            }

            // 3) kirim prompt: system text + riwayat ringkas + pesan user terakhir
            val promptText = buildPromptText(messages)
            val (codePrompt, bodyPrompt) = callWithAuthRetry(
                "POST", "/api/session/$sessionId/prompt",
                """{"text":${JsonPrimitive(promptText)}}""",
            )
            if (codePrompt != 200) {
                return@withContext Result.failure(
                    IllegalStateException("prompt http $codePrompt ${bodyPrompt.take(160)}")
                )
            }

            // 4) tunggu agent selesai: POST wait hingga 204 (timeout 120s total)
            val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
            while (true) {
                val (codeWait, bodyWait) = callWithAuthRetry(
                    "POST", "/api/experimental/session/$sessionId/wait",
                    timeoutSec = 30,
                )
                when {
                    codeWait == 204 || codeWait == 200 -> break
                    codeWait == 404 || codeWait == 409 -> {
                        // beberapa build: wait belum tersedia / konflik state; lanjut baca pesan
                        LogHub.warn("AI opencode: wait http $codeWait — lanjut baca pesan")
                        break
                    }
                    codeWait == -1 && System.currentTimeMillis() < deadline -> delay(1000)
                    System.currentTimeMillis() >= deadline -> {
                        LogHub.warn("AI opencode: wait timeout 120s — baca pesan apa adanya")
                        break
                    }
                    else -> delay(1000)
                }
            }

            // 5) ambil pesan assistant TERAKHIR
            val (codeMsg, bodyMsg) = callWithAuthRetry(
                "GET", "/api/session/$sessionId/message?limit=50&order=asc", timeoutSec = 30,
            )
            if (codeMsg != 200) {
                return@withContext Result.failure(
                    IllegalStateException("baca pesan http $codeMsg ${bodyMsg.take(160)}")
                )
            }
            val reply = extractLastAssistantText(bodyMsg)
                ?: return@withContext Result.failure(
                    IllegalStateException("tidak ada balasan assistant: ${bodyMsg.take(160)}")
                )
            Result.success(AiChatResult(text = reply, toolCalls = emptyList(), raw = reply))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ================= Helper prompt =================

    /**
     * Gabungkan daftar pesan jadi satu text prompt untuk opencode:
     * system text (identitas/status/aksi) di depan, riwayat user+assistant
     * ringkas, lalu pesan user TERAKHIR sebagai instruksi utama.
     */
    internal fun buildPromptText(messages: List<AiChatMessage>): String {
        val sb = StringBuilder()
        val system = messages.filter { it.role == "system" }.joinToString("\n") { it.content }
        if (system.isNotEmpty()) {
            sb.append("[INSTRUKSI SISTEM APP — WAJIB DIPATUHI]\n")
            sb.append(system.trim()).append("\n\n")
        }
        val history = messages.filter { it.role != "system" }
        for (m in history.dropLast(1).takeLast(HISTORY_LIMIT)) {
            val label = if (m.role == "user") "Pengguna" else "Asisten"
            sb.append("[riwayat] $label: ").append(m.content.take(600)).append("\n")
        }
        val lastUser = history.lastOrNull { it.role == "user" }
        if (lastUser != null) sb.append(lastUser.content)
        return sb.toString().trim()
    }

    // ================= Parse defensif =================

    /** Ambil sessionID dari respons create: {data:{id}} atau {id} atau {sessionID}. */
    internal fun extractSessionId(body: String): String? = try {
        val root = json.parseToJsonElement(body).jsonObject
        for (key in listOf("data", "session", "result")) {
            val inner = root[key] as? JsonObject ?: continue
            for (idKey in listOf("id", "sessionID", "session_id")) {
                (inner[idKey] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        for (idKey in listOf("id", "sessionID", "session_id")) {
            (root[idKey] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        null
    } catch (e: Exception) {
        null
    }

    /** Parse array model: id/modelID/name/providerID dibaca longgar. */
    internal fun parseModels(body: String): List<AiModelInfo> = try {
        val root = json.parseToJsonElement(body)
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["data"] ?: root["models"]) as? JsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.strPrimitive("id", "modelID", "model_id")
                ?: return@mapNotNull null
            val name = o.strPrimitive("name") ?: id
            val provider = o.strPrimitive("providerID", "provider_id", "provider") ?: "opencode"
            val ctx = (o["contextWindow"] ?: o["context_window"] ?: o["limit"]) as? JsonPrimitive
            AiModelInfo(id = id, name = name, provider = provider, contextWindow = ctx?.content?.toLongOrNull())
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Ambil teks pesan assistant TERAKHIR dari daftar pesan. Mendukung dua
     * format: array langsung [{role,type,parts:[{type:"text",text}]}] atau
     * envelope {data:[...]} (SessionsMessagesResponse). Pesan assistant bisa
     * berupa object {id, role/info.role, parts} — concat semua part bertipe
     * text / part dengan key "text".
     */
    internal fun extractLastAssistantText(body: String): String? = try {
        val root = json.parseToJsonElement(body)
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["data"] ?: root["messages"] ?: root["items"]) as? JsonArray ?: return null
            else -> return null
        }
        var last: String? = null
        for (el in arr) {
            val o = el as? JsonObject ?: continue
            val typeText = o.strPrimitive("type")?.lowercase()
            val roleText = (o.strPrimitive("role")
                ?: (o["info"] as? JsonObject)?.strPrimitive("role"))?.lowercase()
            val isAssistant = roleText == "assistant" || typeText == "assistant"
            if (!isAssistant) continue
            val text = extractMessageText(o) ?: continue
            if (text.isNotBlank()) last = text
        }
        last?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /** Concat semua text-parts dari satu object pesan. */
    private fun extractMessageText(o: JsonObject): String? {
        val parts = o["parts"] as? JsonArray
        if (parts == null) {
            // format fallback: text langsung di object
            return o.strPrimitive("text")
        }
        val sb = StringBuilder()
        for (p in parts) {
            val po = p as? JsonObject ?: continue
            val t = po.strPrimitive("text") ?: continue
            val type = po.strPrimitive("type")?.lowercase()
            if (type != null && type != "text" && !type.contains("text")) continue
            if (sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
            sb.append(t)
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    /** Baca JsonPrimitive string pertama yang tidak kosong dari salah satu key. */
    private fun JsonObject.strPrimitive(vararg keys: String): String? {
        for (k in keys) {
            val el = this[k] ?: continue
            val p = el as? JsonPrimitive ?: continue
            val s = p.content.trim()
            if (s.isNotEmpty() && s != "null") return s
        }
        return null
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private companion object {
        const val WAIT_TIMEOUT_MS = 120_000L
        const val HISTORY_LIMIT = 8
    }
}
