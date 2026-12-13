package com.flop.airdrop.network

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
 */
class FlopNetwork(
    private val settingsRpcUrl: () -> String,
    private val connectTimeoutSec: Long = 15,
    private val callTimeoutSec: Long = 60,
) {
    companion object {
        const val FLOPMESH_URL = "https://flopmesh.com"
        const val FLOPSCAN_URL = "https://testnet.flopscan.io"
        private const val IP_CHECK_URL = "https://api.ipify.org"

        /** Semaphore global RPC (server menolak >8 koneksi paralel). */
        private val rpcSlots = Semaphore(8)
        private val jsonIgnore = Json { ignoreUnknownKeys = true }

        /**
         * Cache client direct. v1.10 FIX: key MENYERTAKAN timeout — sebelumnya
         * client pertama terkunci selamanya sehingga request lain berjalan
         * dengan timeout yang salah. Map kecil (2-4 entry umum).
         */
        private val directClients = ConcurrentHashMap<String, OkHttpClient>()

        /** Cache client per-proxy — key penuh (scheme+host+port+user+timeout). */
        private val proxyClients = ConcurrentHashMap<String, OkHttpClient>()

        /** HttpClientFactory.shared untuk direct (tanpa proxy) + pool 4 koneksi. */
        private fun directBuild(timeoutSec: Long): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .connectionPool(okhttp3.ConnectionPool(4, 30, TimeUnit.SECONDS))
                .retryOnConnectionFailure(true)
                .build()

        fun direct(timeoutSec: Long, callSec: Long): OkHttpClient =
            directClients.computeIfAbsent("direct/$timeoutSec") { directBuild(timeoutSec) }
    }

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * v1.10 FIX cache proxy: key kini MENYERTAKAN username/password + timeout.
     * Bug lama: key hanya "scheme://host:port/timeout" — dua proxy berbeda
     * kredensial pada host:port sama SALING MENIMPA (kredensial pertama menang,
     * auth gagal acak). Key penuh (raw unik per baris) + timeout.
     */
    fun client(proxy: ProxySpec?, timeoutSec: Long = callTimeoutSec): OkHttpClient =
        if (proxy == null) direct(timeoutSec, timeoutSec)
        else proxyClients.computeIfAbsent(
            "${proxy.scheme}://${proxy.host}:${proxy.port}/u=${proxy.username ?: "-"}/t=$timeoutSec"
        ) {
            HttpClientFactory.build(proxy, connectTimeoutSec, timeoutSec)
        }

    // ============ Generic HTTP ============

    suspend fun httpJson(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        proxy: ProxySpec? = null,
        timeoutSec: Long = callTimeoutSec,
    ): HttpResult {
        val req = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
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
        var attempt = 0
        var last: RpcResult = RpcResult(null, "rpc: no attempt")
        while (attempt < 4) {
            val res = httpJson(rpcUrl, "POST", payload, mapOf("Content-Type" to "application/json"), proxy)
            if (res.code == 429 || res.code == 503) {
                val delay = minOf(8000L, 800L * attempt * attempt)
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

    /** twox128("System")||twox128("Account")||blake2b128(pubkey)||pubkey. */
    fun systemAccountKey(address: String): String {
        val pub = com.flop.airdrop.crypto.Ss58Codec.decode(address).second
        val prefix = com.flop.airdrop.crypto.Hashing.twox128("System".toByteArray()) +
            com.flop.airdrop.crypto.Hashing.twox128("Account".toByteArray())
        val hash = com.flop.airdrop.crypto.Hashing.blake2b256(pub).copyOfRange(0, 16)
        return com.flop.airdrop.crypto.Hashing.toHex0x(prefix + hash + pub)
    }

    /** Decode free balance u128 LE dari AccountInfo hex (spec 03 §1.6).
     *  Null/kosong = akun belum ada di chain → saldo 0 (bukan error hex). */
    fun decodeFreeBalance(storageHex: String?): String? {
        if (storageHex == null) return "0"
        val trimmed = storageHex.trim().trim('"')
        if (trimmed.isEmpty() || trimmed.equals("null", true)) return "0"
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
    // (sebelumnya funnel satu-satunya tanpa proxy). Cache tetap global
    // (metadata chain jarang berubah, aman lintas aktivitas).

    private var chainCache: Pair<Long, JsonObject>? = null
    private var limitsCache: Pair<Long, JsonObject>? = null

    suspend fun faucetChain(
        faucetUrl: String,
        cacheSec: Long,
        force: Boolean = false,
        proxy: ProxySpec? = null,
    ): JsonObject? {
        val now = System.currentTimeMillis()
        if (!force && chainCache != null && now - chainCache!!.first < cacheSec * 1000) {
            return chainCache!!.second
        }
        val res = httpJson("$faucetUrl/chain", proxy = proxy)
        if (res.code != 200) return chainCache?.second
        val obj = jsonIgnore.parseToJsonElement(res.body).let { it as? JsonObject } ?: return chainCache?.second
        chainCache = now to obj
        return obj
    }

    suspend fun faucetLimits(
        faucetUrl: String,
        cacheSec: Long,
        force: Boolean = false,
        proxy: ProxySpec? = null,
    ): JsonObject? {
        val now = System.currentTimeMillis()
        if (!force && limitsCache != null && now - limitsCache!!.first < cacheSec * 1000) {
            return limitsCache!!.second
        }
        val res = httpJson("$faucetUrl/limits", proxy = proxy)
        if (res.code != 200) return limitsCache?.second
        val obj = jsonIgnore.parseToJsonElement(res.body).let { it as? JsonObject } ?: return limitsCache?.second
        limitsCache = now to obj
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
