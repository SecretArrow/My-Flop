package com.flop.airdrop.engine

import com.flop.airdrop.crypto.ChannelCrypto
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.Ss58Codec
import java.math.BigInteger

/**
 * FourTurnScale (v1.20) — codec SCALE untuk jalur sesi 4-turn preset
 * offer-4turn-parallel: encoding StandingOffer (bentuk extrinsic), call bytes
 * `open_channel_with_profiled_offer`, dan storage key gate kandidat.
 *
 * Sumber kebenaran: @flop-labs/sdk 0.17.2 offers.js (toExtrinsicSessionOffer)
 * + runtime FLOP testnet 1014057 (pallet computeChannel index 103, call
 * open_channel_with_profiled_offer = 52 — diverifikasi via metadata live dan
 * golden vector polkadot-js, lihat FourTurnGoldenTest).
 *
 * Semua fungsi murni — unit test JVM tanpa Android.
 */
object FourTurnScale {

    // Pallet & call index runtime FLOP testnet 1014057.
    //  - Balances = 4 (sudah dipakai TransferEngine, sanity).
    //  - ComputeChannel = 103 (field index metadata, BUKAN posisi array).
    //  - open_channel_with_profiled_offer = 52 (variant index eksplisit).
    //  - timeout = 5 (refund channel hidup lewat deadline — fallback salvage).
    const val PALLET_COMPUTE_CHANNEL = 103
    const val CALL_OPEN_WITH_PROFILED_OFFER = 52
    const val CALL_TIMEOUT = 5

    // ================= Primitif SCALE =================

    /** SCALE Compact (identik TransferEngine.compactBigInt — dipindah referensi). */
    fun compact(v: BigInteger): ByteArray = TransferEngine.compactBigInt(v)

    /** Option<T>: 0x00 None | 0x01 + T Some. */
    fun optionNone(): ByteArray = byteArrayOf(0)
    fun optionSome(t: ByteArray): ByteArray = byteArrayOf(1) + t

    /** Vec<T>: Compact(len) + elemen. */
    fun vec(items: List<ByteArray>): ByteArray = compact(BigInteger.valueOf(items.size.toLong())) +
        items.reduce { acc, b -> acc + b }

    // ================= StandingOffer → bentuk extrinsic =================

    /**
     * StandingOffer snake_case persis toExtrinsicSessionOffer SDK — dipakai
     * sebagai argumen pertama call 52. forward = null (offer spot).
     *
     * Layout: miner(32) modelHash(32) precision(u8) enclaveKey(32)
     * minEscrow(u128) sla{maxTurns u32, maxDuration u32, reattestEvery u32}
     * capacityHint(u32) expiry(u32) nonce(u64) forward(Option=None 0x00).
     *
     * CATATAN: field `feeProfile` TIDAK masuk struct offer (di-pass sebagai
     * argumen terakhir call 52) — persis offerOpenCall SDK.
     */
    fun extrinsicStandingOffer(o: ChannelCrypto.SessionOffer): ByteArray {
        val sla = ChannelCrypto.u32Le(o.maxTurns) +
            ChannelCrypto.u32Le(o.maxDuration) +
            ChannelCrypto.u32Le(o.reattestEvery)
        return o.miner + o.modelHash + byteArrayOf(o.precision.toByte()) + o.enclaveKey +
            ChannelCrypto.u128Le(o.minEscrow) + sla +
            ChannelCrypto.u32Le(o.capacityHint) + ChannelCrypto.u32Le(o.expiry) +
            ChannelCrypto.u64Le(o.nonce) + optionNone()
    }

    /**
     * Call bytes `open_channel_with_profiled_offer` (103, 52):
     * offer | minerSignature(64) | measuredRoot(32) | decodePolicyHash(32) |
     * agentKey(32) | escrow(u128) | agentSignature(64) | settlementClass(u8=0
     * Standard) | feeProfile(u8).
     */
    fun openWithProfiledOfferCall(
        offer: ChannelCrypto.SessionOffer,
        minerSignature: ByteArray,
        measuredRoot: ByteArray,
        decodePolicyHash: ByteArray,
        agentKey: ByteArray,
        escrowWei: BigInteger,
        agentSignature: ByteArray,
        feeProfile: Int,
    ): ByteArray {
        require(minerSignature.size == 64) { "minerSignature 64B" }
        require(agentSignature.size == 64) { "agentSignature 64B" }
        val settlementClass = byteArrayOf(0) // Standard
        return byteArrayOf(
            PALLET_COMPUTE_CHANNEL.toByte(),
            CALL_OPEN_WITH_PROFILED_OFFER.toByte(),
        ) + extrinsicStandingOffer(offer) + minerSignature +
            measuredRoot + decodePolicyHash + agentKey +
            ChannelCrypto.u128Le(escrowWei) + agentSignature +
            settlementClass + byteArrayOf(feeProfile.toByte())
    }

    // ================= Storage keys (gate kandidat) =================

    /**
     * Storage key Substrate map: twox128(pallet) + twox128(item) +
     * blake2_128Concat(key). Dipakai state_getStorage untuk gate kandidat
     * (cap/rate/reservations) dan snapshot channel.
     */
    fun mapKey(pallet: String, item: String, key: ByteArray): ByteArray =
        Hashing.twox128(pallet.toByteArray()) +
            Hashing.twox128(item.toByteArray()) +
            blake2_128Concat(key)

    fun blake2_128Concat(b: ByteArray): ByteArray = Hashing.blake2b128(b) + b

    /** hwCalibration.BenchmarkBurstCaps(miner) → {capGflopsPerSec, ...}. */
    fun keyBurstCaps(minerSs58: String): ByteArray =
        mapKey("HwCalibration", "BenchmarkBurstCaps", Ss58Codec.decode(minerSs58).second)

    /** computeChannel.MinerCapacityReservationRate(miner) → u64 rateGnPerSec. */
    fun keyReservationRate(minerSs58: String): ByteArray =
        mapKey("ComputeChannel", "MinerCapacityReservationRate", Ss58Codec.decode(minerSs58).second)

    /** computeChannel.MinerCapacityReservations(miner) → Vec<{channelId, rateGnPerSec, lapsesAt}>. */
    fun keyReservations(minerSs58: String): ByteArray =
        mapKey("ComputeChannel", "MinerCapacityReservations", Ss58Codec.decode(minerSs58).second)

    /** computeChannel.Channels(channelId) → state channel. */
    fun keyChannel(channelId: ByteArray): ByteArray =
        mapKey("ComputeChannel", "Channels", channelId)

    /** computeChannel.UsedOfferNonces(miner, nonce) → Option<()> (deteksi nonce terpakai). */
    fun keyUsedOfferNonce(minerSs58: String, nonce: BigInteger): ByteArray =
        Hashing.twox128("ComputeChannel".toByteArray()) +
            Hashing.twox128("UsedOfferNonces".toByteArray()) +
            blake2_128Concat(Ss58Codec.decode(minerSs58).second) +
            blake2_128Concat(ChannelCrypto.u64Le(nonce))

    // ================= Parser storage value (SCALE decode minimal) =================

    /** Reader SCALE big-endian-agnostik untuk nilai storage yang dibutuhkan gate. */
    class ScaleReader(val data: ByteArray) {
        var pos = 0

        fun u8(): Int {
            val v = data[pos].toInt() and 0xFF
            pos += 1
            return v
        }

        fun u16(): Int = u8() or (u8() shl 8)

        fun u32(): Long {
            var v = 0L
            for (i in 0 until 4) v = v or (u8().toLong() shl (8 * i))
            return v
        }

        fun u64(): BigInteger {
            var v = BigInteger.ZERO
            for (i in 7 downTo 0) {
                v = v.shiftLeft(8).or(BigInteger.valueOf((data[pos + i].toLong() and 0xFF)))
            }
            pos += 8
            return v
        }

        fun u128(): BigInteger {
            var v = BigInteger.ZERO
            for (i in 15 downTo 0) {
                v = v.shiftLeft(8).or(BigInteger.valueOf((data[pos + i].toLong() and 0xFF)))
            }
            pos += 16
            return v
        }

        /** SCALE Compact → BigInteger (single/2/4/big mode). */
        fun compact(): BigInteger {
            val first = u8()
            return when (first and 3) {
                0 -> BigInteger.valueOf((first shr 2).toLong())
                1 -> BigInteger.valueOf(((first shr 2) or (u8() shl 6)).toLong())
                2 -> {
                    var v = (first shr 2).toLong()
                    for (i in 0 until 3) v = v or (u8().toLong() shl (8 * i + 6))
                    BigInteger.valueOf(v)
                }
                else -> {
                    val n = (first shr 2) + 4
                    var v = BigInteger.ZERO
                    for (i in n - 1 downTo 0) {
                        v = v.shiftLeft(8).or(BigInteger.valueOf(data[pos + i].toLong() and 0xFF))
                    }
                    pos += n
                    v
                }
            }
        }

        /** H256 (32 byte) — hex utk log. */
        fun h256(): ByteArray {
            val b = data.copyOfRange(pos, pos + 32)
            pos += 32
            return b
        }

        /** Option<T>: 0=None; 1=Some + read. */
        fun <T> option(read: () -> T): T? = when (u8()) {
            0 -> null
            1 -> read()
            else -> throw IllegalStateException("Option discriminant != 0/1")
        }

        fun bytes(n: Int): ByteArray {
            val b = data.copyOfRange(pos, pos + n)
            pos += n
            return b
        }
    }

    /**
     * Decode MinerCapacityReservationRate (u64 polos) — rateGnPerSec.
     */
    fun decodeReservationRate(hex: String): BigInteger? = try {
        ScaleReader(Hashing.fromHex(hex)).u64()
    } catch (e: Exception) {
        null
    }

    /**
     * Decode Vec<Reservation> {channelId H256, rateGnPerSec u64, lapsesAt u32}.
     * Return daftar (rateGnPerSec, lapsesAt) — untuk hitung free = cap − Σ rate
     * reservasi yang lapsesAt > blockNow.
     */
    fun decodeReservations(hex: String): List<Pair<BigInteger, Long>> {
        val out = ArrayList<Pair<BigInteger, Long>>()
        return try {
            val r = ScaleReader(Hashing.fromHex(hex))
            val n = r.compact().toInt()
            repeat(n) {
                r.h256()            // channelId
                val rate = r.u64()  // rateGnPerSec
                val lapses = r.u32() // lapsesAt
                out.add(rate to lapses)
            }
            out
        } catch (e: Exception) {
            out
        }
    }

    /**
     * Decode value storage BenchmarkBurstCaps. Struct BenchmarkCap live
     * (verifikasi 2026-12-19, miner m29 76257):
     * `capGflopsPerSec u64 | empiricalCapGflopsPerSec u64 | assuranceTier enum
     * (1 byte: 0=Soft..) | calibrationVersion u32 | acceptedAt u32 |
     * verifiedJobs u32 | burstElapsedBlocks u32 | expectedGnSum u128`.
     * Gate hanya butuh field PERTAMA (capGflopsPerSec).
     */
    fun decodeBurstCap(hex: String): BigInteger? {
        return try {
            val r = ScaleReader(Hashing.fromHex(hex))
            r.u64() // capGflopsPerSec
        } catch (e: Exception) {
            null
        }
    }

    // ================= Canonical JSON (chat envelope) =================

    /**
     * Canonical JSON chat envelope (encodeChatTurnEnvelope SDK): key diurutkan
     * leksikografis, undefined di-drop, tanpa whitespace. Pesan inilah yang
     * di-hex-encode jadi `input` /session/turn dan di-hash jadi hIn.
     */
    fun canonicalChatEnvelope(model: String, userContent: String, maxTokens: Int): String {
        val contentJson = jsonString(userContent)
        return "{\"max_tokens\":$maxTokens,\"messages\":[{\"content\":$contentJson,\"role\":\"user\"}]," +
            "\"model\":${jsonString(model)},\"version\":\"flop.chat-turn.v1\"}"
    }

    /** JSON string escape minimal (quote, backslash, control). */
    fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
        }
        sb.append("\"")
        return sb.toString()
    }
}
