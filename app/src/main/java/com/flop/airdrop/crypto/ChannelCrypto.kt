package com.flop.airdrop.crypto

import java.math.BigInteger

/**
 * ChannelCrypto (v1.20) — port byte-exact primitif kriptografi compute-channel
 * dari @flop-labs/sdk 0.17.2 (dist/compute-channel/{transcript,offers,session-auth}.js).
 *
 * Sumber kebenaran: SDK JS; semua layout diverifikasi via golden vector yang
 * di-generate dari SDK + live chain (FourTurnGoldenTest).
 *
 * Yang dip_port (semua murni, tanpa dependensi Android — testable JVM):
 *  - [transcriptLeafV1/V2/V3] — leaf per-turn yang di-sign enclave.
 *  - [turnAckMessage] — preimage ack per-turn agent.
 *  - [receiptMessage] — preimage receipt cooperative/force (domain+version).
 *  - [channelIdV1] — derivasi channelId post-E.51.
 *  - [sessionOfferMessage]/[offerAcceptanceMessage] — preimage offer (v4
 *    profiled) & acceptance agent.
 *  - [encodeSessionOffer] — encoding offer ke preimage (camelCase SDK).
 *  - [sessionRequestMessage] — preimage HTTP session auth (x-flop-*).
 *  - [MerkleAccumulator] — akumulator duplikat-node-akhir (konvensi pallet).
 *  - [turnEvidenceHash] — hash bukti provider-grade (hOut V2/V3 provider).
 *  - [forceSettlePayable] — tarif dua bagian force_settle.
 */
object ChannelCrypto {

    // ================= Domain tags (persis SDK) =================

    private val CHANNEL_ID_DOMAIN_V1 = "FLOP/COMPUTE_CHANNEL/ID".toByteArray()
    private val RECEIPT_DOMAIN = "FLOP/COMPUTE_CHANNEL/RECEIPT".toByteArray()
    private val TURN_EVIDENCE_V1 = "FLOP_CHAT_TURN_EVIDENCE_V1".toByteArray()
    private val SPOT_OFFER_TAG = "flop-session-offer-v1".toByteArray()
    private val FORWARD_OFFER_TAG = "flop-session-offer-v3".toByteArray()
    private val PROFILED_OFFER_TAG = "flop-session-offer-v4".toByteArray()
    private val SPOT_ACCEPT_TAG = "flop-session-offer-accept-v1".toByteArray()
    private val FORWARD_ACCEPT_TAG = "flop-session-offer-accept-v3".toByteArray()
    private val PROFILED_ACCEPT_TAG = "flop-session-offer-accept-v4".toByteArray()

    const val RECEIPT_VERSION_V1 = 1

    /** Fee profile offer terindeks (85/15) — nilai offer live mailbox saat ini. */
    const val INDEXED_INFERENCE_FEE_PROFILE = 1

    // ================= LE (little-endian) helpers =================

    fun u32Le(v: Long): ByteArray {
        require(v in 0..0xFFFF_FFFFL) { "u32 overflow: $v" }
        return byteArrayOf(
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 24) and 0xFF).toByte(),
        )
    }

    fun u64Le(v: BigInteger): ByteArray = leBytes(v, 8, "u64")

    fun u128Le(v: BigInteger): ByteArray = leBytes(v, 16, "u128")

    private fun leBytes(v: BigInteger, n: Int, name: String): ByteArray {
        require(v.signum() >= 0) { "$name negatif" }
        val out = ByteArray(n)
        var x = v
        for (i in 0 until n) {
            out[i] = x.and(BigInteger.valueOf(0xFF)).toInt().toByte()
            x = x.shiftRight(8)
        }
        require(x.signum() == 0) { "$name overflow" }
        return out
    }

    private fun fixed(b: ByteArray, len: Int, name: String): ByteArray {
        require(b.size == len) { "$name must be $len bytes (got ${b.size})" }
        return b
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) {
            p.copyInto(out, off)
            off += p.size
        }
        return out
    }

    // ================= Channel ID (post-E.51) =================

    /**
     * `blake2_256("FLOP/COMPUTE_CHANNEL/ID" ‖ 0x01 ‖ genesis ‖ agent ‖ miner ‖
     * nonce u64 LE)` — byte-identik runtime & SDK channelIdV1.
     */
    fun channelIdV1(genesis: ByteArray, agentPub: ByteArray, minerPub: ByteArray, nonce: BigInteger): ByteArray {
        fixed(genesis, 32, "genesisHash"); fixed(agentPub, 32, "agent"); fixed(minerPub, 32, "miner")
        return Hashing.blake2b256(
            concat(CHANNEL_ID_DOMAIN_V1, byteArrayOf(1), genesis, agentPub, minerPub, u64Le(nonce))
        )
    }

    // ================= Transcript leaves =================

    /**
     * V1: `blake2_256(channel ‖ turnIndex u32 ‖ hIn ‖ hOut ‖ gN u128 ‖ recv u64 ‖
     * done u64 ‖ latency u64)`.
     */
    fun transcriptLeafV1(
        channelId: ByteArray, turnIndex: Long, hIn: ByteArray, hOut: ByteArray,
        gN: BigInteger, minerRecvMs: BigInteger, minerDoneMs: BigInteger, latencyMs: BigInteger,
    ): ByteArray = Hashing.blake2b256(
        concat(channelId, u32Le(turnIndex), hIn, hOut, u128Le(gN),
            u64Le(minerRecvMs), u64Le(minerDoneMs), u64Le(latencyMs))
    )

    /** V2 = V1 + decodePolicyHash setelah gN. */
    fun transcriptLeafV2(
        channelId: ByteArray, turnIndex: Long, hIn: ByteArray, hOut: ByteArray,
        gN: BigInteger, decodePolicyHash: ByteArray,
        minerRecvMs: BigInteger, minerDoneMs: BigInteger, latencyMs: BigInteger,
    ): ByteArray = Hashing.blake2b256(
        concat(channelId, u32Le(turnIndex), hIn, hOut, u128Le(gN), fixed(decodePolicyHash, 32, "decodePolicyHash"),
            u64Le(minerRecvMs), u64Le(minerDoneMs), u64Le(latencyMs))
    )

    /** V3 = V2 + hIds & toplocCommitmentHash (setelah decodePolicyHash). */
    fun transcriptLeafV3(
        channelId: ByteArray, turnIndex: Long, hIn: ByteArray, hOut: ByteArray,
        gN: BigInteger, decodePolicyHash: ByteArray, hIdsHash: ByteArray, toplocCommitmentHash: ByteArray,
        minerRecvMs: BigInteger, minerDoneMs: BigInteger, latencyMs: BigInteger,
    ): ByteArray = Hashing.blake2b256(
        concat(channelId, u32Le(turnIndex), hIn, hOut, u128Le(gN),
            fixed(decodePolicyHash, 32, "decodePolicyHash"),
            fixed(hIdsHash, 32, "hIds"), fixed(toplocCommitmentHash, 32, "toploc"),
            u64Le(minerRecvMs), u64Le(minerDoneMs), u64Le(latencyMs))
    )

    // ================= Ack / Receipt messages =================

    /** Ack per-turn: `channel ‖ turnIndex u32 ‖ leafHash ‖ send u64 ‖ recv u64`. */
    fun turnAckMessage(
        channelId: ByteArray, turnIndex: Long, leafHash: ByteArray,
        agentSendMs: BigInteger, agentRecvMs: BigInteger,
    ): ByteArray = concat(channelId, u32Le(turnIndex), leafHash, u64Le(agentSendMs), u64Le(agentRecvMs))

    /**
     * Receipt post-E.51: `domain ‖ version 0x01 ‖ channel ‖ finalRoot ‖ gN u128 ‖
     * payable u128`. Cooperative: payable = escrow; force: tarif dua bagian.
     */
    fun receiptMessage(channelId: ByteArray, finalRoot: ByteArray, aggregateGn: BigInteger, payable: BigInteger): ByteArray =
        concat(RECEIPT_DOMAIN, byteArrayOf(RECEIPT_VERSION_V1.toByte()), channelId, finalRoot,
            u128Le(aggregateGn), u128Le(payable))

    /** Tarif force_settle: `basePerTurn·turns + pricePerGn·ΣG_n`. */
    fun forceSettlePayable(basePerTurn: BigInteger, turnCount: Int, aggregateGn: BigInteger, pricePerGn: BigInteger): BigInteger =
        basePerTurn.multiply(BigInteger.valueOf(turnCount.toLong())).add(pricePerGn.multiply(aggregateGn))

    // ================= Turn evidence (provider-grade hOut) =================

    private fun lengthPrefixed(b: ByteArray): ByteArray = concat(u32Le(b.size.toLong()), b)
    private fun utf8Prefixed(s: String): ByteArray = lengthPrefixed(s.toByteArray(Charsets.UTF_8))

    /**
     * Preimage bukti provider-grade: `tag ‖ len(output)‖output ‖ promptTok u64 ‖
     * completionTok u64 ‖ len(finish)‖finish ‖ slug ‖ registryModel ‖
     * registryVersion ‖ modelHash ‖ precision u8 ‖ decodePolicyHash ‖
     * measuredRoot ‖ backendModelName`. hOut = blake2_256 dari pesan ini.
     */
    fun turnEvidenceHash(
        output: ByteArray, promptTokens: BigInteger, completionTokens: BigInteger,
        finishReason: String, requestedSlug: String, registryModel: String, registryVersion: String,
        modelHash: ByteArray, precision: Int, decodePolicyHash: ByteArray, measuredRoot: ByteArray,
        backendModelName: String,
    ): ByteArray {
        require(precision in 0..255) { "precision u8" }
        return Hashing.blake2b256(
            concat(
                TURN_EVIDENCE_V1,
                lengthPrefixed(output),
                u64Le(promptTokens), u64Le(completionTokens),
                utf8Prefixed(finishReason),
                utf8Prefixed(requestedSlug), utf8Prefixed(registryModel), utf8Prefixed(registryVersion),
                fixed(modelHash, 32, "modelHash"), byteArrayOf(precision.toByte()),
                fixed(decodePolicyHash, 32, "decodePolicyHash"), fixed(measuredRoot, 32, "measuredRoot"),
                utf8Prefixed(backendModelName),
            )
        )
    }

    // ================= Signed offer (v4 profiled) =================

    /**
     * Offer terstruktur sesuai schema mailbox/pallet. Nilai numerik u128/u64
     * memakai BigInteger; `feeProfile != null` → tag v4 (profiled) yang dipakai
     * offer live (INDEXED_INFERENCE_FEE_PROFILE=1).
     */
    data class SessionOffer(
        val miner: ByteArray,          // AccountId32
        val modelHash: ByteArray,      // 32B
        val precision: Int,            // 0..5
        val enclaveKey: ByteArray,     // 32B
        val minEscrow: BigInteger,     // u128 wei
        val maxTurns: Long,            // u32
        val maxDuration: Long,         // u32 blok
        val reattestEvery: Long,       // u32
        val capacityHint: Long,        // u32
        val expiry: Long,              // u32 blok
        val nonce: BigInteger,         // u64
        val feeProfile: Int? = null,   // v4 profiled (1 = indexed 85/15)
    )

    /** Encoding offer ke preimage/signature (urutan field SDK encodeSessionOffer). */
    fun encodeSessionOffer(o: SessionOffer): ByteArray {
        require(o.precision in 0..5) { "precision discriminant" }
        fixed(o.modelHash, 32, "modelHash"); fixed(o.enclaveKey, 32, "enclaveKey")
        return concat(
            fixed(o.miner, 32, "account"),
            o.modelHash, byteArrayOf(o.precision.toByte()), o.enclaveKey,
            u128Le(o.minEscrow), u32Le(o.maxTurns), u32Le(o.maxDuration),
            u32Le(o.reattestEvery), u32Le(o.capacityHint), u32Le(o.expiry), u64Le(o.nonce),
        )
    }

    /** Preimage offer yang di-sign miner: tag ‖ genesis ‖ [feeProfile u8] ‖ offer. */
    fun sessionOfferMessage(genesis: ByteArray, o: SessionOffer): ByteArray {
        fixed(genesis, 32, "genesisHash")
        val tag = when {
            o.feeProfile != null -> PROFILED_OFFER_TAG
            else -> SPOT_OFFER_TAG
        }
        return if (o.feeProfile != null) {
            concat(tag, genesis, byteArrayOf(o.feeProfile.toByte()), encodeSessionOffer(o))
        } else {
            concat(tag, genesis, encodeSessionOffer(o))
        }
    }

    /** Acceptance yang di-sign agent (session key). */
    data class OfferAcceptance(
        val agent: ByteArray,          // AccountId32 agent wallet
        val offer: SessionOffer,
        val measuredRoot: ByteArray,   // 32B
        val decodePolicyHash: ByteArray, // 32B
        val agentKey: ByteArray,       // 32B session key pub
        val escrow: BigInteger,        // u128 wei
        val settlementClass: String = "Standard", // Standard | CertificatePremium
    )

    /** Preimage acceptance: tag ‖ genesis ‖ agent ‖ [feeProfile u8] ‖ offer ‖
     *  measuredRoot ‖ decodePolicyHash ‖ agentKey ‖ escrow u128 ‖ class u8.
     *  (feeProfile di ANTARA agent dan offer — persis offerAcceptanceMessage
     *  SDK offers.js v4.) */
    fun offerAcceptanceMessage(genesis: ByteArray, a: OfferAcceptance): ByteArray {
        fixed(genesis, 32, "genesisHash")
        val o = a.offer
        val tag = when {
            o.feeProfile != null -> PROFILED_ACCEPT_TAG
            else -> SPOT_ACCEPT_TAG
        }
        val classByte = if (a.settlementClass == "CertificatePremium") 1 else 0
        val feeBytes = if (o.feeProfile != null) byteArrayOf(o.feeProfile.toByte()) else ByteArray(0)
        return concat(
            tag, genesis,
            fixed(a.agent, 32, "agent"),
            feeBytes,
            encodeSessionOffer(o),
            fixed(a.measuredRoot, 32, "measuredRoot"),
            fixed(a.decodePolicyHash, 32, "decodePolicyHash"),
            fixed(a.agentKey, 32, "agentKey"),
            u128Le(a.escrow),
            byteArrayOf(classByte.toByte()),
        )
    }

    // ================= HTTP session auth (x-flop-*) =================

    /**
     * Preimage auth HTTP sesi: JSON array `["flop-session-request-v1", channel,
     * method, path, "0x"blake2_256(body), timestamp, nonce, challenge]` —
     * di-sign session key, dikirim sebagai header x-flop-signature.
     *
     * `bodyHashHex` sudah berbentuk "0x…"; channelHex "0x…"; nonceHex "0x…".
     * Timestamp string desimal. Persis sessionRequestMessage SDK.
     */
    fun sessionRequestMessage(
        channelHex: String, method: String, path: String,
        bodyHashHex: String, timestamp: String, nonceHex: String, challenge: String,
    ): ByteArray {
        val json = buildString {
            append("[\"flop-session-request-v1\",\"")
            append(channelHex).append("\",\"")
            append(method).append("\",\"")
            append(path).append("\",\"")
            append(bodyHashHex).append("\",\"")
            append(timestamp).append("\",\"")
            append(nonceHex).append("\",\"")
            append(challenge).append("\"]")
        }
        return json.toByteArray(Charsets.UTF_8)
    }

    /** Header auth lengkap (termasuk x-flop-signature dari session key). */
    fun sessionRequestHeaders(
        sign: (ByteArray) -> ByteArray,
        channelIdHex: String, method: String, path: String,
        body: ByteArray, challenge: String,
        timestampMs: Long, nonceBytes: ByteArray,
    ): Map<String, String> {
        val bodyHash = Hashing.blake2b256(body)
        val ts = timestampMs.toString()
        val nonceHex = Hashing.toHex0x(nonceBytes)
        val msg = sessionRequestMessage(channelIdHex, method, path, Hashing.toHex0x(bodyHash), ts, nonceHex, challenge)
        val sig = sign(msg)
        return mapOf(
            "x-flop-channel" to channelIdHex,
            "x-flop-timestamp" to ts,
            "x-flop-nonce" to nonceHex,
            "x-flop-challenge" to challenge,
            "x-flop-signature" to Hashing.toHex0x(sig),
        )
    }

    // ================= Merkle accumulator (pallet convention) =================

    /**
     * Akumulator append-only; level ganjil menduplikasi node terakhir —
     * konvensi pallet; kedua pihak menghitung running root yang sama.
     */
    class MerkleAccumulator {
        private val leaves = ArrayList<ByteArray>()

        val length: Int get() = leaves.size

        fun push(leaf: ByteArray): ByteArray {
            leaves.add(leaf)
            return root()
        }

        /** Root saat ini (all-zero untuk tree kosong — konvensi SDK). */
        fun root(): ByteArray {
            if (leaves.isEmpty()) return ByteArray(32)
            var level = leaves.toList()
            while (level.size > 1) {
                if (level.size % 2 != 0) level = level + listOf(level.last())
                val next = ArrayList<ByteArray>()
                var i = 0
                while (i < level.size) {
                    next.add(Hashing.blake2b256(level[i] + level[i + 1]))
                    i += 2
                }
                level = next
            }
            return level[0]
        }
    }
}
