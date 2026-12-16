package com.flop.airdrop.engine

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.KeyPairFlop
import com.flop.airdrop.crypto.Ss58Codec
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * TransferEngine — fitur "Kirim / Transfer FLOP" (v1.17.5, sebelumnya keliru
 * berlabel "Belanja FLOP"): kirim FLOP antar alamat
 * (balances.transfer_keep_alive) via author_submitExtrinsic.
 *
 * Encoding SCALE verified terhadap testnet — lihat scripts/flop-live/
 * live_test.js (polkadot-js) sebagai referensi golden:
 *  - amount = Compact<u128>  (BUKAN u128 LE)
 *  - dest   = MultiAddress::Id = 0x00 + pubkey(32B)
 *  - extrinsic signed V4: 0x84 | signer(0x00+32B) | sig(0x01+64B sr25519)
 *      | era(0x00 immortal) | nonce(Compact) | tip(Compact 0) [| mode 0x00]
 *      | call  (mode byte CheckMetadataHash sejak runtime 1014056)
 *  - signing payload: call | era | nonce | tip [| mode 0x00] | specVersion
 *      u32LE | txVersion u32LE | genesis32 | genesis32 [| 0x00]  (immortal)
 *  - v1.17.6: runtime live testnet & devnet = 1014057 (txVersion 2) —
 *    CheckMetadataHash WAJIB (tanpa mode byte node menolak dgn wasm trap;
 *    terverifikasi live via author_submitExtrinsic, scripts/verify-flop-runtime.js).
 */
class TransferEngine(
    private val settings: AppSettings,
    private val store: JsonStore,
    private val network: FlopNetwork,
    /** v1.9: lease koordinasi network (null = test lama tanpa lease). */
    private val lease: NetworkLease? = null,
) {

    data class TransferResult(
        val ok: Boolean,
        val txHash: String? = null,
        val error: String? = null,
        val spentFlop: Double = 0.0,
        val balanceBefore: Double = 0.0,
        val balanceAfter: Double = 0.0,
        /** v1.11.1 (audit 02 P2): true bila poll verifikasi internal benar-benar
         *  melihat perubahan on-chain (saldo turun / dest naik). ok=true +
         *  verified=false berarti submit sukses tapi konfirmasi belum terlihat —
         *  caller jangan mengklaim "X→Y" seolah tx mendarat. */
        val verified: Boolean = false,
    )

    data class SpendPlan(
        val wallet: Wallet,
        val destAddress: String,
        val amountFlop: Double,
        val balanceFlop: Double,
    )

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val DECIMALS = 18

        // Balances pallet index & transfer_keep_alive call index di runtime
        // FLOP testnet — diverifikasi byte-for-byte vs polkadot-js metadata live
        // (scripts/flop-live/gen_golden.js: callHex 040300... MATCH).
        // v1.17.6: TETAP [4,3] di runtime 1014057 (variant index eksplisit
        // di metadata — posisi array tidak sama dgn discriminant SCALE).
        const val BALANCES_PALLET_INDEX = 4
        const val CALL_TRANSFER_KEEP_ALIVE = 3

        /**
         * v1.17.6: runtime FLOP >= 1014056 (testnet & devnet live kini
         * 1014057, txVersion 2) mewajibkan signed extension CheckMetadataHash
         * pada extrinsic signing payload. Mode DISABLED (mode byte 0x00 di
         * extra + additionalSigned 0x00 kosong di akhir payload) — divalidasi
         * live via author_submitExtrinsic: tanpa mode byte node menjawab
         * "wasm unreachable trap" (semua tx gagal), dengan mode byte node
         * menerima decoding (jawab "Invalid Transaction" utk sig dummy —
         * sama dgn polkadot-js 16). Lihat scripts/verify-flop-runtime.js.
         */
        const val SPEC_CHECK_METADATA_HASH = 1014056

        fun checkMetadataHashRequired(specVersion: Int): Boolean =
            specVersion >= SPEC_CHECK_METADATA_HASH

        /** FLOP -> wei (18 decimals). */
        fun flopToWei(flop: Double): java.math.BigInteger =
            java.math.BigDecimal(flop)
                .multiply(java.math.BigDecimal.TEN.pow(DECIMALS))
                .toBigInteger()

        fun weiToFlop(wei: String): Double =
            runCatching {
                java.math.BigDecimal(wei)
                    .divide(java.math.BigDecimal.TEN.pow(DECIMALS))
                    .toDouble()
            }.getOrDefault(0.0)

        /** SCALE Compact untuk BigInteger >= 0 (mendukung u128 besar).
         *  Golden (polkadot-js compactToU8a):
         *   - single: v < 64 → byte = v<<2
         *   - 2-byte: 64..16383 → (v<<2)|1 LITTLE-endian
         *   - 4-byte: 16384..2^30-1 → (v<<2)|2 LITTLE-endian
         *   - big:   first = ((len-4)<<2)|3, lalu len byte value LITTLE-endian */
        fun compactBigInt(v: java.math.BigInteger): ByteArray {
            require(v.signum() >= 0) { "compact negatif: $v" }
            if (v.bitLength() <= 6) {
                return byteArrayOf(v.shiftLeft(2).toInt().toByte())
            }
            if (v.bitLength() <= 14) {
                val enc = v.shiftLeft(2).or(java.math.BigInteger.ONE)
                return ByteArray(2) { enc.shiftRight(8 * it).and(java.math.BigInteger.valueOf(0xFF)).toInt().toByte() }
            }
            if (v.bitLength() <= 30) {
                val enc = v.shiftLeft(2).or(java.math.BigInteger.valueOf(2))
                return ByteArray(4) { enc.shiftRight(8 * it).and(java.math.BigInteger.valueOf(0xFF)).toInt().toByte() }
            }
            // big mode: panjang byte minimal, first byte marker + value LE
            val be = v.toByteArray()
            val n = be.size
            require(n >= 4) { "compact big: panjang $n < 4" }
            val first = ((n - 4) shl 2) or 3
            return byteArrayOf(first.toByte()) + be.reversedArray()
        }

        /** SCALE Compact untuk Long (nonce/tip kecil). */
        fun compactLong(v: Long): ByteArray = compactBigInt(java.math.BigInteger.valueOf(v))

        private fun u32Le(v: Int): ByteArray = byteArrayOf(
            (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte(),
        )
    }

    // ============ Public API ============

    /** Rencana spend manual — validasi dasar sebelum signing. v1.10: +proxy. */
    suspend fun planSpend(
        wallet: Wallet,
        destAddress: String,
        amountFlop: Double,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Result<SpendPlan> {
        val cfg = settings.snapshot()
        val bal = liveBalanceFlop(wallet.address, proxy)
        val dest = destAddress.trim()
        if (dest.isEmpty()) return Result.failure(IllegalArgumentException("alamat tujuan kosong"))
        if (dest == wallet.address) return Result.failure(IllegalArgumentException("tujuan = sumber"))
        try {
            Ss58Codec.decode(dest) // checksum validation
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("alamat tujuan tidak valid (SS58): ${e.message}"))
        }
        if (amountFlop <= 0.0) return Result.failure(IllegalArgumentException("jumlah harus > 0"))
        if (amountFlop < 0.000001) return Result.failure(IllegalArgumentException("jumlah terlalu kecil"))
        // v1.17.3: reserve = saldo minimum wallet (default 2 FLOP, setting
        // user) + reserve fee lama — saldo tidak boleh turun di bawahnya.
        val reserve = cfg.minimumSaldoWallet +
            (if (cfg.accountMode == "manual") 0.001 else cfg.agentSpendReserve)
        if (bal - amountFlop < reserve) {
            return Result.failure(IllegalStateException(
                "saldo tidak cukup: %.6f FLOP tersedia, butuh %.6f + reserve %.6f".format(bal, amountFlop, reserve)))
        }
        return Result.success(SpendPlan(wallet, dest, amountFlop, bal))
    }

    /** Saldo live via RPC freeBalance (null-safe). v1.10: +proxy param. */
    suspend fun liveBalanceFlop(
        address: String,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Double =
        lease.withNetworkOrDirect("balance:$address") {
            val res = network.freeBalance(address, proxy)
            if (res.result == null) return@withNetworkOrDirect 0.0
            val raw = network.decodeFreeBalance(res.result) ?: return@withNetworkOrDirect 0.0
            network.formatUnits(raw).toDoubleOrNull() ?: 0.0
        }

    /**
     * v1.17: varian liveBalanceFlop yang MEMBEDAKAN "gagal cek" dari "saldo
     * 0" — return null saat rpc result null / decode null / parse null.
     * Dipakai tombol "Cek Saldo (wallet ini)": null → UI menampilkan
     * peringatan "cek gagal", bukan 0.0 yang menyesatkan.
     */
    suspend fun liveBalanceFlopOrNull(
        address: String,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Double? =
        lease.withNetworkOrDirect("balance:$address") {
            val res = network.freeBalance(address, proxy)
            if (res.result == null) return@withNetworkOrDirect null
            val raw = network.decodeFreeBalance(res.result) ?: return@withNetworkOrDirect null
            network.formatUnits(raw).toDoubleOrNull()
        }

    /**
     * v1.17: estimasi fee (FLOP) SATU tx transfer_keep_alive destAddress
     * sejumlah amountFlop dari fromAddress — tanpa submit, hanya query.
     * Pola PERSIS spendAtomic langkah 1-4 (runtime→genesis→nonce→call→
     * payload V4 immortal→sig dummy/signer dummy); hasil extrinsic dikirim ke
     * `payment_queryInfo` (partialFee wei → FLOP). Bila rpc pertama error,
     * dicoba SEKALI dengan argumen kedua "null" (node lama butuh placeholder
     * era). Gagal total → null (caller fallback ke konstanta konservatif).
     * Signer pakai pubkey fromAddress (sig dummy 0 — queryInfo tidak
     * memverifikasi signature, hanya butuh panjang byte benar).
     */
    suspend fun estimateFeeFlop(
        destAddress: String,
        amountFlop: Double,
        fromAddress: String,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Double? {
        val dest = destAddress.trim()
        val rtRes = network.rpc("state_getRuntimeVersion", emptyList(), proxy)
        if (rtRes.result == null) return null
        val rt = try {
            json.parseToJsonElement(rtRes.result).jsonObject
        } catch (_: Exception) {
            return null
        }
        val specVersion = rt["specVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: return null
        val txVersion = rt["transactionVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val genesis = network.rpc("state_getBlockHash", listOf("0"), proxy).result?.removeSurrounding("\"")
            ?: return null
        val genesisBytes = try {
            Hashing.fromHex(genesis)
        } catch (_: Exception) {
            return null
        }
        if (genesisBytes.size != 32) return null

        val nonceRes = network.rpc("system_accountNextIndex", listOf(fromAddress), proxy)
        val nonce = nonceRes.result?.removeSurrounding("\"")?.toBigIntegerOrNull()?.toLong() ?: return null

        // Call bytes sama spendAtomic (validasi SS58 dest → null bila rusak).
        val callBytes = try {
            buildTransferCall(
                palletIndex = BALANCES_PALLET_INDEX,
                callIndex = CALL_TRANSFER_KEEP_ALIVE,
                destAddress = dest,
                amountWei = flopToWei(amountFlop),
            )
        } catch (_: Exception) {
            return null
        }

        val nonceCompact = compactLong(nonce)
        val tipCompact = byteArrayOf(0)
        val payload = buildSigningPayload(
            callBytes, nonceCompact, tipCompact, specVersion, txVersion, genesisBytes,
        )

        // Sig dummy 64B 0 (queryInfo tidak verifikasi) + signer = pubkey
        // fromAddress — bentuk extrinsic identik signed V4 (0x84).
        val signer = try {
            Ss58Codec.decode(fromAddress).second
        } catch (_: Exception) {
            return null
        }
        if (signer.size != 32) return null
        val sig = ByteArray(64)
        val ext = buildSignedExtrinsic(
            signer, sig, nonceCompact, tipCompact, callBytes, specVersion,
        )
        val extHex = extrinsicSubmitHex(ext)

        val info = try {
            network.rpc("payment_queryInfo", listOf(extHex), proxy)
        } catch (_: Exception) {
            null
        }
        val raw = extractPartialFee(info?.result)
            ?: try {
                val retry = network.rpc("payment_queryInfo", listOf(extHex, "null"), proxy)
                extractPartialFee(retry.result)
            } catch (_: Exception) {
                null
            }
        val wei = raw ?: return null
        return weiToFlop(wei)
    }

    /** Ambil string partialFee (hex 0x…/desimal) dari hasil payment_queryInfo. */
    private fun extractPartialFee(resultJson: String?): String? {
        if (resultJson == null) return null
        val obj = try {
            json.parseToJsonElement(resultJson).jsonObject
        } catch (_: Exception) {
            return null
        }
        val v = obj["partialFee"]?.jsonPrimitive?.content ?: return null
        return parsePartialFeeWei(v)
    }

    /**
     * Parse partialFee wei: terima "0x…" hex atau string desimal; sampah /
     * negatif → null. Nilai balik string wei (bukan hex) siap weiToFlop.
     */
    fun parsePartialFeeWei(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("0x") || s.startsWith("0X")) {
            val hex = s.removePrefix("0x").removePrefix("0X")
            if (hex.isEmpty() || !hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                return null
            }
            val v = try {
                java.math.BigInteger(hex, 16)
            } catch (_: Exception) {
                null
            }
            return if (v != null && v.signum() >= 0) v.toString(10) else null
        }
        if (!s.all { it.isDigit() }) return null
        return s
    }

    /**
     * SPEND — kirim `amountFlop` dari wallet ke destAddress.
     * Flow mirror harness live_test.js:
     *  1. runtime info (specVersion, transactionVersion) + genesis + nonce
     *  2. call = transfer_keep_alive(dest, Compact<wei>)
     *  3. payload immortal sign sr25519 (context "substrate")
     *  4. submit author_submitExtrinsic → txHash
     *  5. poll verifikasi saldo turun
     */
    suspend fun spend(
        wallet: Wallet,
        destAddress: String,
        amountFlop: Double,
        /** v1.10: proxy aktivitas SPEND/RECOVERY — SATU proxy untuk seluruh
         *  attempt (runtime→nonce→sign→submit→verify) supaya konsisten; ganti
         *  proxy hanya antar-attempt (pemanggil mengatur retry). Null = direct.
         *  Ditempatkan SEBELUM pairProvider supaya trailing-lambda lama
         *  (test lama `spend(w,d,a){ pair }`) tetap menjadi pairProvider. */
        proxy: com.flop.airdrop.network.ProxySpec? = null,
        pairProvider: (Wallet) -> KeyPairFlop,
    ): TransferResult {
        val plan = planSpend(wallet, destAddress, amountFlop, proxy).getOrElse { e ->
            return TransferResult(false, error = e.message)
        }
        val pair = try {
            pairProvider(wallet)
        } catch (e: Exception) {
            return TransferResult(false, error = "pair error: ${e.message}")
        }

        // v1.9: seluruh jalur network tx (runtime→nonce→sign→submit→verifikasi)
        // dalam SATU lease atom — rotasi pesawat menunggu tx tuntas sepenuhnya.
        // v1.10: seluruh jalur itu juga lewat SATU proxy (param) — konsisten
        // sesuai assignment; tidak ganti proxy di tengah attempt.
        return lease.withNetworkOrDirect("spend:${wallet.address.take(8)}") {
            spendAtomic(plan, pair, proxy)
        }
    }

    /**
     * Inti spend dalam lease (dipanggil [spend]). Semua langkah 1-6 di sini;
     * jangan panggil dari luar — gunakan [spend] agar lease menyatu.
     */
    private suspend fun spendAtomic(
        plan: SpendPlan,
        pair: KeyPairFlop,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): TransferResult {
        // 1) runtime info & nonce
        val rpcRv = network.rpc("state_getRuntimeVersion", emptyList(), proxy)
        if (rpcRv.result == null) return TransferResult(false, error = "runtime version: ${rpcRv.error}")
        val rt = try {
            json.parseToJsonElement(rpcRv.result).jsonObject
        } catch (e: Exception) {
            return TransferResult(false, error = "parse runtime: ${e.message}")
        }
        val specVersion = rt["specVersion"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: return TransferResult(false, error = "specVersion hilang")
        val txVersion = rt["transactionVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val genesis = network.rpc("state_getBlockHash", listOf("0"), proxy).result?.trim('"')
            ?: return TransferResult(false, error = "genesis hash rpc gagal")
        val genesisBytes = try {
            Hashing.fromHex(genesis)
        } catch (e: Exception) {
            return TransferResult(false, error = "genesis hex: ${e.message}")
        }
        if (genesisBytes.size != 32) return TransferResult(false, error = "genesis != 32 byte")

        val nonceRes = network.rpc("system_accountNextIndex", listOf(plan.wallet.address), proxy)
        val nonce = nonceRes.result?.trim('"')?.toBigIntegerOrNull()?.toLong()
            ?: return TransferResult(false, error = "nonce rpc gagal: ${nonceRes.error}")

        // 2) call bytes: [palletIdx, callIdx] + MultiAddress::Id + Compact<wei>
        val callBytes = buildTransferCall(
            palletIndex = BALANCES_PALLET_INDEX,
            callIndex = CALL_TRANSFER_KEEP_ALIVE,
            destAddress = plan.destAddress,
            amountWei = flopToWei(plan.amountFlop),
        )

        // 3) signing payload V4 immortal:
        //    call | era(0x00) | nonce(Compact) | tip(Compact 0)
        //        | [mode(0x00) bila CheckMetadataHash] | specVersion u32LE
        //        | txVersion u32LE | genesis32 | genesis32 | [0x00 kosong bila CMH]
        //    v1.17.6: mode byte CheckMetadataHash wajib sejak runtime 1014056.
        val nonceCompact = compactLong(nonce)
        val tipCompact = byteArrayOf(0)
        val payload = buildSigningPayload(
            callBytes, nonceCompact, tipCompact, specVersion, txVersion, genesisBytes,
        )

        val sig = pair.sign(payload)
        if (sig.size != 64) return TransferResult(false, error = "signature ${sig.size}B != 64B")

        // 4) extrinsic signed V4:
        //    0x84 | 0x00+signerPub(32) | 0x01+sig(64) | era|nonce|tip[|mode] | call
        val ext = buildSignedExtrinsic(
            pair.publicKey, sig, nonceCompact, tipCompact, callBytes, specVersion,
        )

        // 5) submit — v1.17.6: hex dgn compact length-prefix (wajib runtime
        //    1014057; tanpa prefix node trap).
        val submit = network.rpc("author_submitExtrinsic", listOf(extrinsicSubmitHex(ext)), proxy)
        if (submit.result == null) {
            return TransferResult(false, error = "submit: ${submit.error}")
        }
        val txHash = submit.result.trim('"')

        // 6) verifikasi: poll saldo sumber turun / tujuan naik (maks ~30s)
        var after = plan.balanceFlop
        var verified = false
        for (i in 1..10) {
            delay(3000)
            after = liveBalanceFlop(plan.wallet.address, proxy)
            if (after < plan.balanceFlop - plan.amountFlop * 0.5) { verified = true; break }
            val destBal = liveBalanceFlop(plan.destAddress, proxy)
            if (destBal >= plan.amountFlop * 0.999) { verified = true; break }
        }
        return TransferResult(
            ok = true, txHash = txHash,
            spentFlop = plan.amountFlop,
            balanceBefore = plan.balanceFlop,
            balanceAfter = after,
            verified = verified,
        )
    }

    // ============ helpers ============

    /**
     * v1.17.6: signing payload V4 immortal. Runtime >= 1014056 menuntut
     * CheckMetadataHash: mode byte 0x00 (disabled) di extra SETELAH tip, dan
     * additionalSigned 0x00 kosong di AKHIR payload. Layout (CMH aktif):
     *  call | era00 | nonceC | tipC | mode00 | spec u32LE | txv u32LE
     *  | genesis32 | genesis32 | 00
     * Layout lama (runtime < 1014056) dipertahankan utk kompatibilitas.
     */
    private fun buildSigningPayload(
        callBytes: ByteArray,
        nonceCompact: ByteArray,
        tipCompact: ByteArray,
        specVersion: Int,
        txVersion: Int,
        genesisBytes: ByteArray,
    ): ByteArray {
        val cmh = checkMetadataHashRequired(specVersion)
        val modeByte = if (cmh) byteArrayOf(0x00.toByte()) else ByteArray(0)
        val tailByte = if (cmh) byteArrayOf(0x00.toByte()) else ByteArray(0)
        return callBytes +
            byteArrayOf(0x00.toByte()) + nonceCompact + tipCompact + modeByte +
            u32Le(specVersion) + u32Le(txVersion) + genesisBytes + genesisBytes + tailByte
    }

    /**
     * v1.17.6: extrinsic signed V4. Extra: era00 | nonceC | tipC [| mode00
     * bila CheckMetadataHash] — harus KONSISTEN dengan [buildSigningPayload].
     */
    private fun buildSignedExtrinsic(
        signerPub: ByteArray,
        sig: ByteArray,
        nonceCompact: ByteArray,
        tipCompact: ByteArray,
        callBytes: ByteArray,
        specVersion: Int,
    ): ByteArray {
        val modeByte = if (checkMetadataHashRequired(specVersion)) byteArrayOf(0x00.toByte()) else ByteArray(0)
        return byteArrayOf(0x84.toByte()) +
            byteArrayOf(0x00.toByte()) + signerPub +
            byteArrayOf(0x01.toByte()) + sig +
            byteArrayOf(0x00.toByte()) + nonceCompact + tipCompact + modeByte +
            callBytes
    }

    /**
     * v1.17.6: hex author_submitExtrinsic. Runtime FLOP 1014057 menuntut
     * extrinsic DIDAHULUI compact length-prefix (persis output polkadot-js:
     * 0x3d02|84…, len 145). Tanpa prefix node menjawab "wasm unreachable
     * trap" — terverifikasi live (scripts/verify-flop-runtime.js). Prefix
     * ditambahkan di SINI (bukan di [buildSignedExtrinsic]) supaya ext
     * tetap polos utk golden test & jurnal.
     */
    private fun extrinsicSubmitHex(ext: ByteArray): String =
        Hashing.toHex0x(compactBigInt(java.math.BigInteger.valueOf(ext.size.toLong())) + ext)

    /**
     * Call bytes transfer_keep_alive. Pallet index & call index runtime FLOP
     * testnet (metadata V14; [4,3] TERKONFIRMASI tetap valid di spec 1014057
     * via variant index eksplisit metadata — bila runtime ganti pallet order,
     * submit akan gagal dan index bisa diperbarui; fallback 404/parse error
     * dilaporkan jelas).
     */
    private fun buildTransferCall(
        palletIndex: Int,
        callIndex: Int,
        destAddress: String,
        amountWei: java.math.BigInteger,
    ): ByteArray {
        val pub = Ss58Codec.decode(destAddress).second
        require(pub.size == 32) { "pubkey != 32B" }
        val multiAddressId = byteArrayOf(0x00.toByte()) + pub
        return byteArrayOf(palletIndex.toByte(), callIndex.toByte()) +
            multiAddressId + compactBigInt(amountWei)
    }

    private fun String.toBigIntegerOrNull(): java.math.BigInteger? =
        runCatching { java.math.BigInteger(this) }.getOrNull()

}
