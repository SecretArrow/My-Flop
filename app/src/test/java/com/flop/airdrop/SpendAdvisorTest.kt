package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.SpendAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.14.3: unit test AI BELANJA ADVISOR — [SpendAdvisor] kelas MURNI
 * (tanpa Context/network/disk; semua input lewat AdviceInput), pola gaya
 * SpendSemanticsTest. Kasus wajib permintaan fitur:
 *  1. saldo kurang → SKIP (alasan menyebut saldo).
 *  2. offer profit (ROI historis bagus) → BUY offer terbaik (ROI tertinggi).
 *  3. semua offer rugi → SKIP (alasan rugi).
 *  4. data riwayat kurang (< MIN_ROI_SAMPLE) → konservatif SKIP.
 *  5. duplikat miner aktif → SKIP (alasan duplikat).
 * Plus: tidak ada offer → SKIP; batas anggaran tercapai → WAIT; safety
 * factor (saldo besar tapi offer > saldo×0.8) → SKIP.
 */
class SpendAdvisorTest {

    private fun offer(
        index: Int,
        miner: String,
        minEscrow: Double,
        durasi: Int = 900,
        reward: Double? = null,
    ) = SpendAdvisor.AdvisorOffer(
        index = index,
        offerId = "offer-$index",
        miner = miner,
        minEscrow = minEscrow,
        maxDurationSec = durasi,
        estimatedRewardFlop = reward,
    )

    private fun funds(saldo: Double) =
        listOf(SpendAdvisor.WalletFunds("5TestWalletPembeli0000000000000000000", saldo, 0.0))

    /** Riwayat sesi sukses: spend → voucher delta (ROI = delta/spend). */
    private fun history(vararg pairs: Pair<Double, Double>) =
        pairs.map { SpendAdvisor.HistoryEntry(it.first, it.second) }

    /** Default cfg: offerMax 2.0, minFlop 0.5, reserve 0.1. */
    private val cfg = AppSettings.Snapshot()

    private fun input(
        offers: List<SpendAdvisor.AdvisorOffer>,
        saldo: Double,
        history: List<SpendAdvisor.HistoryEntry> = emptyList(),
        activeMiners: Set<String> = emptySet(),
        cap: Double? = null,
        cfgOverride: AppSettings.Snapshot = cfg,
    ) = SpendAdvisor.AdviceInput(
        offers = offers,
        funds = funds(saldo),
        history = history,
        cfg = cfgOverride,
        activeMiners = activeMiners,
        spendMaxFlop = cap,
    )

    // ================= 1. saldo kurang → SKIP =================

    @Test
    fun `saldo kurang dari harga - SKIP dengan alasan saldo`() {
        // saldo 0.3, offer 0.58: 0.58+0.05 > 0.3*0.8 → gate saldo.
        val adv = SpendAdvisor.advise(
            input(offers = listOf(offer(0, "5MinerA", 0.58)), saldo = 0.3),
        )
        assertEquals("SKIP", adv.decide)
        assertNull(adv.offerId)
        assertTrue(adv.alasan.lowercase().contains("saldo"))
    }

    @Test
    fun `saldo besar tapi offer melebihi safety factor - SKIP bukan BUY`() {
        // saldo 1.0, offer 0.9: 0.9+0.05=0.95 > 1.0*0.8=0.8 → gate saldo
        // (menyisakan ruang biaya tx + buffer), keputusan SKIP menunggu
        // faucet/refill — tidak memaksakan belanja dengan saldo tipis.
        val adv = SpendAdvisor.advise(
            input(offers = listOf(offer(0, "5MinerB", 0.9)), saldo = 1.0),
        )
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.lowercase().contains("saldo"))
    }

    // ================= 2. offer profit → BUY terbaik =================

    @Test
    fun `ROI historis bagus - BUY offer ROI tertinggi`() {
        // ROI historis 200% (spend 0.5 → voucher 1.0): offer 0.8 untung.
        // Dua offer: 0.58 (imbal est 1.16, ROI 2.0) & 0.9 (imbal est 1.8,
        // ROI 2.0) — sama ROI, pilih untung nominal? kontrak: ROI tertinggi;
        // tie → maxByOrNull mengambil elemen terakhir sama-ROI. Pakai ROI
        // berbeda supaya deterministik: riwayat 250%.
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(
                    offer(0, "5MinerCheap", 0.58),
                    offer(1, "5MinerMid", 1.0),
                ),
                saldo = 9.0,
                history = history(0.4 to 1.0, 0.5 to 1.25, 0.6 to 1.5), // ROI 250%
            ),
        )
        assertEquals("BUY", adv.decide)
        assertEquals("offer-1", adv.offerId)
        assertEquals(1, adv.offerIndex)
        // imbal est = 2.5 × harga; offer 1.0 → 2.5 FLOP, untung 1.5.
        assertEquals(2.5, adv.estimasiImbal!!, 1e-9)
        assertEquals(1.5, adv.estimasiUntung!!, 1e-9)
        assertEquals(9.0 - 1.0, adv.sisaSaldo!!, 1e-9)
        assertTrue(adv.skor > 0)
        assertTrue(adv.alasan.contains("BUY"))
    }

    @Test
    fun `imbal eksplisit offer dipakai lebih dulu daripada heuristik`() {
        // offer dengan reward eksplisit 0.2 (rugi utk harga 0.58) —
        // heuristik ROI bagus diabaikan karena field imbal tersedia.
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerExpl", 0.58, reward = 0.2)),
                saldo = 9.0,
                history = history(0.4 to 1.0, 0.5 to 1.25, 0.6 to 1.5),
            ),
        )
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.contains("rugi") || adv.alasan.contains("imbal"))
    }

    // ================= 3. semua offer rugi → SKIP =================

    @Test
    fun `semua offer rugi - SKIP dengan alasan rugi`() {
        // ROI historis 50%: imbal est < harga semua offer → rugi.
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerA", 0.58), offer(1, "5MinerB", 1.0)),
                saldo = 9.0,
                history = history(0.5 to 0.2, 0.5 to 0.3, 0.5 to 0.25), // ROI 50%
            ),
        )
        assertEquals("SKIP", adv.decide)
        assertNull(adv.offerId)
        assertTrue(adv.alasan.contains("rugi"))
    }

    @Test
    fun `untung tapi margin tipis - SKIP konservatif`() {
        // ROI 105%: imbal 105% harga > harga tapi < margin 110% → tolak.
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerTipis", 0.58)),
                saldo = 9.0,
                history = history(0.5 to 0.525, 0.5 to 0.53, 0.5 to 0.525), // ROI 105%
            ),
        )
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.contains("margin") || adv.alasan.contains("tipis"))
    }

    // ================= 4. data riwayat kurang → konservatif =================

    @Test
    fun `riwayat kurang sample - SKIP konservatif dengan alasan data kurang`() {
        // hanya 2 entri sukses (< MIN_ROI_SAMPLE=3) & tanpa imbal eksplisit.
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerA", 0.58)),
                saldo = 9.0,
                history = history(0.5 to 1.0, 0.5 to 1.0),
            ),
        )
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.contains("data riwayat kurang"))
    }

    @Test
    fun `riwayat kosong sama sekali - SKIP konservatif`() {
        val adv = SpendAdvisor.advise(input(offers = listOf(offer(0, "5MinerA", 0.58)), saldo = 9.0))
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.contains("data riwayat kurang"))
    }

    // ================= 5. duplikat miner aktif → SKIP =================

    @Test
    fun `miner sudah aktif - SKIP dengan alasan duplikat`() {
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerDup", 0.58)),
                saldo = 9.0,
                history = history(0.4 to 1.0, 0.5 to 1.25, 0.6 to 1.5),
                activeMiners = setOf("5MinerDup"),
            ),
        )
        assertEquals("SKIP", adv.decide)
        assertTrue(adv.alasan.contains("duplikat") || adv.alasan.contains("aktif"))
    }

    @Test
    fun `duplikat satu miner - offer miner lain tetap dibeli`() {
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerDup", 0.5), offer(1, "5MinerBaru", 0.6)),
                saldo = 9.0,
                history = history(0.4 to 1.0, 0.5 to 1.25, 0.6 to 1.5),
                activeMiners = setOf("5MinerDup"),
            ),
        )
        assertEquals("BUY", adv.decide)
        assertEquals("offer-1", adv.offerId)
        assertEquals("5MinerBaru", adv.miner)
    }

    // ================= Tambahan: batas & kosong =================

    @Test
    fun `harga melebihi batas anggaran - WAIT alasan batas penawaran`() {
        val adv = SpendAdvisor.advise(
            input(
                offers = listOf(offer(0, "5MinerMahal", 5.0)),
                saldo = 9.0,
                history = history(0.4 to 1.0, 0.5 to 1.25, 0.6 to 1.5),
                cap = 2.0,
            ),
        )
        assertEquals("WAIT", adv.decide)
        assertTrue(adv.alasan.contains("batas penawaran"))
    }

    @Test
    fun `tidak ada offer sama sekali - SKIP jujur`() {
        val adv = SpendAdvisor.advise(input(offers = emptyList(), saldo = 9.0))
        assertEquals("SKIP", adv.decide)
        // v1.14.3 (fix CI): produksi menulis "Belum ada offer..." (kapital B)
        // — bandingkan case-insensitive agar tidak rapuh.
        assertTrue(adv.alasan.lowercase().contains("belum ada offer"))
    }

    @Test
    fun `semua advice memuat skor dan riskLevel`() {
        val a = SpendAdvisor.advise(input(offers = emptyList(), saldo = 1.0))
        assertTrue(a.skor in 0..100)
        assertTrue(a.riskLevel in listOf("RENDAH", "SEDANG", "TINGGI"))
        assertEquals(1.0, a.totalSaldo, 1e-9)
    }

    // ================= Helper ROI historis (kontrak publik) =================

    @Test
    fun `historicalRoi sample cukup - rata-rata delta per spend`() {
        val roi = SpendAdvisor.historicalRoi(history(0.5 to 1.0, 0.5 to 1.5, 0.5 to 1.25))
        assertNotNull(roi)
        // v1.14.3 (fix CI): impl = rata-rata RASIO (voucherDelta/spendFlop):
        // (1.0/0.5 + 1.5/0.5 + 1.25/0.5) / 3 = (2.0 + 3.0 + 2.5) / 3 = 2.5.
        // Ekspektasi lama 1.25 salah aritmetika (rata-rata delta mentah).
        assertEquals(2.5, roi!!, 1e-9)
    }

    @Test
    fun `historicalRoi sample kurang - null konservatif`() {
        assertNull(SpendAdvisor.historicalRoi(history(0.5 to 1.0)))
        assertNull(SpendAdvisor.historicalRoi(emptyList()))
    }

    @Test
    fun `historicalRoi mengabaikan entri nol dan negatif`() {
        val roi = SpendAdvisor.historicalRoi(
            history(0.5 to 0.0, 0.5 to 1.5, 0.0 to 1.25, 0.5 to 1.25, 0.5 to 1.25),
        )
        // entri valid: (1.5/0.5, 1.25/0.5, 1.25/0.5) = (3.0, 2.5, 2.5) → 8/3.
        assertEquals(8.0 / 3.0, roi!!, 1e-9)
    }
}
