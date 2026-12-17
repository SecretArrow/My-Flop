package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * OpenRouterKeyRing (v1.18) — MULTI API KEY + AUTO-SWITCH.
 *
 * Perilaku diverifikasi LIVE terhadap openrouter.ai (2026-12-17):
 *  - 401: key invalid/dihapus → key MATI permanen sampai user edit.
 *  - 402 "insufficient credits" / 403 saldo: key HABIS untuk model berbayar
 *    → cooldown panjang (kuota saldo tidak diketahui kapan reset).
 *  - 429 "Rate limit exceeded: free-models-per-day": kuota harian model
 *    gratis habis (default free tier 50/hari) → cooldown sampai besok
 *    (reset ~24 jam pertama pemakaian; konservatif 24 jam).
 *  - 429 "temporarily rate-limited upstream" / "Provider returned error":
 *    model sibuk — BUKAN salah key → jangan pindah key, GANTI MODEL saja
 *    (sinyal untuk model-fallback), atau retry sebentar.
 *
 * Sumber key: settings.aiOpenRouterKeys (multi) + aiOpenRouterKey (legacy
 * tunggal — dipakai bila daftar kosong, kompatibilitas mundur penuh).
 *
 * Rotasi: pilih key dengan state AKTIF paling lama tidak dipakai
 * (least-recently-used) agar pemakaian merata antar kuota harian.
 *
 * Monitoring: GET /api/v1/key (label, limit, usage, free_model_daily_requests)
 * untuk badge status per key di Settings.
 */
class OpenRouterKeyRing(
    private val settings: AppSettings,
    /** Injector HTTP demi unit test (MockWebServer). */
    private val http: HttpCall = OkHttpCall(),
) {

    /** Abstraksi satu panggilan HTTP GET/POST (dipakai juga provider). */
    interface HttpCall {
        suspend fun call(
            url: String,
            method: String,
            headers: Map<String, String>,
            body: String?,
            timeoutSec: Long,
        ): Pair<Int, String>
    }

    /** Implementasi produksi pakai OkHttp. */
    class OkHttpCall : HttpCall {
        private val factory = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .build()

        override suspend fun call(
            url: String,
            method: String,
            headers: Map<String, String>,
            body: String?,
            timeoutSec: Long,
        ): Pair<Int, String> {
            val client = factory.newBuilder()
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
            val rb = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
                when (method.uppercase()) {
                    "POST" -> body?.let {
                        post(it.toRequestBody("application/json".toMediaType()))
                    }
                    else -> get()
                }
            }
            return try {
                client.newCall(rb.build()).execute().use { r ->
                    r.code to (r.body?.string() ?: "")
                }
            } catch (e: Exception) {
                -1 to (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** State runtime satu key (immutable; di-copy saat berubah). */
    data class KeyState(
        val label: String,
        /** Masked utk tampilan: sk-or-v1-98b…8fe. */
        val masked: String,
        val status: KeyStatus = KeyStatus.ACTIVE,
        val cooldownUntilMs: Long = 0L,
        val lastUsedMs: Long = 0L,
        val freeUsedToday: Int = 0,
        val freeDailyLimit: Int = 50,
        val lastError: String? = null,
    )

    enum class KeyStatus { ACTIVE, COOLDOWN, DEAD }

    /** Hasil pemilihan key utk satu request chat. */
    data class PickedKey(val entry: AppSettings.OpenRouterKeyEntry, val index: Int)

    /** Sinyal kesalahan chat yang dikenali rotasi/policy. */
    enum class ChatFailure { NONE, KEY_INVALID, KEY_NO_CREDIT, KEY_DAILY_QUOTA, MODEL_BUSY, OTHER }

    data class RingState(
        val states: List<KeyState> = emptyList(),
        /** Index key yang sedang/terakhir dipakai (-1 = belum). */
        val activeIndex: Int = -1,
    )

    private val _state = MutableStateFlow(RingState())
    val state: StateFlow<RingState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        const val BASE_URL = "https://openrouter.ai/api/v1"
        /** Cooldown 429 kuota harian: 24 jam (reset siklus harian). */
        const val DAILY_QUOTA_COOLDOWN_MS = 24 * 60 * 60 * 1000L
        /** Cooldown 402/403 saldo: 12 jam (cek ulang). */
        const val NO_CREDIT_COOLDOWN_MS = 12 * 60 * 60 * 1000L
        /** Cooldown model sibuk TIDAK mengunci key — hanya model. */
        const val MODEL_BUSY_COOLDOWN_MS = 60 * 1000L
    }

    /** Holder classifier agar bisa dipanggil dari companion & instance. */
    object CompanionClassifiers {
        fun classify(httpCode: Int, errorBody: String?): ChatFailure = when {
            httpCode == 200 -> ChatFailure.NONE
            httpCode == 401 -> ChatFailure.KEY_INVALID
            httpCode == 402 -> ChatFailure.KEY_NO_CREDIT
            httpCode == 403 && errorBody?.contains("credit", ignoreCase = true) == true ->
                ChatFailure.KEY_NO_CREDIT
            httpCode == 429 && errorBody?.contains("free-models-per-day", ignoreCase = true) == true ->
                ChatFailure.KEY_DAILY_QUOTA
            httpCode == 429 && errorBody?.contains("rate-limited upstream", ignoreCase = true) == true ->
                ChatFailure.MODEL_BUSY
            httpCode == 429 && errorBody?.contains("Rate limit exceeded", ignoreCase = true) == true ->
                ChatFailure.MODEL_BUSY
            else -> ChatFailure.OTHER
        }
    }

    /** Entries terakhir dari syncFrom — dipakai pick() memetakan index→key. */
    private var currentEntries: List<AppSettings.OpenRouterKeyEntry> = emptyList()

    /** Mask key utk display. */
    fun mask(key: String): String =
        if (key.length <= 12) "${key.take(4)}…" else "${key.take(11)}…${key.takeLast(4)}"

    /**
     * Sinkronkan daftar key dari settings (dipanggil saat snapshot berubah):
     * simpan entries + bangun KeyState (pertahankan status key lama bila
     * key yang sama masih ada).
     */
    fun syncFrom(cfg: AppSettings.Snapshot) = synchronized(_state) {
        currentEntries = usableEntries(cfg)
        val old = _state.value.states
        val newStates = currentEntries.map { e ->
            old.firstOrNull { it.masked == mask(e.key) }?.copy(label = e.label)
                ?: KeyState(label = e.label, masked = mask(e.key))
        }
        _state.value = RingState(
            states = newStates,
            activeIndex = _state.value.activeIndex.coerceIn(-1, newStates.size - 1),
        )
    }

    /** Sinkronkan entries saja (tanpa rebuild state — dipakai sebelum pick). */
    fun syncEntries(cfg: AppSettings.Snapshot) {
        currentEntries = usableEntries(cfg)
    }

    /** Daftar key bisa-pakai: multi-key bila ada, fallback key tunggal lama. */
    fun usableEntries(cfg: AppSettings.Snapshot): List<AppSettings.OpenRouterKeyEntry> {
        val multi = cfg.aiOpenRouterKeys.filter { it.key.isNotBlank() }
        if (multi.isNotEmpty()) return multi
        if (cfg.aiOpenRouterKey.isNotBlank()) {
            return listOf(AppSettings.OpenRouterKeyEntry(label = "Key utama", key = cfg.aiOpenRouterKey))
        }
        return emptyList()
    }

    /**
     * Pilih key utk request berikutnya: LRU di antara key ACTIVE (cooldown
     * kedaluwarsa otomatis dipulihkan). Null bila tidak ada key siap.
     */
    fun pick(): PickedKey? = synchronized(_state) {
        val st = _state.value
        if (st.states.isEmpty() || currentEntries.isEmpty()) return null
        val now = System.currentTimeMillis()
        // pulihkan cooldown kedaluwarsa (immutable: rebuild list)
        var states = st.states.map { s ->
            if (s.status == KeyStatus.COOLDOWN && now >= s.cooldownUntilMs) {
                s.copy(status = KeyStatus.ACTIVE, lastError = null)
            } else s
        }
        val candidates = states.withIndex()
            .filter { (_, s) -> s.status == KeyStatus.ACTIVE }
        if (candidates.isEmpty()) return null
        // LRU: paling lama tidak dipakai
        val (idx, chosen) = candidates.minBy { (_, s) -> s.lastUsedMs }
        val entry = currentEntries.getOrNull(idx) ?: return null
        states = states.toMutableList().also { it[idx] = chosen.copy(lastUsedMs = now) }
        _state.value = RingState(states = states, activeIndex = idx)
        PickedKey(entry, idx)
    }

    /**
     * Laporkan hasil request: klasifikasi error → tandai key / sinyal model.
     */
    fun report(index: Int, httpCode: Int, errorBody: String?): ChatFailure = synchronized(_state) {
        val st = _state.value
        val failure = classify(httpCode, errorBody)
        val s = st.states.getOrNull(index) ?: return failure
        val updated: KeyState = when (failure) {
            ChatFailure.KEY_INVALID -> s.copy(
                status = KeyStatus.DEAD,
                lastError = "key invalid/dihapus (401)",
            )
            ChatFailure.KEY_NO_CREDIT -> s.copy(
                status = KeyStatus.COOLDOWN,
                cooldownUntilMs = System.currentTimeMillis() + NO_CREDIT_COOLDOWN_MS,
                lastError = "saldo habis (${httpCode})",
            )
            ChatFailure.KEY_DAILY_QUOTA -> s.copy(
                status = KeyStatus.COOLDOWN,
                cooldownUntilMs = System.currentTimeMillis() + DAILY_QUOTA_COOLDOWN_MS,
                lastError = "kuota gratis harian habis (429 free-models-per-day)",
            )
            ChatFailure.MODEL_BUSY -> s.copy(
                // key TIDAK dihukum; model fallback yang menangani
                lastError = "model sibuk (upstream) — coba model lain",
            )
            else -> s.copy(lastError = null)
        }
        val newList = st.states.toMutableList().also { it[index] = updated }
        _state.value = st.copy(states = newList)
        failure
    }

    /** Klasifikasi error HTTP → tindakan (diverifikasi live 2026-12-17). */
    fun classify(httpCode: Int, errorBody: String?): ChatFailure =
        CompanionClassifiers.classify(httpCode, errorBody)

    /**
     * Ambil info key dari GET /api/v1/key (label, kuota gratis harian).
     * Update KeyState terkait. Return body utk ditampilkan UI.
     */
    suspend fun refreshKeyInfo(index: Int, apiKey: String): JsonObject? {
        val (code, body) = http.call(
            url = "$BASE_URL/key",
            method = "GET",
            headers = mapOf("Authorization" to "Bearer $apiKey"),
            body = null,
            timeoutSec = 20,
        )
        if (code != 200) return null
        val obj = try {
            json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        synchronized(_state) {
            val st = _state.value
            st.states.getOrNull(index)?.let { s ->
                val daily = obj["free_model_daily_requests"] as? JsonObject
                val used = daily?.get("used")?.jsonPrimitive?.content?.toIntOrNull() ?: s.freeUsedToday
                val limit = daily?.get("limit")?.jsonPrimitive?.content?.toIntOrNull() ?: s.freeDailyLimit
                val newList = st.states.toMutableList().also { it[index] = s.copy(freeUsedToday = used, freeDailyLimit = limit) }
                _state.value = st.copy(states = newList)
            }
        }
        return obj
    }

    /** Ada key aktif tersisa? */
    fun hasUsableKey(): Boolean = synchronized(_state) {
        _state.value.states.any { it.status == KeyStatus.ACTIVE }
    }

    /** Ringkasan status utk system prompt AI (watchdog/scheduler memakai ini). */
    fun statusSummary(): String = synchronized(_state) {
        val st = _state.value
        if (st.states.isEmpty()) return "tidak ada API key OpenRouter"
        st.states.joinToString("; ") { s ->
            "${s.label}(${s.masked}): ${s.status.name.lowercase()}" +
                (if (s.freeDailyLimit > 0) " gratis ${s.freeUsedToday}/${s.freeDailyLimit}" else "") +
                (s.lastError?.let { " [$it]" } ?: "")
        }
    }
}
