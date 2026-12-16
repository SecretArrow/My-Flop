package com.flop.airdrop.engine

import com.flop.airdrop.data.AppSettings

/**
 * v1.14.3: AI BELANJA ADVISOR — kelas murni keputusan belanja FLOP.
 *
 * Prinsip "SELALU UNTUNG": advisor hanya merekomendasikan BUY bila
 * estimasi imbal hasil (voucher) melebihi harga sesi DENGAN margin,
 * saldo cukup (menyisakan reserve + biaya tx buffer), dan offer tidak
 * duplikat miner yang sedang aktif. Semua keputusan menyertakan `alasan`
 * (teks Indonesia jelas) untuk dipakai AI chat, log, dan UI Miners.
 *
 * MURNI (tanpa Context / network / disk): semua data masuk lewat
 * [AdviceInput]; pemanggil (MinerWatchEngine / AiActionRegistry) yang
 * mengumpulkan offers live, saldo, voucher, dan jurnal spend. Mudah
 * di-unit-test di JVM tanpa mock network.
 *
 * Estimasi imbal hasil — urutan sumber (terpercaya dulu):
 *  1. `rewardPerFlop`/`yieldRate` eksplisit dari [AdvisorOffer] (bila
 *     data offer live menyediakan — saat ini belum ada; heuristik lanjut).
 *  2. HEURISTIK ROI HISTORIS: rata-rata voucherDelta / spendFlop dari
 *     riwayat sesi sukses (jurnal + agent runs) — butuh minimal
 *     [MIN_ROI_SAMPLE] entri sukses, else konservatif (SKIP "data
 *     riwayat kurang").
 *  3. Bila riwayat tidak ada → SKIP konservatif; TIDAK PERNAH menebak
 *     angka untung tanpa dasar.
 *
 * Keputusan:
 *  - BUY  : ada offer lolos semua gate + ROI tertinggi (tie → untung
 *           nominal terbesar dipilih).
 *  - SKIP : ditolak — saldo kurang, rugi/margin tipis, duplikat miner
 *           aktif, atau riwayat kurang sample (konservatif).
 *  - WAIT : ditolak sementara — harga offer melebihi batas anggaran
 *           (spendMaxFlop/agentOfferMaxEscrow): menunggu offer lebih murah
 *           muncul; saldo tidak dibelanjakan sekarang.
 */
object SpendAdvisor {

    // ================= Kontrak data =================

    /** Satu offer miner untuk advisor (field dari AgentEngine.Offer + estimasi imbal). */
    data class AdvisorOffer(
        /** Index offer dalam daftar offers usable yang dikumpulkan pemanggil. */
        val index: Int,
        /** Id offer (key pembelian via buy_miner_slot / runSession). */
        val offerId: String,
        /** Address/id miner penjual. */
        val miner: String,
        /** Harga sesi (FLOP) — AgentEngine.Offer.minEscrow. */
        val minEscrow: Double,
        /** Durasi maksimum sesi (detik) — AgentEngine.Offer.maxDurationSec. */
        val maxDurationSec: Int,
        /**
         * Imbal hasil estimasi per sesi (FLOP) bila data offer menyediakan
         * field imbal (reward/yield/rate). Null = tidak tersedia → heuristik
         * ROI historis dipakai. Default null (format live flopmesh belum
         * menyertakan field imbal — dokumentasi heuristik di atas).
         */
        val estimatedRewardFlop: Double? = null,
    )

    /** Riwayat satu sesi sukses untuk heuristik ROI (dari jurnal/agent runs). */
    data class HistoryEntry(
        val spendFlop: Double,
        val voucherDelta: Double,
    )

    /** Saldo & voucher per wallet (alamat → nilai FLOP). */
    data class WalletFunds(
        val address: String,
        /** Saldo live/tersimpan FLOP wallet ini. */
        val balanceFlop: Double,
        /** Total voucher aktif wallet ini (vouchers.json / live). */
        val voucherFlop: Double,
    )

    /** Kumpulan input keputusan (semua sudah dikumpulkan pemanggil). */
    data class AdviceInput(
        val offers: List<AdvisorOffer>,
        val funds: List<WalletFunds>,
        /** Riwayat sesi sukses untuk ROI historis (spend → voucher delta). */
        val history: List<HistoryEntry>,
        val cfg: AppSettings.Snapshot,
        /** Miner yang sedang punya sesi aktif (duplikat-check). */
        val activeMiners: Set<String> = emptySet(),
        /** Cap anggaran belanja (FLOP); default agentOfferMaxEscrow. */
        val spendMaxFlop: Double? = null,
        /**
         * Address wallet pembeli yang dicatat penasihat (wallet terpilih
         * otomatis oleh [selectBuyingWallet]); dipakai hanya untuk teks
         * alasan agar pesan jelas wallet mana yang disarankan.
         */
        val preferredWalletAddress: String? = null,
    )

    /** Keputusan akhir advisor. */
    data class SpendAdvice(
        /** "BUY" | "SKIP" | "WAIT" (uppercase, kontrak UI/AI/log). */
        val decide: String,
        /** Offer terpilih saat BUY (null untuk SKIP/WAIT). */
        val offerIndex: Int?,
        /** Id offer terpilih saat BUY (null untuk SKIP/WAIT). */
        val offerId: String?,
        /** Alamat miner penjual offer terpilih (null bila tidak ada offer). */
        val miner: String?,
        /** Alasan teks Indonesia (dipakai AI chat & log). */
        val alasan: String,
        /** Skor kepercayaan 0..100 (BUY tinggi; SKIP/WAIT rendah). */
        val skor: Int,
        /** Estimasi imbal hasil sesi (FLOP); null bila tak terestimasi. */
        val estimasiImbal: Double?,
        /** Estimasi untung/rugi bersih (imbal − harga; null tak terestimasi). */
        val estimasiUntung: Double?,
        /** Sisa saldo wallet pembeli SETELAH belanja harga sesi. */
        val sisaSaldo: Double?,
        /** Total saldo semua wallet sekarang (konteks keputusan). */
        val totalSaldo: Double,
        /** "RENDAH" | "SEDANG" | "TINGGI" — risiko keputusan. */
        val riskLevel: String,
    )

    // ================= Konstanta =================

    /** Minimal sesi sukses di riwayat supaya ROI historis dipakai. */
    const val MIN_ROI_SAMPLE = 3

    /** Margin profit minimum: imbal harus > harga × (1 + margin). */
    const val PROFIT_MARGIN = 0.10

    /** Buffer aman di luar harga: reserve setting + buffer biaya tx (FLOP). */
    const val TX_BUFFER_FLOP = 0.05

    /** Faktor keamanan saldo: harga harus <= saldo × faktor (jangan >). */
    const val SAFETY_FACTOR = 0.8

    // ================= Titik masuk =================

    /**
     * Hitung keputusan belanja dari [input]. Pure function — tanpa I/O.
     * Urutan gate (gagal satu → offer ditolak dengan alasan gate pertama):
     * 1. saldo total kurang dari harga+buffer → SKIP (butuh faucet/refill).
     * 2. harga > batas penawaran (spendMaxFlop / agentOfferMaxEscrow) → WAIT.
     * 3. duplikat: miner sudah aktif → SKIP.
     * 4. ROI (eksplisit atau historis) rugi / margin tipis → SKIP.
     * 5. riwayat kurang sample & tanpa imbal eksplisit → SKIP konservatif.
     */
    fun advise(input: AdviceInput): SpendAdvice {
        val totalSaldo = input.funds.sumOf { it.balanceFlop }
        val totalVoucher = input.funds.sumOf { it.voucherFlop }
        val cap = input.spendMaxFlop ?: input.cfg.agentOfferMaxEscrow

        // 0) Tidak ada offer sama sekali → SKIP jujur.
        if (input.offers.isEmpty()) {
            return advice(
                "SKIP", null, null, null,
                "Belum ada offer miner aktif — tidak ada yang bisa dinilai.",
                skor = 0, imbal = null, untung = null, sisa = totalSaldo,
                totalSaldo = totalSaldo, risk = "RENDAH",
            )
        }

        // 1) Wallet dengan saldo terbesar dipakai sebagai kandidat pembeli
        //    (heuristik sederhana; drain MinerWatch membeli per-wallet).
        val buyer = selectBuyingWallet(input)
        val saldo = buyer?.balanceFlop ?: 0.0

        // 2) ROI historis: rata-rata voucherDelta/spendFlop sesi sukses.
        val roiHistoris = historicalRoi(input.history)

        // 3) Nilai tiap offer; kumpulkan kandidat BUY + alasan penolakan.
        data class Scored(
            val o: AdvisorOffer,
            val imbal: Double,
            val roi: Double,
            val untung: Double,
            val sisa: Double,
        )
        val candidates = ArrayList<Scored>()
        var bestReject: String? = null
        for (o in input.offers) {
            val reject = firstRejectReason(o, input, cap, roiHistoris, saldo)
            if (reject != null) {
                // v1.14.3 (fix CI): reject dari firstRejectReason SUDAH diformat
                // penuh (mengandung literal '%' dari '%.2f' dsb.) — kalau
                // di-string-template lagi dengan .format() akan memicu
                // UnknownFormatConversionException di runtime. Susun dengan
                // interpolasi polos, tanpa .format() kedua.
                if (bestReject == null) bestReject = "$reject (offer ${o.miner} ${"%.2f".format(o.minEscrow)} FLOP)"
                continue
            }
            val imbal = estimateReward(o, roiHistoris) ?: continue
            val roi = imbal / o.minEscrow
            candidates.add(
                Scored(
                    o = o,
                    imbal = imbal,
                    roi = roi,
                    untung = imbal - o.minEscrow,
                    sisa = saldo - o.minEscrow,
                )
            )
        }

        // 4) Tidak ada kandidat → keputusan dari sifat penolakan terbaik:
        //    penolakan "batas penawaran" → WAIT (tunggu offer murah); lainnya SKIP.
        if (candidates.isEmpty()) {
            val r = bestReject ?: "semua offer ditolak (tidak ada kandidat menguntungkan)"
            val waiting = r.contains("batas penawaran")
            // v1.14.3 (fix CI): r bisa mengandung '%' literal (mis. "(%.0f%%
            // margin belum tercapai)") — jangan gabungkan ke template
            // .format() kedua; interpolasi nilai langsung.
            val totalS = "%.2f".format(totalSaldo)
            val totalV = "%.2f".format(totalVoucher)
            return advice(
                if (waiting) "WAIT" else "SKIP", null, null, null,
                "$r — total saldo $totalS FLOP, voucher $totalV FLOP.",
                skor = 0, imbal = null, untung = null, sisa = saldo,
                totalSaldo = totalSaldo,
                risk = "RENDAH",
            )
        }

        // 5) BUY: kandidat ROI tertinggi (tie → untung nominal terbesar,
        //     lalu harga termurah) supaya pilihan deterministik.
        val best = candidates.maxWithOrNull(
            compareBy({ it.roi }, { it.untung }, { -it.o.minEscrow })
        )!!
        val alasan = (
            "BUY offer %s (%.2f FLOP, durasi %ds): estimasi imbal %.2f FLOP " +
                "(ROI %.0f%%, %s) — estimasi untung %.2f FLOP; sisa saldo " +
                "setelah belanja %.2f FLOP; skor %d/100."
            ).format(
                best.o.miner, best.o.minEscrow, best.o.maxDurationSec,
                best.imbal, best.roi * 100, roiSource(roiHistoris, input), best.untung,
                best.sisa, scoreOf(best.roi),
            )
        return advice(
            "BUY", best.o.index, best.o.offerId, best.o.miner, alasan,
            skor = scoreOf(best.roi), imbal = best.imbal, untung = best.untung,
            sisa = best.sisa, totalSaldo = totalSaldo, risk = riskOf(best.roi),
        )
    }

    // ================= Gate internal =================

    /**
     * Alasan penolakan PERTAMA untuk satu offer (null = lolos semua gate).
     * Urutan: saldo, batas harga (WAIT-able), duplikat, rugi, sample kurang.
     */
    private fun firstRejectReason(
        o: AdvisorOffer,
        input: AdviceInput,
        cap: Double,
        roiHistoris: Double?,
        saldoTerbesar: Double,
    ): String? {
        val reserve = input.cfg.agentSpendReserve + input.cfg.minimumSaldoWallet
        // Gate (a): saldo × safety factor harus menutup harga + buffer.
        // Kurang → penolakan "SKIP" (butuh faucet/refill dulu).
        if (o.minEscrow + TX_BUFFER_FLOP > saldoTerbesar * SAFETY_FACTOR ||
            o.minEscrow + reserve > saldoTerbesar
        ) {
            return "saldo kurang (butuh %.2f + reserve %.2f, tersedia %.2f)"
                .format(o.minEscrow, reserve, saldoTerbesar)
        }
        // Gate (b): batas anggaran penawaran → WAIT (tunggu offer murah).
        if (o.minEscrow > cap) {
            return "harga %.2f FLOP melebihi batas penawaran %.2f FLOP — tunggu offer lebih murah"
                .format(o.minEscrow, cap)
        }
        // Gate (c): duplikat miner aktif ekuivalen.
        if (o.miner in input.activeMiners) {
            return "miner ${o.miner} sudah punya sesi aktif (duplikat)"
        }
        // Gate (d): estimasi imbal.
        val imbal = estimateReward(o, roiHistoris)
        if (imbal == null) {
            return "data riwayat kurang (butuh >= $MIN_ROI_SAMPLE sesi sukses) — konservatif skip"
        }
        if (imbal <= o.minEscrow) {
            return "estimasi rugi: imbal %.2f <= harga %.2f FLOP".format(imbal, o.minEscrow)
        }
        if (imbal < o.minEscrow * (1.0 + PROFIT_MARGIN)) {
            return "margin untung terlalu tipis: imbal %.2f vs harga %.2f (%.0f%% margin belum tercapai)"
                .format(imbal, o.minEscrow, PROFIT_MARGIN * 100)
        }
        return null
    }

    /** Estimasi imbal per sesi: eksplisit offer dulu, lalu ROI historis × harga. */
    private fun estimateReward(o: AdvisorOffer, roiHistoris: Double?): Double? {
        o.estimatedRewardFlop?.let { return it }
        if (roiHistoris == null || roiHistoris <= 0.0) return null
        return roiHistoris * o.minEscrow
    }

    /** Rata-rata voucherDelta/spendFlop sesi sukses; null bila sample < [MIN_ROI_SAMPLE]. */
    fun historicalRoi(history: List<HistoryEntry>): Double? {
        val valid = history.filter { it.spendFlop > 0.0 && it.voucherDelta > 0.0 }
        if (valid.size < MIN_ROI_SAMPLE) return null
        return valid.map { it.voucherDelta / it.spendFlop }.average()
    }

    /** Pilih wallet pembeli: saldo terbesar yang >= harga termurah + reserve. */
    private fun selectBuyingWallet(input: AdviceInput): WalletFunds? =
        input.funds.maxByOrNull { it.balanceFlop }

    /** Skor 0..100 dari ROI (cap 100 pada ROI 200%). */
    private fun scoreOf(roi: Double): Int =
        (roi * 100.0).coerceIn(0.0, 200.0).toInt() / 2

    /** Level risiko dari ROI: tipis = TINGGI, sehat = SEDANG/RENDAH. */
    private fun riskOf(roi: Double): String = when {
        roi < 1.0 + PROFIT_MARGIN * 2 -> "TINGGI"
        roi < 1.5 -> "SEDANG"
        else -> "RENDAH"
    }

    /** Sumber estimasi utk teks alasan (transparan ke user). */
    private fun roiSource(roiHistoris: Double?, input: AdviceInput): String =
        if (input.offers.any { it.estimatedRewardFlop != null }) "imbal eksplisit offer"
        else if (roiHistoris != null) "ROI historis %.0f%%".format(roiHistoris * 100)
        else "estimasi konservatif"

    /** Builder [SpendAdvice] dengan normalisasi ringan. */
    private fun advice(
        decide: String,
        offerIndex: Int?,
        offerId: String?,
        miner: String?,
        alasan: String,
        skor: Int,
        imbal: Double?,
        untung: Double?,
        sisa: Double?,
        totalSaldo: Double,
        risk: String,
    ): SpendAdvice = SpendAdvice(
        decide = decide,
        offerIndex = offerIndex,
        offerId = offerId,
        miner = miner,
        alasan = alasan,
        skor = skor,
        estimasiImbal = imbal,
        estimasiUntung = untung,
        sisaSaldo = sisa,
        totalSaldo = totalSaldo,
        riskLevel = risk,
    )
}
