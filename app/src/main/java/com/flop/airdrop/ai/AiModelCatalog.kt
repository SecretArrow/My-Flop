package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * AiModelCatalog — katalog model AI untuk picker di Settings/AI:
 *  - Tombol "Fetch Models": GET https://openrouter.ai/api/v1/models (publik,
 *    tanpa auth) untuk OpenRouter; GET {opencodeUrl}/v1/models (atau /models)
 *    untuk OpenCode Serve.
 *  - Search box: filter by id/name case-insensitive.
 *  - Chip "Free only": hanya model pricing prompt == "0".
 *  - Cache 10 menit; refresh paksa tersedia.
 *
 * Data model diperkaya: id, name, provider, contextWindow, pricing (prompt,
 * completion, free flag), agar UI bisa menampilkan "gratis" badge.
 */
class AiModelCatalog(
    private val settings: AppSettings,
    private val network: FlopNetwork,
) {

    /** Info model diperkaya — superset AiModelInfo (kompatibel). */
    data class CatalogModel(
        val id: String,
        val name: String,
        val provider: String,
        val contextWindow: Long? = null,
        val promptPrice: String? = null,   // per 1M token (USD); "0" = gratis
        val completionPrice: String? = null,
        val isFree: Boolean = false,
        val description: String? = null,
    )

    data class CatalogState(
        val loading: Boolean = false,
        val models: List<CatalogModel> = emptyList(),
        val filtered: List<CatalogModel> = emptyList(),
        val search: String = "",
        val freeOnly: Boolean = false,
        val error: String? = null,
        val lastFetchMs: Long = 0,
        val source: String = "",
    )

    private val _state = MutableStateFlow(CatalogState())
    val state: StateFlow<CatalogState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/models"
        private const val CACHE_MS = 10 * 60 * 1000L
    }

    /** Ambil daftar model dari provider aktif. force bypass cache. */
    suspend fun fetch(force: Boolean = false) {
        val cfg = settings.snapshot()
        val st = _state.value
        if (!force && st.models.isNotEmpty() && System.currentTimeMillis() - st.lastFetchMs < CACHE_MS) {
            applyFilters(_state.value.search, _state.value.freeOnly) // re-filter saja
            return
        }
        _state.value = st.copy(loading = true, error = null)
        when (cfg.aiProvider.lowercase().trim()) {
            "openrouter" -> fetchOpenRouter()
            else -> fetchOpenCode(cfg)
        }
    }

    private suspend fun fetchOpenRouter() {
        val res = network.httpJson(OPENROUTER_MODELS_URL, "GET")
        if (res.code != 200) {
            _state.value = _state.value.copy(
                loading = false,
                error = "OpenRouter models http ${res.code}: ${res.error ?: res.body.take(120)}",
            )
            return
        }
        val models = try {
            val arr = json.parseToJsonElement(res.body).jsonObject["data"]?.jsonArray
                ?: json.parseToJsonElement(res.body).jsonArray
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val id = o["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val pricing = o["pricing"] as? JsonObject
                val promptPrice = pricing?.get("prompt")?.jsonPrimitive?.content
                CatalogModel(
                    id = id,
                    name = o["name"]?.jsonPrimitive?.content ?: id,
                    provider = id.substringBefore('/', id.substringBefore(':', id)),
                    contextWindow = o["context_length"]?.jsonPrimitive?.content?.toLongOrNull(),
                    promptPrice = promptPrice,
                    completionPrice = pricing?.get("completion")?.jsonPrimitive?.content,
                    isFree = promptPrice == "0" || promptPrice == "0.0" || id.endsWith(":free"),
                    description = o["description"]?.jsonPrimitive?.content?.take(140),
                )
            }
        } catch (e: Exception) {
            _state.value = _state.value.copy(loading = false, error = "parse models: ${e.message}")
            return
        }
        _state.value = _state.value.copy(
            loading = false,
            models = models.sortedByDescending { it.isFree },
            filtered = models,
            lastFetchMs = System.currentTimeMillis(),
            source = "OpenRouter (${models.size})",
            error = null,
        )
        applyFilters(_state.value.search, _state.value.freeOnly)
    }

    private suspend fun fetchOpenCode(cfg: AppSettings.Snapshot) {
        val base = cfg.aiOpenCodeUrl.trim().trimEnd('/')
        if (base.isEmpty()) {
            _state.value = _state.value.copy(loading = false, error = "URL OpenCode Serve kosong — isi dulu di Settings")
            return
        }
        // Coba beberapa path umum: /v1/models, /models, /api/models
        var res = network.httpJson("$base/v1/models", "GET")
        if (res.code != 200) res = network.httpJson("$base/models", "GET")
        if (res.code != 200) res = network.httpJson("$base/api/models", "GET")
        if (res.code != 200) {
            _state.value = _state.value.copy(
                loading = false,
                error = "OpenCode models http ${res.code} — pastikan server hidup (health OK) dan punya endpoint models",
            )
            return
        }
        val models = try {
            val root = json.parseToJsonElement(res.body)
            val arr = (root as? JsonObject)?.get("data")?.jsonArray
                ?: (root as? JsonObject)?.get("models")?.jsonArray
                ?: root.jsonArray
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val id = o["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                CatalogModel(
                    id = id,
                    name = o["name"]?.jsonPrimitive?.content ?: id,
                    provider = cfg.aiProvider,
                    contextWindow = o["context_length"]?.jsonPrimitive?.content?.toLongOrNull()
                        ?: o["contextWindow"]?.jsonPrimitive?.content?.toLongOrNull(),
                    isFree = true, // server lokal milik sendiri — anggap gratis
                    description = o["description"]?.jsonPrimitive?.content?.take(140),
                )
            }
        } catch (e: Exception) {
            _state.value = _state.value.copy(loading = false, error = "parse: ${e.message}")
            return
        }
        _state.value = _state.value.copy(
            loading = false,
            models = models,
            filtered = models,
            lastFetchMs = System.currentTimeMillis(),
            source = "OpenCode Serve (${models.size})",
            error = null,
        )
        applyFilters(_state.value.search, _state.value.freeOnly)
    }

    /** Set search box → re-filter. */
    fun setSearch(q: String) = applyFilters(q, _state.value.freeOnly)

    /** Toggle chip "Free only". */
    fun setFreeOnly(v: Boolean) = applyFilters(_state.value.search, v)

    private fun applyFilters(search: String, freeOnly: Boolean) {
        val q = search.trim().lowercase()
        val filtered = _state.value.models.filter { m ->
            (q.isEmpty() || m.id.lowercase().contains(q) || m.name.lowercase().contains(q)) &&
                (!freeOnly || m.isFree)
        }
        _state.value = _state.value.copy(search = search, freeOnly = freeOnly, filtered = filtered)
    }
}
