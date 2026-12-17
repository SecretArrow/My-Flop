package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.network.FlopChainProfiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * FlopWatchdog (v1.18) — IMPROVISASI terhadap perubahan ekosistem Flop Labs.
 *
 * Memantau (interval aiWatchdogIntervalMin, default 6 jam):
 *  1. NPM registry: versi terbaru @flop-labs/sdk & @flop-labs/cli
 *     (https://registry.npmjs.org/@flop-labs%2Fsdk — field "dist-tags.latest").
 *     Dibandingkan dengan versi yg app ketahui (cfg.sdkVersion / PINNED).
 *  2. Runtime chain live: state_getRuntimeVersion di RPC aktif — deteksi
 *     upgrade specVersion (pengalaman v1.17.6: runtime naik 1014049→1014057
 *     merubah format extrinsic & mematikan transfer — watchdog ini akan
 *     menangkapnya lebih awal).
 *  3. Genesis hash live vs expected (indikasi reset jaringan).
 *
 * Saat ada perubahan:
 *  - Log kritis + notifikasi (onAlert callback → Notifications).
 *  - Temuan masuk [state.lastReport] & disisipkan ke system prompt AI
 *    (AiOrchestrator) → asisten TAHU bahwa ekosistem berubah dan bisa
 *    menjelaskan/merespons (mis. sarankan sinkronisasi profil chain).
 *  - Bisa memicu tugas AI otomatis via onAlert (FlopApp: kirim ringkasan
 *    ke sesi AI khusus bila aiEnabled) — "asisten realtime" yang tidak
 *    hanya menunggu perintah.
 */
class FlopWatchdog(
    private val settings: AppSettings,
    private val scope: CoroutineScope,
    /** HTTP GET/POST injector (unit test). */
    private val http: HttpText = OkHttpText(),
    /** Dipanggil saat ada temuan penting (notifikasi + tugas AI). */
    private val onAlert: suspend (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Abstraksi HTTP utk watchdog (injectable). */
    interface HttpText {
        suspend fun get(url: String, timeoutSec: Long): Pair<Int, String>
        suspend fun post(url: String, body: String, timeoutSec: Long): Pair<Int, String>
    }

    class OkHttpText : HttpText {
        private val base = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        override suspend fun get(url: String, timeoutSec: Long): Pair<Int, String> = try {
            base.newBuilder()
                .readTimeout(timeoutSec, TimeUnit.SECONDS).callTimeout(timeoutSec, TimeUnit.SECONDS)
                .build().newCall(Request.Builder().url(url).get().build())
                .execute().use { it.code to (it.body?.string() ?: "") }
        } catch (e: Exception) { -1 to (e.message ?: "err") }

        override suspend fun post(url: String, body: String, timeoutSec: Long): Pair<Int, String> = try {
            base.newBuilder()
                .readTimeout(timeoutSec, TimeUnit.SECONDS).callTimeout(timeoutSec, TimeUnit.SECONDS)
                .build().newCall(
                    Request.Builder().url(url)
                        .header("Content-Type", "application/json")
                        .post(body.toRequestBody("application/json".toMediaType())).build()
                )
                .execute().use { it.code to (it.body?.string() ?: "") }
        } catch (e: Exception) { -1 to (e.message ?: "err") }
    }

    data class Finding(
        val kind: String,   // sdk | cli | runtime | genesis
        val detail: String,
        val atMs: Long,
    )

    data class WatchdogState(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val lastCheckMs: Long = 0,
        val lastReport: String = "",
        val findings: List<Finding> = emptyList(),
    )

    private val _state = MutableStateFlow(WatchdogState())
    val state: StateFlow<WatchdogState> = _state.asStateFlow()

    private var loopJob: Job? = null
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val NPM_SDK_URL = "https://registry.npmjs.org/@flop-labs%2Fsdk"
        const val NPM_CLI_URL = "https://registry.npmjs.org/@flop-labs%2Fcli"
        /** Runtime lama terakhir diverifikasi app (v1.17.6 = 1014057). */
        const val KNOWN_RUNTIME = 1014057
    }

    fun start() {
        scope.launch {
            if (loopJob?.isActive == true) return@launch
            loopJob = scope.launch { loop() }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        _state.value = _state.value.copy(enabled = false, running = false)
    }

    private suspend fun loop() {
        while (true) {
            val cfg = settings.snapshot()
            val enabled = cfg.aiWatchdogEnabled
            _state.value = _state.value.copy(enabled = enabled, running = enabled)
            if (enabled) {
                try {
                    checkOnce(cfg)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.warn("FlopWatchdog: cek gagal — ${e.message}")
                }
            }
            val intervalMin = cfg.aiWatchdogIntervalMin.coerceAtLeast(30)
            delay(intervalMin * 60_000L)
        }
    }

    /** Satu siklus pengecekan — public utk tombol "Cek sekarang". */
    suspend fun checkOnce(cfg: AppSettings.Snapshot): List<Finding> {
        val findings = ArrayList<Finding>()
        val now = clock()

        // 1) NPM SDK & CLI
        val knownSdk = cfg.sdkVersion.ifBlank { FlopChainProfiles.PINNED_SDK_VERSION }
        fetchNpmLatest(NPM_SDK_URL)?.let { latest ->
            if (latest != knownSdk) {
                findings.add(Finding("sdk", "SDK @flop-labs/sdk terbaru $latest (app mirror $knownSdk) — sinkronkan profil chain (npm view/pack, diff dist/chain.js, lihat README 'Pembaruan SDK flop-labs').", now))
            }
        }
        fetchNpmLatest(NPM_CLI_URL)?.let { latest ->
            // versi CLI tidak dipin app; catat hanya bila BERUBAH dari
            // temuan sebelumnya (baseline pertama TIDAK dianggap temuan —
            // hanya disimpan sebagai pembanding).
            val prev = _state.value.findings.firstOrNull { it.kind == "cli" }
                ?.detail?.substringAfter("'")?.substringBefore("'")
            if (prev != null && latest != prev) {
                findings.add(Finding("cli", "CLI @flop-labs/cli terbaru '$latest' (sebelumnya '$prev') — mungkin ada perubahan cara sesi agent/format penawaran.", now))
            }
        }

        // 2) Runtime chain live (RPC aktif)
        try {
            val (code, body) = http.post(
                cfg.rpcUrl.trim().trimEnd('/'),
                """{"jsonrpc":"2.0","id":1,"method":"state_getRuntimeVersion","params":[]}""",
                20,
            )
            if (code == 200) {
                val spec = json.parseToJsonElement(body).jsonObject["result"]
                    ?.jsonObject?.get("specVersion")?.jsonPrimitive?.content?.toIntOrNull()
                if (spec != null && spec != KNOWN_RUNTIME) {
                    findings.add(Finding("runtime", "Runtime chain naik ke spec $spec (app diverifikasi: $KNOWN_RUNTIME) — format extrinsic/call index mungkin berubah; uji Kirim FLOP kecil dulu sebelum transfer besar.", now))
                }
                val genesisExpected = cfg.genesisHash
                val (gcode, gbody) = http.post(
                    cfg.rpcUrl.trim().trimEnd('/'),
                    """{"jsonrpc":"2.0","id":1,"method":"chain_getBlockHash","params":["0"]}""",
                    20,
                )
                if (gcode == 200) {
                    val genesisLive = json.parseToJsonElement(gbody).jsonObject["result"]
                        ?.jsonPrimitive?.content?.trim('"')
                    if (genesisLive != null && genesisExpected.isNotBlank() &&
                        !genesisLive.equals(genesisExpected, ignoreCase = true)
                    ) {
                        findings.add(Finding("genesis", "Genesis hash live $genesisLive ≠ expected ${genesisExpected.take(18)}… — jaringan mungkin reset; verifikasi profil chain sebelum klaim/transfer.", now))
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.warn("FlopWatchdog: runtime check gagal — ${e.message}")
        }

        val report = if (findings.isEmpty()) {
            "Semuanya sesuai: SDK $knownSdk, runtime $KNOWN_RUNTIME, genesis cocok."
        } else {
            findings.joinToString("\n") { "⚠ ${it.kind.uppercase()}: ${it.detail}" }
        }
        _state.value = _state.value.copy(
            lastCheckMs = now,
            lastReport = report,
            findings = findings,
        )
        if (findings.isNotEmpty()) {
            LogHub.warn("FlopWatchdog: ${findings.size} temuan — ${findings.joinToString("; ") { it.kind }}")
            onAlert(report)
        }
        return findings
    }

    /** Ambil dist-tags.latest dari npm registry (null bila gagal). Cache per siklus. */
    private suspend fun fetchNpmLatest(url: String): String? {
        _npmCache[url]?.let { return it }
        val (code, body) = http.get(url, 20)
        if (code != 200) return null
        val latest = try {
            json.parseToJsonElement(body).jsonObject["dist-tags"]
                ?.jsonObject?.get("latest")?.jsonPrimitive?.content
        } catch (e: Exception) {
            null
        }
        _npmCache[url] = latest
        return latest
    }

    private val _npmCache = HashMap<String, String?>()
}
