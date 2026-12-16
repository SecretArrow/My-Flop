package com.flop.airdrop.network

import com.flop.airdrop.crypto.KeyPairFlop
import com.flop.airdrop.crypto.Hashing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Faucet client — port claimAgentFundsCore/claimTestnetFaucet (spec 02).
 *
 * Request: POST {FAUCET_URL}/v1/testnet/agent-claims
 * Body: {"address","nonce","signature"} + header browser-like.
 * Signature: sr25519 atas "flop-faucet-agent/v1|<genesisHash>|<address>|<nonce>",
 * hex 0x-prefixed. Nonce: desimal kanonik epoch-ms monotonic per wallet.
 */
class FaucetClient(
    private val network: FlopNetwork,
    private val faucetUrl: () -> String,
) {

    private val json = Json { ignoreUnknownKeys = true }

    data class ClaimResult(
        val httpCode: Int,
        val ok: Boolean = false,
        val txHash: String? = null,
        val refusal: String? = null,
        val reason: String? = null,
        val retryAfterSec: Long? = null,
        /** Receipt klaim asinkron (202) — dipakai pollAsyncClaim; paritas SDK. */
        val receipt: String? = null,
        val body: String = "",
    )

    companion object {
        const val CLAIM_PATH = "/v1/testnet/agent-claims"
        private val CANONICAL_NONCE = Regex("^(0|[1-9][0-9]{0,18})$")
    }

    fun canonicalNonce(tsMs: Long): String {
        val n = tsMs.toString()
        return if (CANONICAL_NONCE.matches(n)) n else "0"
    }

    /**
     * Kirim klaim faucet. genesisHash dari GET /chain.
     * nonce harus kanonik desimal (epoch-ms).
     *
     * v1.17.1 (paritas SDK faucet.js 0.17.1): bila chainInfo (GET /chain)
     * melaporkan `asyncClaims == true`, body klaim diberi `"async":true` —
     * faucet menjawab 202 + `receipt` (0x + 32 hex) dan transfer dieksekusi
     * asinkron. [pollAsyncClaim] memeriksa `{CLAIM_PATH}/status` dengan
     * header `Authorization: Bearer <receipt>`.
     */
    suspend fun claim(
        walletAddress: String,
        nonce: String,
        signatureHex: String,
        userAgent: String?,
        proxy: ProxySpec? = null,
        timeoutSec: Long = 60,
        asyncClaims: Boolean = false,
    ): ClaimResult {
        val asyncField = if (asyncClaims) ",\"async\":true" else ""
        val body = """{"address":"$walletAddress","nonce":"$nonce","signature":"$signatureHex"$asyncField}"""
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("Origin", faucetUrl())
            put("Referer", faucetUrl() + "/")
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "cors")
            put("Sec-Fetch-Site", "same-origin")
            put("Accept", "application/json, text/plain, */*")
            put("User-Agent", userAgent ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36")
        }
        val res = network.httpJson(
            faucetUrl() + CLAIM_PATH, "POST", body, headers, proxy, timeoutSec
        )
        return parseClaimResponse(res)
    }

    /**
     * Poll klaim asinkron (paritas SDK faucet.js postFunding 202-loop):
     * GET {faucet}/v1/testnet/agent-claims/status dengan Bearer receipt.
     * 200 → hasil final; 202/503-busy → masih pending (retryAfterSec);
     * null → caller memanggil lagi setelah delay.
     */
    suspend fun pollAsyncClaim(
        receipt: String,
        userAgent: String?,
        proxy: ProxySpec? = null,
        timeoutSec: Long = 30,
    ): ClaimResult? {
        val headers = buildMap {
            put("Authorization", "Bearer $receipt")
            put("Accept", "application/json, text/plain, */*")
            put("Origin", faucetUrl())
            put("Referer", faucetUrl() + "/")
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "cors")
            put("Sec-Fetch-Site", "same-origin")
            if (userAgent != null) put("User-Agent", userAgent)
        }
        val res = network.httpJson(
            faucetUrl() + CLAIM_PATH + "/status", "GET", null, headers, proxy, timeoutSec
        )
        return parseClaimResponse(res)
    }

    fun parseClaimResponse(res: HttpResult): ClaimResult {
        val obj = try {
            if (res.body.isNotEmpty()) json.parseToJsonElement(res.body).jsonObject else JsonObject(emptyMap())
        } catch (e: Exception) { JsonObject(emptyMap()) }

        val tx = obj["txHash"]?.toString()?.trim('"')
            ?: obj["tx"]?.toString()?.trim('"')
            ?: obj["hash"]?.toString()?.trim('"')
        // v1.17.1 (paritas SDK faucet.js): receipt 202 — "0x" + 32 hex,
        // dipakai untuk poll {CLAIM_PATH}/status (Bearer).
        val receipt = obj["receipt"]?.toString()?.trim('"')
            ?.takeIf { Regex("^0x[0-9a-fA-F]{32}$").matches(it) }
        val reason = obj["reason"]?.toString()?.trim('"')
            ?: obj["message"]?.toString()?.trim('"')
            ?: obj["error"]?.toString()?.trim('"')
        // v1.8.2: server testnet mengirim 503 dengan body {"reason":"faucet_busy"}
        // TANPA field refusal/code — baca reason sebagai refusal supaya tidak
        // salah klasifikasi PENDING (delay 60s) padahal seharusnya BUSY (5s).
        // Paritas referensi main.js:5920-5922 (reason body + retryAfterSeconds).
        val refusal = obj["refusal"]?.toString()?.trim('"')
            ?: obj["code"]?.toString()?.trim('"')
            ?: if (reason == "faucet_busy") "faucet_busy" else null
        // v1.8.2: retryAfterSeconds di body dibaca sebagai fallback header
        // (referensi main.js:5922: header OR body.retryAfterSeconds).
        val retryAfter = res.retryAfter?.toLongOrNull()
            ?: obj["retryAfterSeconds"]?.toString()?.trim('"')?.toLongOrNull()

        return when {
            res.code == 200 && tx != null -> ClaimResult(200, ok = true, txHash = tx, body = res.body)
            res.code == 200 -> ClaimResult(200, ok = true, body = res.body)
            res.code in 500..599 || res.code == 404 -> ClaimResult(
                res.code, refusal = refusal ?: "retry_later", reason = reason,
                retryAfterSec = retryAfter, body = res.body
            )
            res.code == 429 -> ClaimResult(
                429, refusal = refusal ?: "ip_cooldown", reason = reason,
                retryAfterSec = retryAfter, body = res.body
            )
            res.code == 401 -> ClaimResult(
                401, refusal = refusal ?: "claim_signature_invalid", reason = reason, body = res.body
            )
            res.code == 402 -> ClaimResult(
                402, refusal = refusal ?: "agent_daily_cap", reason = reason, body = res.body
            )
            res.code == 409 -> ClaimResult(
                409, refusal = refusal ?: "nonce_reused", reason = reason, body = res.body
            )
            // v1.17.1 (paritas SDK faucet.js 0.17.1 asyncClaims): 202 = klaim
            // DITERIMA tapi transfer belum dieksekusi (receipt diberikan). Bukan
            // FAIL terminal — PENDING (engine retry 60s, nonce & signature sama).
            res.code == 202 -> ClaimResult(
                202, refusal = "grant_pending", reason = reason ?: "claim_accepted_async",
                retryAfterSec = retryAfter, receipt = receipt, body = res.body
            )
            else -> ClaimResult(res.code, refusal = refusal, reason = reason ?: res.error, body = res.body)
        }
    }

    /** Buat payload signature faucet lalu tanda tangani dengan sr25519. */
    fun signClaimPayload(pair: KeyPairFlop, genesisHash: String, address: String, nonce: String): String {
        val msg = "flop-faucet-agent/v1|$genesisHash|$address|$nonce"
        return Hashing.toHex0x(pair.sign(msg.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Klasifikasi outcome (spec 02 §6) — urutan first-match-wins.
     */
    fun classifyOutcome(r: ClaimResult): String = when {
        r.ok -> "OK"
        r.refusal == "faucet_busy" -> "BUSY"
        r.refusal == "ip_cooldown" || r.refusal == "ip_grants_per_day" || r.httpCode == 429 -> "COOLDOWN"
        r.refusal == "grant_pending" || r.httpCode == 503 -> "PENDING"
        r.refusal == "claim_signature_invalid" || r.httpCode == 401 -> "SIGN"
        r.refusal == "agent_daily_cap" || r.httpCode == 402 -> "DAILY_CAP"
        r.refusal == "nonce_reused" -> "RETRY"
        // Ter verifikasi live (testnet, 2026-12): refill ditolak 403 bila grant
        // sebelumnya belum ada spend compute-channel miner yang difinalisasi —
        // transfer biasa TIDAK dihitung. Klass khusus agar pesan ke user jelas.
        r.refusal == "agent_spend_missing" || r.httpCode == 403 -> "SPEND_REQUIRED"
        // v1.17.1 (uji runtime 2026-12-16): 407 = kredensial proxy SALAH/ditolak —
        // bukan penolakan faucet. Harus NET (transient + blacklist proxy + rotasi),
        // bukan FAIL (terminal) — dengan FAIL, proxy kredensial-buruk tidak pernah
        // di-blacklist dan tidak pernah dirotasi, request terus menghantam gateway.
        r.httpCode == 407 -> "NET"
        r.httpCode <= 0 -> "NET"
        else -> "FAIL"
    }

    /**
     * Kategori faucet round (spec 02 §6.2): success/transient/terminal.
     */
    fun classifyRound(r: ClaimResult): String = when (classifyOutcome(r)) {
        "OK" -> "success"
        "BUSY", "COOLDOWN", "PENDING", "RETRY", "NET" -> "transient"
        "SIGN" -> "sign" // rotasi nonce + fallback format; sign error fatal jika berulang
        "SPEND_REQUIRED" -> "terminal" // butuh spend compute-channel dulu — retry tak membantu
        else -> "terminal"
    }
}
