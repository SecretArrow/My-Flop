package com.flop.airdrop.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lapisan jaringan bersama: HTTP + JSON-RPC substrate + limiter global.
 * Port dari rpc()/pfetch()/withRpcSlot (spec 03 §1).
 *
 * v1.13: [rpcRetryLimitProvider] — setting `proxyRetryAttempts` dipakai
 * sebagai batas attempt retry rpc (dulu hardcode 4; setting dead — audit 03
 * P1 #8). Default null = 4 attempt (perilaku lama) supaya konstruktor
 * test/existing tidak berubah.
 */
class FlopNetwork(
    private val settingsRpcUrl: () -> String,
    private val connectTimeoutSec: Long = 15,
    private val callTimeoutSec: Long = 60,
    private val rpcRetryLimitProvider: (() -> Int?)? = null,
) {
    companion object {
        const val FLOPMESH_URL = "https://flopmesh.com"
        const val FLOPSCAN_URL = "https://testnet.flopscan.io"
        private const val IP_CHECK_URL = "https://api.ipify.org"

        /** Semaphore global RPC (server menolak >8 koneksi paralel). */
        private val rpcSlots = Semaphore(8)
        private val jsonIgnore = Json { ignoreUnknownKeys = true }

        /** v1.13 (audit 05 P2-3): cap jumlah client cache — evict lama. */
        private const val MAX_CACHED_CLIENTS = 32

        /**
         * Cache client direct. v1.10 FIX: key MENYERTAKAN timeout — sebelumnya
         * client pertama terkunci selamanya sehingga request lain berjalan
         * dengan timeout yang salah. v1.13 FIX (audit 03 P1 #6): key kini
         * MENYERTAKAN connect DAN call timeout — connectTimeoutSec ctor
         * dihormati jalur direct (dulu connect = call = read = satu nilai).
         */
        private val directClients = ConcurrentHashMap<String, OkHttpClient>()

        /** Cache client per-proxy — key penuh (scheme+host+port+user+timeout). */
        private val proxyClients = ConcurrentHashMap<String, OkHttpClient>()

        /** HttpClientFactory.shared untuk direct (tanpa proxy) + pool 4 koneksi. */
        private fun directBuild(connectSec: Long, callSec: Long): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(connectSec, TimeUnit.SECONDS)
                .callTimeout(callSec, TimeUnit.SECONDS)
                .readTimeout(callSec, TimeUnit.SECONDS)
                .connectionPool(okhttp3.ConnectionPool(4, 30, TimeUnit.SECONDS))
                .retryOnConnectionFailure(true)
                .build()

        fun direct(timeoutSec: Long, callSec: Long): OkHttpClient =
            directClients.computeIfAbsent("direct/$timeoutSec/$callSec") { directBuild(timeoutSec, callSec) }

        /**
         * v1.13 (audit 05 P2-3): eviksi client cache. Daftar proxy user bisa
         * ratusan — tiap entry memegang ConnectionPool + thread dispatcher
         * selamanya. Saat cache melewati [MAX_CACHED_CLIENTS], koneksi idle
         * dibebaskan dan entry tertua dihapus (insertion-order map kecil,
         * bukan LRU penuh — pola pemakaian proxy rotasional membuat keduanya
         * hampir setara).
         */
        private fun evictIfOverCapacity(cache: ConcurrentHashMap<String, OkHttpClient>) {
            while (cache.size > MAX_CACHED_CLIENTS) {
                // Tipe eksplisit: elvis `keys.firstOrNull()` dulu mencampur
                // Map.Entry dengan String → `oldest` jadi Any? (Unresolved .key).
                val oldest: MutableMap.MutableEntry<String, OkHttpClient>? =
                    cache.entries.minByOrNull { it.value.hashCode() }
                val key: String = oldest?.key ?: cache.keys.firstOrNull() ?: break
                val client = cache.remove(key) ?: break
                runCatching { client.connectionPool.evictAll() }
                runCatching { client.dispatcher.executorService.shutdown() }
            }
        }
    }

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * v1.10 FIX cache proxy: key kini MENYERTAKAN username/password + timeout.
     * Bug lama: key hanya "scheme://host:port/timeout" — dua proxy berbeda
     * kredensial pada host:port sama SALING MENIMPA (kredensial pertama menang,
     * auth gagal acak). Key penuh (raw unik per baris) + timeout.
     */
    fun client(proxy: ProxySpec?, timeoutSec: Long = callTimeoutSec): OkHttpClient {
        if (proxy == null) return direct(timeoutSec, timeoutSec)
        // v1.17.1 (uji runtime 2026-12-16): key kini MENYERTAKAN password —
        // dua baris user sama/password beda (paket gateway berbeda) tadinya
        // berbagi SATU client → kredensial kedua tidak pernah dipakai → 407
        // selamanya. Hash (bukan raw) supaya password tidak pernah keluar dari
        // memori/heap-dump untuk kunci cache.
        val passHash = (proxy.password ?: "").hashCode()
        val key = "${proxy.scheme}://${proxy.host}:${proxy.port}/u=${proxy.username ?: "-"}/p=$passHash/t=$timeoutSec"
        val c = proxyClients.computeIfAbsent(key) {
            HttpClientFactory.build(proxy, connectTimeoutSec, timeoutSec)
        }
        evictIfOverCapacity(proxyClients)
        return c
    }

    // ============ Generic HTTP ============

    suspend fun httpJson(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        proxy: ProxySpec? = null,
        timeoutSec: Long = callTimeoutSec,
    ): HttpResult = withContext(Dispatchers.IO) {
        // v1.14.2 (crash fix): OkHttp execute() sinkron WAJIB di luar thread
        // pemanggil — tombol manual (rememberCoroutineScope = Main) memanggil
        // jalur ini langsung; di Main = NetworkOnMainThreadException → crash
        // instan saat tombol "Request Faucet" ditekan. Bungkus IO sekali di
        // sini membenarkan SEMUA call-site tanpa mengubah tanda fungsi.
        val req = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            val resp = client(proxy, timeoutSec).newCall(req).execute()
            resp.use { r ->
                val text = r.body?.string() ?: ""
                HttpResult(r.code, text, r.headers["retry-after"])
            }
        } catch (e: Exception) {
            HttpResult(-1, "", null, e.message ?: e.javaClass.simpleName)
        }
    }

    // ============ JSON-RPC Substrate ============

    suspend fun rpc(
        method: String,
        params: List<String> = emptyList(),
        proxy: ProxySpec? = null,
    ): RpcResult = rpcSlots.withPermit {
        val payload = buildString {
            append("""{"jsonrpc":"2.0","id":1,"method":""")
            append('"').append(method).append('"')
            append(""","params":[""")
            append(params.joinToString(",") { "\"$it\"" })
            append("""]}""")
        }
        val rpcUrl = settingsRpcUrl().replace(Regex("^wss?:"), "https:")
        // v1.13 (audit 03 P1 #8): setting proxyRetryAttempts dipakai sebagai
        // batas attempt retry (default 4 = perilaku lama bila setting null).
        val maxAttempts = (rpcRetryLimitProvider?.invoke() ?: 4).coerceIn(1, 10)
        var attempt = 0
        var last: RpcResult = RpcResult(null, "rpc: no attempt")
        while (attempt < maxAttempts) {
            val res = httpJson(rpcUrl, "POST", payload, mapOf("Content-Type" to "application/json"), proxy)
            if (res.code == 429 || res.code == 503) {
                // v1.13 (audit 03 P2 #9): honor header Retry-After (detik),
                // clamp 0..30s — server yang minta 5s tidak perlu menunggu
                // backoff 8s; header absurd tidak bisa menggantung worker.
                val delay = res.retryAfter?.toLongOrNull()?.times(1000)?.coerceIn(0L, 30_000L)
                    ?: minOf(8000L, 800L * attempt * attempt)
                kotlinx.coroutines.delay(delay)
                attempt++
                continue
            }
            if (res.code == 200) {
                try {
                    val obj = json.parseToJsonElement(res.body).jsonObject
                    if ("result" in obj) {
                        // JSON null (akun belum ada di chain) TIDAK boleh jadi
                        // string "null" — fromHex("null") crash "invalid hex char".
                        val el = obj["result"]
                        val value: String? = when (el) {
                            null, is kotlinx.serialization.json.JsonNull -> null
                            is kotlinx.serialization.json.JsonPrimitive -> el.content
                            else -> el.toString().trim('"')
                        }
                        return@withPermit RpcResult(value, null)
                    }
                    if ("error" in obj) return@withPermit RpcResult(null, obj["error"].toString())
                    return@withPermit RpcResult(null, "rpc: format tak dikenal")
                } catch (e: Exception) {
                    last = RpcResult(null, "rpc: parse error: ${e.message}")
                }
            } else {
                last = RpcResult(null, "rpc: http ${res.code} ${res.error ?: ""}")
                return@withPermit last
            }
            attempt++
        }
        last
    }

    /** Saldo native free balance via state_getStorage System.Account (spec 03 §1.5). */
    suspend fun freeBalance(address: String, proxy: ProxySpec? = null): RpcResult {
        val key = systemAccountKey(address)
        return rpc("state_getStorage", listOf(key), proxy)
    }

    /** twox128("System")||twox128("Account")||blake2b128(pubkey)||pubkey.
     *  v1.17.2 FIX: hash key = blake2b-128 ASLI (digest 16 byte, hasher
     *  Blake2_128Concat Substrate) — bukan potongan blake2b256 yang salah
     *  sejak awal dan membuat semua query saldo mengembalikan null. */
    fun systemAccountKey(address: String): String {
        val pub = com.flop.airdrop.crypto.Ss58Codec.decode(address).second
        val prefix = com.flop.airdrop.crypto.Hashing.twox128("System".toByteArray()) +
            com.flop.airdrop.crypto.Hashing.twox128("Account".toByteArray())
        val hash = com.flop.airdrop.crypto.Hashing.blake2b128(pub)
        return com.flop.airdrop.crypto.Hashing.toHex0x(prefix + hash + pub)
    }

    /** Decode free balance u128 LE dari AccountInfo hex (spec 03 §1.6).
     *  v1.17.2: null/kosong = akun BELUM ADA di chain → saldo memang 0 —
     *  tapi dipisahkan dari decode-gagal agar pemanggil bisa membedakan
     *  "akun tidak ada" (null-safe, return "0") dari "data tidak bisa
     *  dibaca" (return null → error, BUKAN saldo 0). */
    fun decodeFreeBalance(storageHex: String?): String? {
        if (storageHex == null) return null
        val trimmed = storageHex.trim().trim('"')
        if (trimmed.isEmpty() || trimmed.equals("null", true)) return null
        val bytes = com.flop.airdrop.crypto.Hashing.fromHex(trimmed)
        if (bytes.size < 32) return null
        // AccountInfo: nonce u32, consumers u32, providers u32, sufficients u32 (offset 0..16), free u128 @16
        val free = ByteArray(16)
        System.arraycopy(bytes, 16, free, 0, 16)
        // u128 LE -> BigInteger
        var v = java.math.BigInteger.ZERO
        for (i in 15 downTo 0) {
            v = v.shiftLeft(8).or(java.math.BigInteger.valueOf(free[i].toLong() and 0xFF))
        }
        return v.toString()
    }

    /** Format unit raw -> FLOP. Default 18 decimals (FLOP testnet /chain: decimals=18). */
    fun formatUnits(raw: String, decimals: Int = 18): String {
        val v = raw.toBigDecimalOrNull() ?: return "0"
        return v.divide(java.math.BigDecimal.TEN.pow(decimals)).toPlainString()
    }

    // ============ Faucet metadata ============
    // v1.10: + param proxy — genesis/limits ikut proxy aktivitas Faucet
    // (sebelumnya funnel satu-satunya tanpa proxy).
    // v1.13 FIX (audit 03 P0 #2 + P2): cache TIDAK LAGI global per-instance —
    // key menyertakan faucetUrl DAN proxy (toString ProxySpec direduksi ke
    // scheme://host:port, aman). Bug lama: ganti faucet URL (devnet↔testnet)
    // atau ganti proxy dalam satu sesi → cache masih memakai genesis
    // jaringan/egress lama; jalur SIGN force-refresh dari koneksi direct
    // menimpa cache yang dipakai klaim proxy (privacy leak + signature ditolak).

    private val chainCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()
    private val limitsCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()

    private fun cacheKey(faucetUrl: String, proxy: ProxySpec?): String =
        "$faucetUrl|${proxy?.toString() ?: "direct"}"

    suspend fun faucetChain(
        faucetUrl: String,
        cacheSec: Long,
        force: Boolean = false,
        proxy: ProxySpec? = null,
    ): JsonObject? {
        val now = System.currentTimeMillis()
        val key = cacheKey(faucetUrl, proxy)
        val cached = chainCache[key]
        if (!force && cached != null && now - cached.first < cacheSec * 1000) {
            return cached.second
        }
        val res = httpJson("$faucetUrl/chain", proxy = proxy)
        if (res.code != 200) return cached?.second
        val obj = jsonIgnore.parseToJsonElement(res.body).let { it as? JsonObject } ?: return cached?.second
        chainCache[key] = now to obj
        return obj
    }

    suspend fun faucetLimits(
        faucetUrl: String,
        cacheSec: Long,
        force: Boolean = false,
        proxy: ProxySpec? = null,
    ): JsonObject? {
        val now = System.currentTimeMillis()
        val key = cacheKey(faucetUrl, proxy)
        val cached = limitsCache[key]
        if (!force && cached != null && now - cached.first < cacheSec * 1000) {
            return cached.second
        }
        val res = httpJson("$faucetUrl/limits", proxy = proxy)
        if (res.code != 200) return cached?.second
        val obj = jsonIgnore.parseToJsonElement(res.body).let { it as? JsonObject } ?: return cached?.second
        limitsCache[key] = now to obj
        return obj
    }

    // ============ Voucher API (flopmesh) ============

    suspend fun fetchVoucherSummary(address: String, proxy: ProxySpec? = null): HttpResult =
        httpJson("$FLOPMESH_URL/api/vouchers?address=$address", proxy = proxy)

    suspend fun fetchSessionOffers(proxy: ProxySpec? = null): HttpResult =
        httpJson("$FLOPMESH_URL/api/session-offers", proxy = proxy)

    suspend fun fetchMinerCatalog(proxy: ProxySpec? = null): HttpResult =
        httpJson("$FLOPMESH_URL/api/miners", proxy = proxy)

    suspend fun fetchPublicIp(proxy: ProxySpec? = null, timeoutSec: Long = 12): String? {
        val res = httpJson(IP_CHECK_URL, proxy = proxy, timeoutSec = timeoutSec)
        return if (res.code == 200) res.body.trim().takeIf { it.isNotEmpty() } else null
    }

    /**
     * v1.20: GET headers-only (tanpa body) — dipakai probe challenge auth
     * miner /session/info (401 + header x-flop-session-challenge). Return map
     * header lowercase→nilai, atau null saat gagal jaringan.
     */
    suspend fun httpJsonHead(url: String, proxy: ProxySpec? = null, timeoutSec: Long = 15): Map<String, String>? =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url).head().build()
                client(proxy, timeoutSec).newCall(req).execute().use { r ->
                    val out = HashMap<String, String>()
                    for ((k, v) in r.headers) out[k.lowercase()] = v
                    out
                }
            } catch (e: Exception) {
                null
            }
        }
}

data class HttpResult(
    val code: Int,
    val body: String,
    val retryAfter: String? = null,
    val error: String? = null,
)

data class RpcResult(
    val result: String?,
    val error: String?,
)
