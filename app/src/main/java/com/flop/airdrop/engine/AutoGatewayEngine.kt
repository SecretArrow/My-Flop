package com.flop.airdrop.engine

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * AUTO-GATEWAY ENGINE (v1.4.0) — health-check endpoint RPC/AI + isi default.
 *
 * Loop 60 detik (bila setting auto_gateway_enabled aktif):
 *  - RPC: POST chain_getBlockHash ke rpcUrl aktif → healthy/latency.
 *    Gagal 2x berturut-turut: bila URL bersumber "auto" → ganti ke kandidat
 *    sehat (pickCandidate — tercepat); bila "user" → hanya lapor (tidak menimpa
 *    URL yang diedit user; flag rpc_url_user_set).
 *  - AI: bila aiEnabled — health-check ringan GET {base}/models; bila URL
 *    kosong & belum diedit user → isi default OpenRouter + model free dari
 *    katalog publik (gagal fetch → tidak crash, hanya log).
 *
 * ensureDefaults() dipanggil sekali saat startup: pastikan rpcUrl terisi
 * kandidat sehat bila kosong / belum user-set.
 */
class AutoGatewayEngine(
    private val settings: AppSettings,
    private val network: FlopNetwork,
    private val scope: CoroutineScope,
) {

    /** Snapshot status gateway untuk UI/service. */
    data class GatewayState(
        val rpcUrl: String = "",
        val rpcHealthy: Boolean = false,
        val rpcLatencyMs: Long? = null,
        val rpcSource: String = "auto", // user | auto
        val aiUrl: String = "",
        val aiHealthy: Boolean = false,
        val aiModel: String = "",
        val aiSource: String = "auto", // user | auto
        val lastCheckedMs: Long = 0,
        val lastSwitchMs: Long? = null,
        val message: String? = null,
    )

    companion object {
        /** Kandidat utama — sama dengan default AppSettings v1.3.0. */
        const val RPC_CANDIDATE_MAIN = "https://testnet.flop.network"

        /** Satu-satunya kandidat (jangan karang URL lain). */
        val RPC_CANDIDATES = listOf(RPC_CANDIDATE_MAIN)

        /** Base URL OpenRouter — sama dengan yang dipakai OpenRouterProvider. */
        const val OPENROUTER_BASE = "https://openrouter.ai/api/v1"

        private const val LOOP_INTERVAL_MS = 60_000L
        private const val HEALTH_TIMEOUT_SEC = 10L

        private val RPC_CHECK_BODY =
            """{"jsonrpc":"2.0","id":1,"method":"chain_getBlockHash","params":["0"]}"""

        /** Hasil health-check satu kandidat (untuk [pickCandidate]). */
        data class Candidate(val url: String, val ok: Boolean, val latencyMs: Long?)

        /** Pilih kandidat sehat TERCEPAT; null bila tak ada yang sehat. (open-for-test) */
        fun pickCandidate(results: List<Candidate>): String? =
            results.filter { it.ok }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }?.url

        /** Model gratis pertama dari body /api/v1/models (null bila gagal). (open-for-test) */
        fun parseFirstFreeModel(body: String): String? = try {
            val arr = Json { ignoreUnknownKeys = true }
                .parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return null
            arr.firstNotNullOfOrNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: return@firstNotNullOfOrNull null
                val id = o["id"]?.jsonPrimitive?.content ?: return@firstNotNullOfOrNull null
                val pricing = o["pricing"] as? kotlinx.serialization.json.JsonObject
                val prompt = pricing?.get("prompt")?.jsonPrimitive?.content
                if (prompt == "0" || prompt == "0.0" || id.endsWith(":free")) id else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private val _state = MutableStateFlow(GatewayState())
    val state: StateFlow<GatewayState> = _state.asStateFlow()

    private var job: Job? = null
    private var rpcFailStreak = 0

    // ================= Startup =================

    /**
     * Pastikan rpcUrl terisi kandidat sehat bila kosong / belum user-set;
     * isi default AI (OpenRouter + model free) bila aiEnabled dan URL kosong.
     */
    suspend fun ensureDefaults() {
        val cfg = settings.snapshot()
        if (cfg.rpcUrl.isBlank() || !cfg.rpcUrlUserSet) {
            val checked = RPC_CANDIDATES.map { c ->
                val (ok, lat) = healthCheckRpc(c)
                Candidate(c, ok, lat)
            }
            val best = pickCandidate(checked) ?: RPC_CANDIDATE_MAIN
            if (cfg.rpcUrl != best) {
                settings.setRpcUrl(best)
                settings.setRpcUrlUserSet(false)
                pushState(rpcUrl = best, rpcSource = "auto",
                    message = "RPC diisi kandidat sehat: $best")
                LogHub.ok("auto-gateway: RPC diisi default $best")
            }
        } else {
            pushState(rpcUrl = cfg.rpcUrl, rpcSource = "user")
        }
        // AI: bila aktif tapi URL kosong / belum user-set → default OpenRouter.
        if (cfg.aiEnabled && !cfg.aiUrlUserSet) {
            val needOpenRouter = cfg.aiProvider != "openrouter" && cfg.aiOpenCodeUrl.isBlank()
            if (needOpenRouter) {
                settings.setAiProvider("openrouter")
                val model = fetchFreeModel()
                if (model != null) settings.setAiOpenRouterModel(model)
                pushState(aiUrl = OPENROUTER_BASE, aiModel = model ?: "",
                    aiSource = "auto", message = "AI URL kosong — pakai OpenRouter default")
                LogHub.info("auto-gateway: AI di-switch ke OpenRouter default${model?.let { " (model $it)" } ?: ""}")
            } else if (cfg.aiProvider == "openrouter" && cfg.aiOpenRouterModel.isBlank()) {
                val model = fetchFreeModel()
                if (model != null) {
                    settings.setAiOpenRouterModel(model)
                    pushState(aiUrl = OPENROUTER_BASE, aiModel = model, aiSource = "auto",
                        message = "Model AI diisi otomatis: $model")
                    LogHub.ok("auto-gateway: model AI default $model")
                }
            }
        }
    }

    // ================= Loop =================

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                try {
                    val cfg = settings.snapshot()
                    if (cfg.autoGatewayEnabled) sweepOnce(cfg)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.fail("auto-gateway loop: ${e.message}")
                }
                delay(LOOP_INTERVAL_MS)
            }
        }
        LogHub.info("auto-gateway start (cek tiap 60s)")
    }

    fun stop() {
        job?.cancel()
        job = null
        LogHub.info("auto-gateway stop")
    }

    private suspend fun sweepOnce(cfg: AppSettings.Snapshot) {
        val now = System.currentTimeMillis()
        val source = if (cfg.rpcUrlUserSet) "user" else "auto"
        val (ok, lat) = healthCheckRpc(cfg.rpcUrl)
        rpcFailStreak = if (ok) 0 else rpcFailStreak + 1
        var message: String? = null

        if (!ok && rpcFailStreak >= 2) {
            if (source == "user") {
                message = "RPC user-set gagal health-check ${rpcFailStreak}x — tidak diubah"
                LogHub.warn("auto-gateway: $message (${cfg.rpcUrl})")
            } else {
                val checked = RPC_CANDIDATES.map { c ->
                    val (cOk, cLat) = healthCheckRpc(c)
                    Candidate(c, cOk, cLat)
                }
                val best = pickCandidate(checked)
                if (best != null && best != cfg.rpcUrl) {
                    settings.setRpcUrl(best)
                    message = "RPC diganti otomatis ke $best"
                    LogHub.ok("auto-gateway: $message")
                    pushState(rpcUrl = cfg.rpcUrl, rpcHealthy = ok, rpcLatencyMs = lat,
                        rpcSource = source, lastCheckedMs = now,
                        lastSwitchMs = now, message = message)
                } else {
                    message = "RPC ${cfg.rpcUrl} gagal ${rpcFailStreak}x & tidak ada kandidat sehat lain"
                    LogHub.warn("auto-gateway: $message")
                }
            }
        }

        // AI health-check ringan (bila AI aktif).
        var aiOk = false
        var aiUrl = ""
        var aiModel = ""
        if (cfg.aiEnabled) {
            aiUrl = if (cfg.aiProvider == "openrouter") OPENROUTER_BASE
            else cfg.aiOpenCodeUrl.trim().trimEnd('/')
            aiModel = if (cfg.aiProvider == "openrouter") cfg.aiOpenRouterModel else cfg.aiOpenCodeModel
            if (aiUrl.isNotEmpty()) aiOk = healthCheckAi(aiUrl)
        }

        _state.value = _state.value.copy(
            rpcUrl = cfg.rpcUrl,
            rpcHealthy = ok,
            rpcLatencyMs = lat,
            rpcSource = source,
            aiUrl = aiUrl,
            aiHealthy = aiOk,
            aiModel = aiModel,
            aiSource = if (cfg.aiUrlUserSet) "user" else "auto",
            lastCheckedMs = now,
            lastSwitchMs = _state.value.lastSwitchMs,
            message = message ?: _state.value.message,
        )
    }

    // ================= Health-check & switch =================

    /** POST chain_getBlockHash ke [url] → (healthy, latency ms). */
    suspend fun healthCheckRpc(url: String): Pair<Boolean, Long?> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val res = try {
            network.httpJson(
                url, "POST", RPC_CHECK_BODY,
                mapOf("Content-Type" to "application/json"),
                timeoutSec = HEALTH_TIMEOUT_SEC,
            )
        } catch (_: Exception) {
            null
        }
        val latency = System.currentTimeMillis() - t0
        val ok = res != null && res.code == 200 && res.body.contains("\"result\"")
        ok to latency
    }

    /** GET ringan {url}/models via httpJson (runCatching; false bila gagal). */
    suspend fun healthCheckAi(url: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val res = network.httpJson("${url.trimEnd('/')}/models", "GET", timeoutSec = HEALTH_TIMEOUT_SEC)
            res.code == 200
        } catch (_: Exception) {
            false
        }
    }

    /** Ganti RPC aktif (dipakai UI/manual switch; tandai bukan user-set). */
    suspend fun switchRpc(to: String) {
        settings.setRpcUrl(to)
        settings.setRpcUrlUserSet(false)
        pushState(rpcUrl = to, lastSwitchMs = System.currentTimeMillis(),
            message = "RPC diganti ke $to")
        LogHub.ok("auto-gateway: RPC diganti ke $to")
    }

    /** Ganti base URL AI + model (provider openrouter: set model saja). */
    suspend fun switchAi(to: String, model: String) {
        val cfg = settings.snapshot()
        if (cfg.aiProvider == "openrouter") {
            settings.setAiOpenRouterModel(model)
        } else {
            settings.setAiOpenCodeUrl(to)
            if (model.isNotBlank()) settings.setAiOpenCodeModel(model)
        }
        pushState(aiUrl = to, aiModel = model, lastSwitchMs = System.currentTimeMillis(),
            message = "AI diganti ke $model")
        LogHub.ok("auto-gateway: AI diganti ke $model")
    }

    // ================= helpers =================

    /** Model gratis pertama dari katalog publik OpenRouter (null bila gagal). */
    private suspend fun fetchFreeModel(): String? = try {
        val res = network.httpJson("$OPENROUTER_BASE/models", "GET", timeoutSec = 15)
        if (res.code == 200) parseFirstFreeModel(res.body) else null
    } catch (_: Exception) {
        null
    }

    private fun pushState(
        rpcUrl: String? = null,
        rpcHealthy: Boolean? = null,
        rpcLatencyMs: Long? = null,
        rpcSource: String? = null,
        aiUrl: String? = null,
        aiHealthy: Boolean? = null,
        aiModel: String? = null,
        aiSource: String? = null,
        lastCheckedMs: Long? = null,
        lastSwitchMs: Long? = null,
        message: String? = null,
    ) {
        val c = _state.value
        _state.value = c.copy(
            rpcUrl = rpcUrl ?: c.rpcUrl,
            rpcHealthy = rpcHealthy ?: c.rpcHealthy,
            rpcLatencyMs = rpcLatencyMs ?: c.rpcLatencyMs,
            rpcSource = rpcSource ?: c.rpcSource,
            aiUrl = aiUrl ?: c.aiUrl,
            aiHealthy = aiHealthy ?: c.aiHealthy,
            aiModel = aiModel ?: c.aiModel,
            aiSource = aiSource ?: c.aiSource,
            lastCheckedMs = lastCheckedMs ?: c.lastCheckedMs,
            lastSwitchMs = lastSwitchMs ?: c.lastSwitchMs,
            message = message ?: c.message,
        )
    }
}
