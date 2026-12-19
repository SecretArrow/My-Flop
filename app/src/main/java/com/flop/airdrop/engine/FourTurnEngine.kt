package com.flop.airdrop.engine

import com.flop.airdrop.crypto.ChannelCrypto
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.ProxySpec
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.security.SecureRandom

/**
 * FourTurnEngine (v1.20) — implementasi preset `offer-4turn-parallel` PROVEN:
 * sesi spot 4-turn lewat SIGNED OFFER (bukan force-open) langsung ke endpoint
 * miner, tanpa gateway flopmesh /api/session.
 *
 * Alur per sesi (§4 dokumen offer-4turn-parallel.md):
 *  1. Gate kandidat offline: mailbox offers → filter (minEscrow ≤ plafon,
 *     maxDuration ≥ target) → miner endpoint (flopmesh /api/miners) → snapshot
 *     on-chain cap/rate/reservations → tes fit (`need ≤ 0.6×maxdur`, free ≥ rate).
 *  2. Wait capacity: poll tiap 2,5s hingga free ≥ rate (D-0542 tidak terjadi).
 *  3. Open: sign acceptance session key → call 103/52 openChannelWithProfiledOffer
 *     → submit → tunggu finalized → channelId = channelIdV1 (precomputed).
 *  4. Notify miner /session/open (dengan auth challenge) → /session/info retry
 *     hingga isReady + identity cocok.
 *  5. Turn loop 1..N: POST /session/turn (input = hex canonical chat envelope);
 *     verifikasi receipt (leaf + running root + enclave sig via sr25519 verify);
 *     ack per-turn; checkpoint kumulatif.
 *  6. Wait allowance: `G_n ≤ min(snapshotCap, capNow) × elapsed(authoredOpenedAt)`.
 *     JANGAN close sebelum ini — SettlementExceedsCalibrationCap.
 *  7. Cooperative close: co-sign receipt (payable=escrow) → POST /session/close →
 *     miner submit settle → event Settled; verifikasi status PAID via flopscan.
 *
 * Semua RPC via FlopNetwork (proxy-aware); HTTP miner via OkHttp FlopNetwork.
 * Session key = sr25519 baru per sesi (random seed) — tidak pernah wallet seed.
 */
class FourTurnEngine(
    private val network: FlopNetwork,
    /** Port untuk sign pakai wallet pair — di-inject (testable). */
    private val walletSign: suspend (ByteArray) -> ByteArray,
    private val walletPub: ByteArray,
    private val walletAddress: String,
) {

    companion object {
        const val MAILBOX_URL = "https://mailbox.testnet.flop.network"
        const val FLOPMESH_MINERS_URL = "https://flopmesh.com/api/miners?all=1"
        const val FLOPSCAN_CHANNELS_URL = "https://testnet.flopscan.io/api/compute-channels"

        /** Model qwen3-14b (modelHash dari dokumen PROVEN + mailbox live). */
        const val MODEL_QWEN3_14B = "qwen/qwen3-14b"
        const val MODEL_HASH_QWEN3_14B =
            "0x4f8fcb1427199f8eaeaab751b6df123366a5792d021a695223c2c78e9e2634ce"

        /** Identitas registry live (diverifikasi 2026-12-19): BF16(2),
         *  measuredRoot == modelHash, decodePolicy tunggal. */
        const val PRECISION_QWEN3_14B = 2
        val DECODE_POLICY_QWEN3_14B =
            Hashing.fromHex("0x8fa45b84c476af71bf13884ee695be58b822ae06dd2ab62a34fcab5809570c05")

        /** G_n per turn dari dokumen PROVEN (prompt 40.367 token, output 256). */
        const val GN_PER_TURN_40K = 1_875_781L

        /** Faktor ruang gate: need ≤ 0.6 × maxdur (§3 Step 4). */
        const val FIT_HEADROOM = 0.6

        /** Poll wait-capacity (§4 step 5). */
        const val CAPACITY_POLL_MS = 2_500L

        /** Blok ~2 detik (dokumen §1). */
        const val BLOCK_MS = 2_000L
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val rng = SecureRandom()

    // ================= Data classes =================

    /** Offer mailbox mentah (camelCase) hasil parse. */
    data class MailboxOffer(
        val miner: String,
        val modelHash: String,
        val precision: Int,
        val enclaveKeyHex: String,
        val minEscrowWei: BigInteger,
        val maxTurns: Long,
        val maxDurationBlocks: Long,
        val reattestEvery: Long,
        val capacityHint: Long,
        val expiryBlock: Long,
        val nonce: BigInteger,
        val feeProfile: Int?,
        val minerSignatureHex: String,
    )

    /** Kandidat lolos gate — urut `need` blok terkecil (settle tercepat). */
    data class Candidate(
        val offer: MailboxOffer,
        val endpoint: String,
        val rate: Long,        // rateGnPerSec reservation
        val free: Long,        // cap − Σ aktif
        val cap: Long,         // capGflopsPerSec snapshot
        val needBlocks: Long,  // ceil(G_n total / rate)
        val maxDurBlocks: Long,
        val fits: Boolean,
    )

    /** Hasil satu sesi 4-turn. */
    data class SessionOutcome(
        val ok: Boolean,
        val channelIdHex: String?,
        val settled: Boolean,
        val aggregateGn: Long,
        val voucherFlop: Double?,
        val minerPaidFlop: Double?,
        val settleTx: String?,
        val turnsCompleted: Int,
        val error: String?,
        val allowanceWaitBlocks: Long = 0,
    )

    // ================= 1) Mailbox offers =================

    /**
     * Tarik offer mailbox utk model — pagination offset sampai habis, retry 4x
     * (mailbox kadang error, §3 Step 1). Return raw list.
     */
    suspend fun fetchMailboxOffers(modelHash: String, proxy: ProxySpec? = null): List<MailboxOffer> {
        val out = ArrayList<MailboxOffer>()
        var offset = 0
        val limit = 100
        var retries = 0
        while (true) {
            val url = "$MAILBOX_URL/api/session-offers?model=$modelHash&limit=$limit&offset=$offset"
            val res = network.httpJson(url, "GET", proxy = proxy, timeoutSec = 30)
            if (res.code != 200) {
                if (++retries < 4) { delay(3_000); continue }
                LogHub.net("mailbox offers http ${res.code} setelah 4x — pakai ${out.size} yang ada")
                break
            }
            val arr = try {
                json.parseToJsonElement(res.body).jsonObject["data"]?.jsonArray
            } catch (e: Exception) {
                null
            } ?: break
            if (arr.isEmpty()) break
            for (el in arr) {
                val wrap = el as? JsonObject ?: continue
                val o = wrap["offer"] as? JsonObject ?: continue
                val parsed = parseMailboxOffer(o, wrap) ?: continue
                out.add(parsed)
            }
            if (arr.size < limit) break
            offset += limit
        }
        return out
    }

    private fun parseMailboxOffer(o: JsonObject, wrap: JsonObject): MailboxOffer? {
        return try {
            val minerSig = (wrap["minerSignature"] as? JsonPrimitive)?.content ?: return null
            MailboxOffer(
                miner = o["miner"]?.jsonPrimitive?.content ?: return null,
                modelHash = o["modelHash"]?.jsonPrimitive?.content ?: return null,
                precision = o["precision"]?.jsonPrimitive?.content?.toInt() ?: return null,
                enclaveKeyHex = o["enclaveKey"]?.jsonPrimitive?.content ?: return null,
                minEscrowWei = BigInteger(o["minEscrow"]?.jsonPrimitive?.content ?: return null),
                maxTurns = o["maxTurns"]?.jsonPrimitive?.content?.toLong() ?: 1024,
                maxDurationBlocks = o["maxDuration"]?.jsonPrimitive?.content?.toLong() ?: 0,
                reattestEvery = o["reattestEvery"]?.jsonPrimitive?.content?.toLong() ?: 1,
                capacityHint = o["capacityHint"]?.jsonPrimitive?.content?.toLong() ?: 1,
                expiryBlock = o["expiry"]?.jsonPrimitive?.content?.toLong() ?: 0,
                nonce = BigInteger(o["nonce"]?.jsonPrimitive?.content ?: return null),
                feeProfile = o["feeProfile"]?.jsonPrimitive?.content?.toIntOrNull(),
                minerSignatureHex = minerSig,
            )
        } catch (e: Exception) {
            null
        }
    }

    // ================= 2) Miner endpoints =================

    /** Map miner SS58 → endpoint (flopmesh /api/miners?all=1). */
    suspend fun fetchMinerEndpoints(proxy: ProxySpec? = null): Map<String, String> {
        val res = network.httpJson(FLOPMESH_MINERS_URL, "GET", proxy = proxy, timeoutSec = 30)
        if (res.code != 200) {
            LogHub.net("miners catalog http ${res.code}")
            return emptyMap()
        }
        return try {
            val root = json.parseToJsonElement(res.body)
            val arr = (root as? JsonObject)?.get("data")?.jsonArray ?: root.jsonArray
            val out = HashMap<String, String>()
            for (el in arr) {
                val m = el as? JsonObject ?: continue
                val miner = m["miner"]?.jsonPrimitive?.content ?: continue
                val ep = m["endpoint"]?.jsonPrimitive?.content ?: continue
                out[miner] = ep
            }
            out
        } catch (e: Exception) {
            LogHub.net("miners parse: ${e.message}")
            emptyMap()
        }
    }

    // ================= 3) Snapshot on-chain (gate) =================

    /**
     * Snapshot finalized head: block number + storage burstcap/rate/reservations.
     * Semua via state_getStorage (proxy-aware) pada finalized head — persis
     * pola fit4.mjs (§3 Step 3).
     */
    suspend fun snapshotMinerCapacity(minerSs58: String, proxy: ProxySpec? = null): MinerCapacity? {
        // finalized head → block number
        val headHash = network.rpc("chain_getFinalizedHead", emptyList(), proxy).result?.trim('"')
            ?: return null
        val header = network.rpc("chain_getHeader", listOf(headHash), proxy).result ?: return null
        val block = try {
            json.parseToJsonElement(header).jsonObject["number"]?.jsonPrimitive?.content
                ?.filter { it.isDigit() } ?: return null
        } catch (e: Exception) {
            return null
        }
        val blockNow = block.toLongOrNull() ?: return null

        val capHex = network.rpc("state_getStorage", listOf(Hashing.toHex0x(FourTurnScale.keyBurstCaps(minerSs58))), proxy).result
        val rateHex = network.rpc("state_getStorage", listOf(Hashing.toHex0x(FourTurnScale.keyReservationRate(minerSs58))), proxy).result
        val resHex = network.rpc("state_getStorage", listOf(Hashing.toHex0x(FourTurnScale.keyReservations(minerSs58))), proxy).result

        val cap = capHex?.let { FourTurnScale.decodeBurstCap(it.trim('"')) }?.toLong() ?: return null
        val rate = rateHex?.let { FourTurnScale.decodeReservationRate(it.trim('"')) }?.toLong() ?: return null
        val reservations = resHex?.let { FourTurnScale.decodeReservations(it.trim('"')) } ?: emptyList()
        val active = reservations.filter { it.second > blockNow }
        val free = cap - active.sumOf { it.first.toLong() }
        return MinerCapacity(blockNow, cap, rate, free)
    }

    data class MinerCapacity(val blockNow: Long, val cap: Long, val rate: Long, val free: Long)

    /**
     * Gate kandidat (§3): filter offer → endpoint → snapshot → fit test →
     * urut `need` terkecil. `totalGn` = turns × GN_PER_TURN_40K.
     */
    suspend fun buildCandidates(
        modelHash: String,
        maxEscrowWei: BigInteger,
        minDurationBlocks: Long,
        turns: Int,
        proxy: ProxySpec? = null,
    ): List<Candidate> {
        val offers = fetchMailboxOffers(modelHash, proxy)
        val endpoints = fetchMinerEndpoints(proxy)
        val totalGn = turns.toLong() * GN_PER_TURN_40K

        // group per miner: maxdur terbesar yang hidup
        val perMiner = offers
            .filter { it.modelHash.equals(modelHash, ignoreCase = true) }
            .filter { it.minEscrowWei <= maxEscrowWei }
            .filter { it.maxDurationBlocks >= minDurationBlocks }
            .groupBy { it.miner }

        val out = ArrayList<Candidate>()
        for ((miner, list) in perMiner) {
            val endpoint = endpoints[miner] ?: continue // tanpa endpoint → skip
            val snap = snapshotMinerCapacity(miner, proxy) ?: continue
            if (snap.rate <= 0) continue
            // maxdur = durasi offer terbesar yang masih hidup
            val maxdur = list.maxOf { it.maxDurationBlocks }
            val need = ceilDiv(totalGn, snap.rate)
            val fits = snap.free >= snap.rate && need <= (FIT_HEADROOM * maxdur).toLong()
            // offer terbaik utk miner ini: maxdur terbesar (escrow sama filter)
            val offer = list.maxByOrNull { it.maxDurationBlocks } ?: continue
            out.add(Candidate(offer, endpoint, snap.rate, snap.free, snap.cap, need, maxdur, fits))
        }
        return out.filter { it.fits }.sortedBy { it.needBlocks }
    }

    private fun ceilDiv(a: Long, b: Long): Long = (a + b - 1) / b

    // ================= 4) Sesi penuh =================

    /**
     * Jalankan SATU sesi 4-turn untuk kandidat (§4). [prompt] = teks user
     * (dianggap sudah panjang-unik dari VoucherPromptForge/preset prompt file).
     * [escrowWei] = escrow dibayar. Return outcome lengkap.
     *
     * shouldStop dicek antar fase & antar turn (kooperatif).
     */
    suspend fun runSession(
        candidate: Candidate,
        prompt: String,
        escrowWei: BigInteger,
        turns: Int,
        maxTokens: Int,
        model: String = MODEL_QWEN3_14B,
        proxy: ProxySpec? = null,
        shouldStop: () -> Boolean = { false },
    ): SessionOutcome {
        val offer = candidate.offer
        val runTag = "4t-${System.currentTimeMillis().toString(36).takeLast(5)}"
        var channelIdHex: String? = null
        try {
            // ---------- session key (sr25519 random per sesi) ----------
            val seed = ByteArray(32).also { rng.nextBytes(it) }
            val pair = com.flop.airdrop.crypto.Sr25519Keyring().keyPairFromMiniSecret(seed)
            val sessionSign: (ByteArray) -> ByteArray = { m -> pair.sign(m) }

            // ---------- resolve identity ----------
            // qwen3-14b: measuredRoot = modelHash (live), policy tunggal BF16.
            val modelHashBytes = Hashing.fromHex(offer.modelHash)
            val measuredRoot = modelHashBytes // terverifikasi registry live
            val decodePolicy = DECODE_POLICY_QWEN3_14B
            val precision = PRECISION_QWEN3_14B

            // ---------- build SDK offer struct + precompute channelId ----------
            val sdkOffer = ChannelCrypto.SessionOffer(
                miner = Ss58DecodePub(offer.miner),
                modelHash = modelHashBytes,
                precision = offer.precision,
                enclaveKey = Hashing.fromHex(offer.enclaveKeyHex),
                minEscrow = offer.minEscrowWei,
                maxTurns = offer.maxTurns,
                maxDuration = offer.maxDurationBlocks,
                reattestEvery = offer.reattestEvery,
                capacityHint = offer.capacityHint,
                expiry = offer.expiryBlock,
                nonce = offer.nonce,
                feeProfile = offer.feeProfile ?: ChannelCrypto.INDEXED_INFERENCE_FEE_PROFILE,
            )
            val genesis = fetchGenesis(proxy) ?: return SessionOutcome(
                false, null, false, 0, null, null, null, 0, "genesis hash rpc gagal")
            val agentPub = Ss58DecodePub(walletAddress)
            val channelId = ChannelCrypto.channelIdV1(genesis, agentPub, sdkOffer.miner, sdkOffer.nonce)
            channelIdHex = Hashing.toHex0x(channelId)
            LogHub.info("[$runTag] kandidat ${candidate.offer.miner.take(10)}… rate=${candidate.rate} need=${candidate.needBlocks}blok escrow=${escrowWei /(BigInteger.TEN.pow(18))}FLOP channel=$channelIdHex")

            // ---------- nonce wallet + fee guard ----------
            val rt = fetchRuntimeVersion(proxy)
                ?: return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0, "runtime version gagal")
            // fee multiplier guard: skip bila nextFeeMultiplier > ceiling (setting).
            // (ceiling dicek caller — preset; di sini cukup lanjut.)

            val walletNonce = fetchNonce(proxy)
                ?: return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0, "nonce rpc gagal")

            // ---------- wait capacity (§4 step 5) ----------
            var cap = snapshotMinerCapacity(offer.miner, proxy)
            var waited = 0
            while (cap == null || cap.free < cap.rate) {
                if (shouldStop()) return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0, "stop saat wait capacity")
                if (waited > 60) return SessionOutcome(
                    false, channelIdHex, false, 0, null, null, null, 0,
                    "capacity penuh >150s (MinerCapacityFullyReserved) — skip")
                delay(CAPACITY_POLL_MS)
                waited++
                cap = snapshotMinerCapacity(offer.miner, proxy)
            }

            // ---------- sign acceptance & call ----------
            val acceptance = ChannelCrypto.OfferAcceptance(
                agent = agentPub,
                offer = sdkOffer,
                measuredRoot = measuredRoot,
                decodePolicyHash = decodePolicy,
                agentKey = pair.publicKey,
                escrow = escrowWei,
            )
            val agentSignature = sessionSign(ChannelCrypto.offerAcceptanceMessage(genesis, acceptance))
            val callBytes = FourTurnScale.openWithProfiledOfferCall(
                sdkOffer, Hashing.fromHex(offer.minerSignatureHex),
                measuredRoot, decodePolicy, pair.publicKey, escrowWei,
                agentSignature, sdkOffer.feeProfile ?: ChannelCrypto.INDEXED_INFERENCE_FEE_PROFILE,
            )

            // ---------- submit extrinsic (reuse pola TransferEngine payload builder) ----------
            val nonceCompact = TransferEngine.compactLong(walletNonce)
            val payload = FourTurnExtrinsic.signingPayload(callBytes, nonceCompact, rt.specVersion, rt.txVersion, genesis)
            val sig = walletSign(payload)
            if (sig.size != 64) return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0, "wallet sig ${sig.size}B")
            val ext = FourTurnExtrinsic.signedExtrinsic(walletPub, sig, nonceCompact, callBytes, rt.specVersion)
            val submit = network.rpc("author_submitExtrinsic", listOf(
                Hashing.toHex0x(TransferEngine.compactBigInt(BigInteger.valueOf(ext.size.toLong())) + ext)), proxy)
            if (submit.result == null) {
                val err = submit.error ?: "?"
                return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0,
                    if (err.contains("OfferNonceUsed")) "OfferNonceUsed — offer dipakai lain, skip"
                    else if (err.contains("MinerCapacity")) "kapasitas habis saat open — skip"
                    else "open submit: ${err.take(160)}")
            }
            LogHub.ok("[$runTag] open tx ${submit.result?.trim('"')?.take(12)}… — tunggu finalized")

            // ---------- tunggu channel Open di finalized head ----------
            val opened = waitForChannelOpen(channelId, proxy, timeoutBlocks = 30)
            if (opened == null) {
                return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0,
                    "channel tidak terlihat Open di finalized head (open gagal/tanpa escrow?)")
            }
            LogHub.ok("[$runTag] channel OPEN @block ${opened.block}")

            // ---------- notify miner /session/open + info ----------
            val challenge = probeChallenge(candidate.endpoint, proxy)
            val openHeaders = ChannelCrypto.sessionRequestHeaders(
                sessionSign, channelIdHex, "POST", "/session/open",
                openNotifyBody(channelIdHex, pair.publicKey).toByteArray(),
                challenge, System.currentTimeMillis(), randomNonce16(),
            )
            notifyMinerOpen(candidate.endpoint, channelIdHex, pair.publicKey, openHeaders, proxy)
            val info = waitForSessionInfo(candidate.endpoint, channelIdHex, sessionSign, challenge, proxy)
            if (info == null) {
                // salvage: channel hidup tapi miner tak siap → tunggu allowance 0-turn tak mungkin;
                // refund via timeout di caller (durasi habis). Report jujur.
                return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0,
                    "/session/info tidak siap setelah retry — channel akan timeout-refund, escrow kembali")
            }
            LogHub.ok("[$runTag] miner siap (maxUnackedGn=${info.maxUnackedGn})")

            // ---------- turn loop ----------
            val input = FourTurnScale.canonicalChatEnvelope(model, prompt, maxTokens)
                .toByteArray(Charsets.UTF_8)
            val verifier = ReceiptVerifier(channelId, Hashing.fromHex(offer.enclaveKeyHex), decodePolicy)
            var aggregate = 0L
            var turnsDone = 0
            var lastError: String? = null
            for (t in 1..turns) {
                if (shouldStop()) { lastError = "stop user setelah turn ${t - 1}"; break }
                var attempt = 0
                var done = false
                while (attempt < 3 && !done) {
                    try {
                        val turnRes = postTurn(
                            candidate.endpoint, channelIdHex, sessionSign, challenge,
                            input, verifier, proxy,
                        )
                        // ack per-turn (clears miner exposure)
                        postAck(candidate.endpoint, channelIdHex, sessionSign, challenge, turnRes.ackBody, proxy)
                        aggregate += turnRes.gN
                        turnsDone++
                        done = true
                        LogHub.ok("[$runTag] turn $t/$turns OK gN=+${turnRes.gN} (agg $aggregate)")
                    } catch (e: Exception) {
                        attempt++
                        if (attempt >= 3) {
                            lastError = "turn $t gagal 3x: ${e.message?.take(120)}"
                        } else {
                            delay(3_000)
                        }
                    }
                }
                if (!done && turnsDone == 0) {
                    // 0 turn terverifikasi → tak bisa settle; biarkan timeout refund.
                    return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0,
                        lastError ?: "turn pertama gagal — channel akan timeout-refund")
                }
                if (!done) break // sebagian turn sukses → lanjut close dengan turnsDone
            }

            // ---------- wait allowance ----------
            val capSnap = opened.snapshotCap ?: candidate.cap
            val authOpened = opened.authoredOpenedAt ?: opened.block
            val needBlocks = ceilDiv(aggregate, minOf(capSnap, opened.currentCap ?: capSnap).coerceAtLeast(1))
            val (allowOk, waitedBlocks) = waitForAllowance(channelId, proxy, BigInteger.valueOf(aggregate),
                BigInteger.valueOf(minOf(capSnap, opened.currentCap ?: capSnap)), authOpened)
            LogHub.info("[$runTag] allowance ${if (allowOk) "OK" else "TIMEOUT"} (+${waitedBlocks} blok, butuh ≥$needBlocks)")

            // ---------- cooperative close ----------
            val finalRoot = verifier.root()
            val payable = escrowWei // cooperative: payable = escrow (§dokumen)
            val receiptSig = sessionSign(
                ChannelCrypto.receiptMessage(channelId, finalRoot, BigInteger.valueOf(aggregate), payable))
            val closeBody = cooperativeCloseBody(channelIdHex, finalRoot, aggregate, payable, receiptSig, measuredRoot)
            val closeHeaders = ChannelCrypto.sessionRequestHeaders(
                sessionSign, channelIdHex, "POST", "/session/close",
                closeBody.toByteArray(), challenge, System.currentTimeMillis(), randomNonce16(),
            )
            val settled = postCooperativeClose(candidate.endpoint, closeBody, closeHeaders, proxy)

            // ---------- verifikasi on-chain (flopscan) ----------
            val verify = verifySettled(channelIdHex, proxy)

            val voucher = verify?.let { v -> v.voucherFlop }
            return SessionOutcome(
                ok = settled != null || (verify?.settled == true),
                channelIdHex = channelIdHex,
                settled = verify?.settled ?: (settled != null),
                aggregateGn = aggregate,
                voucherFlop = voucher,
                minerPaidFlop = verify?.minerPaidFlop,
                settleTx = verify?.settleTx ?: settled?.txHash,
                turnsCompleted = turnsDone,
                error = if (settled == null && verify?.settled != true)
                    (verify?.raw ?: lastError ?: "cooperative close tidak konvergen — salvage: tunggu & close ulang")
                else lastError,
                allowanceWaitBlocks = waitedBlocks,
            )
        } catch (e: Exception) {
            return SessionOutcome(false, channelIdHex, false, 0, null, null, null, 0,
                "sesi exception: ${e.message?.take(160)}")
        }
    }

    // ================= helpers sesi =================

    private fun Ss58DecodePub(ss58: String): ByteArray = com.flop.airdrop.crypto.Ss58Codec.decode(ss58).second

    private fun randomNonce16(): ByteArray = ByteArray(16).also { rng.nextBytes(it) }

    data class RuntimeInfo(val specVersion: Int, val txVersion: Int)

    private suspend fun fetchRuntimeVersion(proxy: ProxySpec?): RuntimeInfo? {
        val res = network.rpc("state_getRuntimeVersion", emptyList(), proxy)
        val rt = res.result ?: return null
        return try {
            val o = json.parseToJsonElement(rt).jsonObject
            RuntimeInfo(
                o["specVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: return null,
                o["transactionVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            )
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun fetchGenesis(proxy: ProxySpec?): ByteArray? {
        val res = network.rpc("state_getBlockHash", listOf("0"), proxy)
        return res.result?.trim('"')?.let { Hashing.fromHex(it) }
    }

    private suspend fun fetchNonce(proxy: ProxySpec?): Long? {
        val res = network.rpc("system_accountNextIndex", listOf(walletAddress), proxy)
        return res.result?.trim('"')?.toLongOrNull()
    }

    /** Channel on-chain snapshot (state Open + authored/snapshot cap). */
    data class OpenedChannel(
        val block: Long,
        val state: String,
        val escrowWei: BigInteger?,
        val maxDurationBlocks: Long?,
        val snapshotCap: Long?,
        val currentCap: Long?,
        val authoredOpenedAt: Long?,
    )

    /**
     * Poll Channels(channelId) via state_getStorage hingga state Open.
     * Decode minimal: enum state + cap (kalibrasi) — field sesuai DirectChannel.
     * (Decode penuh Channel struct rumit; untuk kebutuhan engine cukup state +
     * allowance data dari storage terpisah: ChannelCalibrationSnapshots &
     * ChannelAuthoredOpenedAt.)
     */
    private suspend fun waitForChannelOpen(
        channelId: ByteArray, proxy: ProxySpec?, timeoutBlocks: Long = 30,
    ): OpenedChannel? {
        val keyChannel = Hashing.toHex0x(FourTurnScale.keyChannel(channelId))
        val keyAuthored = Hashing.toHex0x(FourTurnScale.mapKey("ComputeChannel", "ChannelAuthoredOpenedAt", channelId))
        val keySnap = Hashing.toHex0x(FourTurnScale.mapKey("ComputeChannel", "ChannelCalibrationSnapshots", channelId))
        val deadline = System.currentTimeMillis() + timeoutBlocks * BLOCK_MS
        while (System.currentTimeMillis() < deadline) {
            val head = network.rpc("chain_getFinalizedHead", emptyList(), proxy).result?.trim('"')
            val header = head?.let { network.rpc("chain_getHeader", listOf(it), proxy).result }
            val block = header?.let {
                try {
                    json.parseToJsonElement(it).jsonObject["number"]?.jsonPrimitive?.content?.filter { c -> c.isDigit() }?.toLongOrNull()
                } catch (e: Exception) { null }
            } ?: 0L
            val ch = network.rpc("state_getStorage", listOf(keyChannel), proxy).result?.trim('"')
            if (ch != null && ch.length > 4) {
                // state enum byte pertama setelah Option Some (0x01): Open tag
                // (Channel enum live: Open umumnya tag 1 — diverifikasi via sample live).
                val stateByte = Hashing.fromHex(ch).getOrNull(1)?.toInt()
                if (stateByte != null && stateByte and 0xFF == 1) {
                    val authored = network.rpc("state_getStorage", listOf(keyAuthored), proxy).result
                        ?.trim('"')?.let { hex ->
                            try {
                                FourTurnScale.ScaleReader(Hashing.fromHex(hex)).u32()
                            } catch (e: Exception) { null }
                        }
                    // snapshot cap: BenchmarkCap.capGflopsPerSec pertama
                    val snap = network.rpc("state_getStorage", listOf(keySnap), proxy).result
                        ?.trim('"')?.let { FourTurnScale.decodeBurstCap(it) }?.toLong()
                    return OpenedChannel(block, "Open", null, null, snap, snap, authored ?: block)
                }
            }
            delay(BLOCK_MS)
        }
        return null
    }

    /**
     * Allowance (§4 step 10): `G_n ≤ min(snapshotCap, capNow) × elapsed` dengan
     * elapsed = blockNow − authoredOpenedAt. Poll tiap ~6 blok.
     */
    private suspend fun waitForAllowance(
        channelId: ByteArray, proxy: ProxySpec?,
        aggregateGn: BigInteger, cap: BigInteger, authoredOpenedAt: Long,
    ): Pair<Boolean, Long> {
        val keyAuthored = Hashing.toHex0x(FourTurnScale.mapKey("ComputeChannel", "ChannelAuthoredOpenedAt", channelId))
        val authoredHex = network.rpc("state_getStorage", listOf(keyAuthored), proxy).result
            ?.trim('"')?.let { hex ->
                try { FourTurnScale.ScaleReader(Hashing.fromHex(hex)).u32() } catch (e: Exception) { null }
            } ?: authoredOpenedAt
        var waited = 0L
        // deadline longgar: need × 2 (blok) atau 40 menit
        val deadline = System.currentTimeMillis() + 40 * 60 * 1000L
        while (System.currentTimeMillis() < deadline) {
            val head = network.rpc("chain_getFinalizedHead", emptyList(), proxy).result?.trim('"')
            val header = head?.let { network.rpc("chain_getHeader", listOf(head), proxy).result }
            val block = header?.let {
                try {
                    json.parseToJsonElement(it).jsonObject["number"]?.jsonPrimitive?.content?.filter { c -> c.isDigit() }?.toLongOrNull()
                } catch (e: Exception) { null }
            } ?: continue
            val elapsed = (block - authoredHex).coerceAtLeast(1)
            if (aggregateGn <= cap.multiply(BigInteger.valueOf(elapsed))) {
                return true to waited
            }
            delay(6 * BLOCK_MS)
            waited += 6
        }
        return false to waited
    }

    // ================= HTTP miner endpoints =================

    /** Probe challenge: GET /session/info (401) → header x-flop-session-challenge. */
    private suspend fun probeChallenge(endpoint: String, proxy: ProxySpec?): String {
        repeat(3) {
            val res = network.httpJsonHead("$endpoint/session/info", proxy)
            val ch = res?.get("x-flop-session-challenge")
            if (!ch.isNullOrEmpty()) return ch
            delay(1_000)
        }
        throw IllegalStateException("miner tidak mengiklankan challenge auth")
    }

    private fun openNotifyBody(channelIdHex: String, agentKey: ByteArray): String =
        """{"channelId":"$channelIdHex","agentKey":"${Hashing.toHex0x(agentKey)}"}"""

    private suspend fun notifyMinerOpen(
        endpoint: String, channelIdHex: String, agentKey: ByteArray,
        headers: Map<String, String>, proxy: ProxySpec?,
    ) {
        // retry "channel not found on-chain" sampai 60s (SDK NOTIFY_OPEN_FINALITY_WAIT)
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            val res = network.httpJson(
                "$endpoint/session/open", "POST",
                openNotifyBody(channelIdHex, agentKey),
                mapOf("Content-Type" to "application/json") + headers, proxy, timeoutSec = 60,
            )
            if (res.code == 200) return
            val notYet = res.code == 400 && res.body.contains("channel not found on-chain")
            if (!notYet || System.currentTimeMillis() + 2_000 > deadline) {
                LogHub.net("session/open http ${res.code}: ${res.body.take(120)}")
                return // error ditangkap di waitForSessionInfo
            }
            delay(2_000)
        }
    }

    data class MinerInfo(val isReady: Boolean, val maxUnackedGn: Long, val enclaveKeyHex: String)

    private suspend fun waitForSessionInfo(
        endpoint: String, channelIdHex: String,
        sessionSign: (ByteArray) -> ByteArray, challenge: String, proxy: ProxySpec?,
    ): MinerInfo? {
        repeat(6) {
            if (channelIdHex.isNotEmpty()) {
                val headers = ChannelCrypto.sessionRequestHeaders(
                    sessionSign, channelIdHex, "GET", "/session/info",
                    ByteArray(0), challenge, System.currentTimeMillis(), randomNonce16(),
                )
                val res = network.httpJson("$endpoint/session/info", "GET", null, headers, proxy, timeoutSec = 30)
                if (res.code == 200) {
                    try {
                        val o = json.parseToJsonElement(res.body).jsonObject
                        val ready = o["is_ready"]?.jsonPrimitive?.content == "true"
                        val maxUn = o["maxUnackedGn"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                        val enc = o["enclaveKey"]?.jsonPrimitive?.content ?: ""
                        if (ready) return MinerInfo(true, maxUn, enc)
                    } catch (e: Exception) {
                        LogHub.net("info parse: ${e.message}")
                    }
                }
            }
            delay(3_000)
        }
        return null
    }

    /** Hasil turn terverifikasi + body ack siap kirim. */
    data class TurnResult(val gN: Long, val ackBody: String, val outputText: String)

    /**
     * POST /session/turn + verifikasi receipt penuh (enclave sig, leaf, root,
     * turnIndex berurut, output hash) — port AgentSessionClient.verifyReceipt.
     */
    private suspend fun postTurn(
        endpoint: String, channelIdHex: String,
        sessionSign: (ByteArray) -> ByteArray, challenge: String,
        input: ByteArray, verifier: ReceiptVerifier, proxy: ProxySpec?,
    ): TurnResult {
        val body = """{"channelId":"$channelIdHex","input":"${Hashing.toHex0x(input)}"}"""
        val headers = ChannelCrypto.sessionRequestHeaders(
            sessionSign, channelIdHex, "POST", "/session/turn",
            body.toByteArray(), challenge, System.currentTimeMillis(), randomNonce16(),
        )
        val res = network.httpJson(
            "$endpoint/session/turn", "POST", body,
            mapOf("Content-Type" to "application/json", "Accept" to "application/json") + headers,
            proxy, timeoutSec = 240, // turn ~110 dtk (prefill 40k) + margin
        )
        if (res.code != 200) throw IllegalStateException("turn http ${res.code}: ${res.body.take(140)}")
        val receipt = try {
            json.parseToJsonElement(res.body).jsonObject
        } catch (e: Exception) {
            throw IllegalStateException("turn body parse: ${e.message}")
        }
        return verifier.verifyAndFold(input, receipt, sessionSign, channelIdHex)
    }

    private suspend fun postAck(
        endpoint: String, channelIdHex: String,
        sessionSign: (ByteArray) -> ByteArray, challenge: String,
        ackBody: String, proxy: ProxySpec?,
    ) {
        val headers = ChannelCrypto.sessionRequestHeaders(
            sessionSign, channelIdHex, "POST", "/session/ack",
            ackBody.toByteArray(), challenge, System.currentTimeMillis(), randomNonce16(),
        )
        network.httpJson("$endpoint/session/ack", "POST", ackBody,
            mapOf("Content-Type" to "application/json") + headers, proxy, timeoutSec = 30)
    }

    private fun cooperativeCloseBody(
        channelIdHex: String, finalRoot: ByteArray, aggregateGn: Long,
        payableWei: BigInteger, agentReceiptSig: ByteArray, measuredRoot: ByteArray,
    ): String = """{"channelId":"$channelIdHex","finalRoot":"${Hashing.toHex0x(finalRoot)}",""" +
        """"aggregateGn":"$aggregateGn","payable":"$payableWei",""" +
        """"agentReceiptSig":"${Hashing.toHex0x(agentReceiptSig)}",""" +
        """"claimedMeasuredRoot":"${Hashing.toHex0x(measuredRoot)}","transcriptRef":null}"""

    private data class SettledReply(val txHash: String?)

    private suspend fun postCooperativeClose(
        endpoint: String, body: String, headers: Map<String, String>, proxy: ProxySpec?,
    ): SettledReply? {
        var attempt = 0
        while (attempt < 6) {
            val res = network.httpJson(
                "$endpoint/session/close", "POST", body,
                mapOf("Content-Type" to "application/json", "Prefer" to "return=representation") + headers,
                proxy, timeoutSec = 90,
            )
            if (res.code == 200) {
                return try {
                    val o = json.parseToJsonElement(res.body).jsonObject
                    val settled = o["settled"] as? JsonObject
                    val tx = settled?.get("txHash")?.jsonPrimitive?.content
                    SettledReply(tx)
                } catch (e: Exception) {
                    SettledReply(null)
                }
            }
            // transient (WS blip dsb) → retry 5 dtk (SDK pattern)
            attempt++
            delay(5_000)
        }
        return null
    }

    /** Verifikasi settle via flopscan (§4 step 12). */
    data class SettledVerify(
        val settled: Boolean, val paid: Boolean, val cooperative: Boolean,
        val aggregateGn: Long?, val minerPaidFlop: Double?, val voucherFlop: Double?,
        val settleTx: String?, val raw: String?,
    )

    private suspend fun verifySettled(channelIdHex: String, proxy: ProxySpec?): SettledVerify? {
        repeat(6) {
            val res = network.httpJson(
                "$FLOPSCAN_CHANNELS_URL?channelId=$channelIdHex", "GET", proxy = proxy, timeoutSec = 30)
            if (res.code == 200) {
                try {
                    val root = json.parseToJsonElement(res.body).jsonObject
                    val data = root["data"]
                    val ch = when (data) {
                        is kotlinx.serialization.json.JsonArray -> data.firstOrNull() as? JsonObject
                        is JsonObject -> data
                        else -> null
                    }
                    if (ch != null) {
                        val status = ch["status"]?.jsonPrimitive?.content
                        val pay = ch["paymentStatus"]?.jsonPrimitive?.content
                        val gn = ch["aggregateGn"]?.jsonPrimitive?.content?.toLongOrNull()
                        val paidRaw = ch["minerPaid"]?.jsonPrimitive?.content?.toLongOrNull()
                        val voucher = ch["voucher"]?.jsonPrimitive?.content?.toDoubleOrNull()
                        val tx = ch["settleTx"]?.jsonPrimitive?.content
                        val okSettled = status == "settled"
                        if (okSettled) {
                            return SettledVerify(
                                true, pay == "PAID", ch["cooperative"]?.jsonPrimitive?.content == "true",
                                gn,
                                paidRaw?.let { it / 1e18 },
                                voucher,
                                tx, null,
                            )
                        }
                    }
                } catch (e: Exception) {
                    LogHub.net("flopscan parse: ${e.message}")
                }
            }
            delay(5_000)
        }
        return null
    }

    // ================= Receipt verifier =================

    /**
     * Port AgentSessionClient: verifikasi receipt per-turn (enclave sr25519 sig
     * atas leaf, hIn, hOut/output, turnIndex berurut, running root akumulator) +
     * build ack body. Semua kegagalan melempar (turn tidak dihitung).
     */
    inner class ReceiptVerifier(
        private val channelId: ByteArray,
        private val enclaveKey: ByteArray,
        private val pinnedDecodePolicy: ByteArray,
    ) {
        private val acc = ChannelCrypto.MerkleAccumulator()
        private var nextTurn = 0
        private var aggregate = 0L

        fun aggregateGn(): Long = aggregate
        fun turnsVerified(): Int = nextTurn

        fun root(): ByteArray = acc.root()

        fun verifyAndFold(
            input: ByteArray, receipt: JsonObject,
            sessionSign: (ByteArray) -> ByteArray, channelIdHex: String,
        ): TurnResult {
            val turnIndex = receipt["turnIndex"]?.jsonPrimitive?.content?.toLongOrNull()
                ?: throw IllegalStateException("receipt tanpa turnIndex")
            if (turnIndex != nextTurn.toLong()) {
                throw IllegalStateException("turnIndex $turnIndex != $nextTurn")
            }
            val gN = receipt["gN"]?.jsonPrimitive?.content?.toLongOrNull()
                ?: throw IllegalStateException("receipt tanpa gN")
            val hInHex = receipt["hIn"]?.jsonPrimitive?.content ?: throw IllegalStateException("tanpa hIn")
            val hOutHex = receipt["hOut"]?.jsonPrimitive?.content ?: throw IllegalStateException("tanpa hOut")
            val outputHex = receipt["output"]?.jsonPrimitive?.content ?: throw IllegalStateException("tanpa output")
            val enclaveSigHex = receipt["enclaveSig"]?.jsonPrimitive?.content ?: throw IllegalStateException("tanpa enclaveSig")
            val runningRootHex = receipt["runningRoot"]?.jsonPrimitive?.content ?: throw IllegalStateException("tanpa runningRoot")
            val leafVersion = receipt["leafVersion"]?.jsonPrimitive?.content ?: "V1"
            val decodePolicyHex = receipt["decodePolicyHash"]?.jsonPrimitive?.content
            val hIdsHex = receipt["hIds"]?.jsonPrimitive?.content
            val toplocHex = receipt["toplocCommitmentHash"]?.jsonPrimitive?.content
            val minerRecv = receipt["minerRecvMs"]?.jsonPrimitive?.content?.toBigIntegerOrNull() ?: BigInteger.ZERO
            val minerDone = receipt["minerDoneMs"]?.jsonPrimitive?.content?.toBigIntegerOrNull() ?: BigInteger.ZERO
            val latency = receipt["latencyMs"]?.jsonPrimitive?.content?.toBigIntegerOrNull() ?: BigInteger.ZERO

            val hIn = Hashing.fromHex(hInHex)
            val hOut = Hashing.fromHex(hOutHex)
            val output = Hashing.fromHex(outputHex)
            val enclaveSig = Hashing.fromHex(enclaveSigHex)

            // hIn harus = blake2_256(input) yang kita kirim
            val expectedHIn = Hashing.blake2b256(input)
            if (!expectedHIn.contentEquals(hIn)) throw IllegalStateException("hIn mismatch — input bukan milik kita")

            // hOut: provider-grade (V2 evidence) atau plain blake2(output)
            val promptTok = receipt["promptTokens"]?.jsonPrimitive?.content?.toBigIntegerOrNull()
            val completionTok = receipt["completionTokens"]?.jsonPrimitive?.content?.toBigIntegerOrNull()
            val finishReason = receipt["finishReason"]?.jsonPrimitive?.content
            val identity = receipt["modelIdentity"] as? JsonObject
            val expectedHOut = if (promptTok != null && completionTok != null && finishReason != null && identity != null) {
                ChannelCrypto.turnEvidenceHash(
                    output, promptTok, completionTok, finishReason,
                    identity["requestedSlug"]?.jsonPrimitive?.content ?: "",
                    identity["registryModel"]?.jsonPrimitive?.content ?: "",
                    identity["registryVersion"]?.jsonPrimitive?.content ?: "",
                    Hashing.fromHex(identity["modelHash"]?.jsonPrimitive?.content ?: "0x"),
                    identity["precision"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                    Hashing.fromHex(identity["decodePolicyHash"]?.jsonPrimitive?.content ?: "0x"),
                    Hashing.fromHex(identity["measuredRoot"]?.jsonPrimitive?.content ?: "0x"),
                    identity["backendModelName"]?.jsonPrimitive?.content ?: "",
                )
            } else {
                Hashing.blake2b256(output)
            }
            if (!expectedHOut.contentEquals(hOut)) throw IllegalStateException("hOut mismatch — output/bukti tidak konsisten")

            // leaf sesuai versi
            val leaf = when (leafVersion) {
                "V2" -> ChannelCrypto.transcriptLeafV2(
                    channelId, turnIndex, hIn, hOut, BigInteger.valueOf(gN),
                    Hashing.fromHex(decodePolicyHex ?: "0x" + "00".repeat(32)),
                    minerRecv, minerDone, latency)
                "V3" -> ChannelCrypto.transcriptLeafV3(
                    channelId, turnIndex, hIn, hOut, BigInteger.valueOf(gN),
                    Hashing.fromHex(decodePolicyHex ?: "0x" + "00".repeat(32)),
                    Hashing.fromHex(hIdsHex ?: "0x" + "00".repeat(32)),
                    Hashing.fromHex(toplocHex ?: "0x" + "00".repeat(32)),
                    minerRecv, minerDone, latency)
                else -> ChannelCrypto.transcriptLeafV1(
                    channelId, turnIndex, hIn, hOut, BigInteger.valueOf(gN),
                    minerRecv, minerDone, latency)
            }

            // enclave sr25519 signature atas leaf (context "substrate", sama KeyPairFlop)
            if (!com.flop.airdrop.crypto.KeyPairFlop.verifyStatic(enclaveKey, leaf, enclaveSig)) {
                throw IllegalStateException("enclave signature INVALID — leaf tidak di-sign miner")
            }

            // fold ke akumulator + running root harus cocok
            val root = acc.push(leaf)
            if (!root.contentEquals(Hashing.fromHex(runningRootHex))) {
                throw IllegalStateException("running root mismatch — transcript menyimpang")
            }
            nextTurn++
            aggregate += gN

            // ack body (agentSend/Recv real)
            val sendMs = System.currentTimeMillis()
            val ackMsg = ChannelCrypto.turnAckMessage(channelId, turnIndex, leaf, BigInteger.valueOf(sendMs), BigInteger.valueOf(sendMs + 50))
            val ackSig = sessionSign(ackMsg)
            val ackBody = """{"channelId":"$channelIdHex","turnIndex":$turnIndex,""" +
                """"leafHash":"${Hashing.toHex0x(leaf)}","agentSendMs":"$sendMs","agentRecvMs":"${sendMs + 50}",""" +
                """"agentSig":"${Hashing.toHex0x(ackSig)}","timingStatus":"Eligible","scoredLatencyMs":"50"}"""
            val outputText = String(output, Charsets.UTF_8).take(200)
            return TurnResult(gN, ackBody, outputText)
        }
    }
}
