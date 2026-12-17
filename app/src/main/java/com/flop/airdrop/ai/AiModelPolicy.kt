package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * AiModelPolicy (v1.18) — strategi pemilihan model OpenRouter.
 *
 * Tiga mode (settings.aiModelPolicy):
 *  - "manual": pakai aiOpenRouterModel persis (perilaku lama).
 *  - "always_free": selalu pakai model GRATIS. Kandidat = model :free dari
 *    katalog live (GET /models, pricing.prompt == "0") yang mendukung
 *    tool-calling bila memungkinkan; urutan dipilih dari favorit dulu.
 *  - "favorites": pakai daftar favorit user (multi-mark, urutan = prioritas)
 *    — fallback berantai: coba #1, bila MODEL_BUSY (429 upstream) lanjut #2,
 *    dst. Bila semua gagal, jatuh ke kandidat free otomatis.
 *
 * Fallback MODEL_BUSY juga berlaku utk mode manual (model tunggal sibuk →
 * coba kandidat free supaya request tetap berhasil).
 *
 * Daftar kandidat free di-cache di memori; refresh tiap fetch katalog.
 */
class AiModelPolicy(
    /** Injector HTTP utk GET /models (unit test: MockWebServer). */
    private val http: OpenRouterKeyRing.HttpCall = OpenRouterKeyRing.OkHttpCall(),
) {

    data class ModelEntry(
        val id: String,
        val promptPrice: String?,
        val isFree: Boolean,
        val supportsTools: Boolean?,
    )

    data class PolicyState(
        /** Katalog live terakhir (id -> entry). */
        val catalog: Map<String, ModelEntry> = emptyMap(),
        val lastCatalogMs: Long = 0,
        /** Urutan model yang gagal MODEL_BUSY + waktu — utk cooldown singkat. */
        val busyUntil: Map<String, Long> = emptyMap(),
    )

    private val _state = kotlinx.coroutines.flow.MutableStateFlow(PolicyState())
    val state: kotlinx.coroutines.flow.StateFlow<PolicyState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        const val MODELS_URL = "https://openrouter.ai/api/v1/models"
        private const val CATALOG_TTL_MS = 30 * 60 * 1000L
        private const val BUSY_COOLDOWN_MS = 3 * 60 * 1000L

        /**
         * Model free yang TERBUKTI mendukung tool-calling / teruji stabil
         * (uji live 2026-12-17: scaledown/toolcall-fast:free memanggil tool
         * dengan benar). Dipakai sebagai prioritas awal sebelum katalog live.
         */
        val KNOWN_FREE_TOOL_MODELS = listOf(
            "scaledown/toolcall-fast:free",
            "z-ai/glm-5.3:free",
            "~recursive/flint-latest:free",
            "recursive/flint-v1.1:free",
            "liquid/lfm-3-1.7b:free",
            "nvidia/nemotron-3.5-lightning:free",
        )
    }

    /** Ambil katalog live (public, tanpa auth) — dipanggil berkala / saat fetch. */
    suspend fun refreshCatalog(apiKey: String?, force: Boolean = false) {
        val st = _state.value
        if (!force && st.catalog.isNotEmpty() &&
            System.currentTimeMillis() - st.lastCatalogMs < CATALOG_TTL_MS
        ) return
        val headers = if (!apiKey.isNullOrBlank()) mapOf("Authorization" to "Bearer $apiKey") else emptyMap()
        val (code, body) = http.call(MODELS_URL, "GET", headers, null, 30)
        if (code != 200) return
        val map = try {
            val arr = json.parseToJsonElement(body).jsonObject["data"]
                ?.let { it as? kotlinx.serialization.json.JsonArray }
                ?: return
            arr.mapNotNull { el ->
                val o = el as? JsonObject
                val id = o?.get("id")?.jsonPrimitive?.content ?: return@mapNotNull null
                val pricing = o["pricing"] as? JsonObject
                val promptPrice = pricing?.get("prompt")?.jsonPrimitive?.content
                val supported = o["supported_parameters"]?.let { sp ->
                    (sp as? kotlinx.serialization.json.JsonArray)?.any {
                        it.jsonPrimitive.content == "tools"
                    }
                }
                id to ModelEntry(
                    id = id,
                    promptPrice = promptPrice,
                    isFree = promptPrice == "0" || promptPrice == "0.0" || id.endsWith(":free"),
                    supportsTools = supported,
                )
            }.toMap()
        } catch (e: Exception) {
            return
        }
        _state.value = _state.value.copy(catalog = map, lastCatalogMs = System.currentTimeMillis())
    }

    /**
     * Susun URUTAN model yang akan dicoba utk satu request chat, sesuai
     * policy + konteks (favorit, katalog, busy-cooldown).
     */
    fun candidateChain(cfg: AppSettings.Snapshot): List<String> {
        val now = System.currentTimeMillis()
        val st = _state.value
        val busyFree = { id: String ->
            (st.busyUntil[id] ?: 0L) > now
        }
        val chain = LinkedHashSet<String>()
        when (cfg.aiModelPolicy) {
            "always_free" -> {
                // favorit yang free dulu, lalu known-good, lalu katalog live
                cfg.aiFavoriteModels.filter { isFree(it) }.forEach { chain.add(it) }
                KNOWN_FREE_TOOL_MODELS.forEach { chain.add(it) }
                st.catalog.values
                    .filter { it.isFree && it.supportsTools != false }
                    .sortedWith(compareByDescending<ModelEntry> { it.supportsTools == true }.thenBy { it.id })
                    .forEach { chain.add(it.id) }
            }
            "favorites" -> {
                cfg.aiFavoriteModels.forEach { chain.add(it) }
                // semua favorit gagal → bantuan free
                KNOWN_FREE_TOOL_MODELS.forEach { chain.add(it) }
                st.catalog.values.filter { it.isFree }.forEach { chain.add(it.id) }
            }
            else -> { // manual
                if (cfg.aiOpenRouterModel.isNotBlank()) chain.add(cfg.aiOpenRouterModel)
                KNOWN_FREE_TOOL_MODELS.forEach { chain.add(it) }
                st.catalog.values.filter { it.isFree }.forEach { chain.add(it.id) }
            }
        }
        return chain.filter { it.isNotBlank() && !busyFree(it) }
            .ifEmpty { chain.filter { it.isNotBlank() } } // semua busy: coba tetap
    }

    private fun isFree(modelId: String): Boolean =
        _state.value.catalog[modelId]?.isFree ?: modelId.endsWith(":free")

    /** Tandai model MODEL_BUSY (429 upstream) — cooldown singkat. */
    fun markBusy(modelId: String) {
        val st = _state.value
        _state.value = st.copy(
            busyUntil = st.busyUntil + (modelId to System.currentTimeMillis() + BUSY_COOLDOWN_MS),
        )
    }

    /** Bersihkan penanda busy (sukses dipakai). */
    fun clearBusy(modelId: String) {
        val st = _state.value
        _state.value = st.copy(busyUntil = st.busyUntil - modelId)
    }
}
