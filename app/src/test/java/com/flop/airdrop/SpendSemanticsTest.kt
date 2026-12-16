package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.AgentEngine
import io.mockk.mockk
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test semantik belanja v1.12 (perubahan inti perilaku):
 *  1. computeSpend = KEBUTUHAN MINIMAL (bukan drain maksimal per wallet):
 *     dulu min(cap 9.9, saldo-reserve) → wallet kaya menguras ~9.8 tiap sesi;
 *     kini max(minFlop, minEscrow) — secukupnya, sisa saldo tetap di wallet.
 *  2. offerUsable memfilter PENAWARAN (agentOfferMaxEscrow, default 2.0):
 *     penawaran mahal tidak pernah masuk daftar belanja.
 *  3. Saldo tak cukup utk kebutuhan minimal + reserve → null (gagal jujur).
 */
class SpendSemanticsTest {

    private fun offer(minEscrow: Double) = AgentEngine.Offer(
        id = "o-$minEscrow",
        miner = "5TestMiner",
        minEscrow = minEscrow,
        maxDurationSec = 1200,
        routable = true,
        capacityFits = true,
        expiresAt = null,
        raw = buildJsonObject { },
    )

    // default v1.12: offerMax 2.0, minFlop 0.5, reserve 0.1.
    // v1.17.3: minimumSaldoWallet=0.0 eksplisit — test ini menguji SEMANTIK
    // spend murni (secukupnya vs drain); lantai saldo minimum 2 FLOP diuji
    // terpisah di MinimumSaldoAndProxyIndicatorTest.
    private val cfg = AppSettings.Snapshot(minimumSaldoWallet = 0.0)

    /**
     * Instance AgentEngine dgn seluruh kolaborator mockk relaxed —
     * offerUsable/computeSpend murni fungsi, kolaborator tak tersentuh.
     * Context android diperlukan ctor; mock relaxed cukup (tidak dipakai).
     */
    private fun engine(): AgentEngine = AgentEngine(
        app = mockk(relaxed = true),
        settings = mockk(relaxed = true),
        store = mockk(relaxed = true),
        walletManager = mockk(relaxed = true),
        network = mockk(relaxed = true),
        faucetEngine = mockk(relaxed = true),
    )

    // ================= 1. spend = kebutuhan minimal =================

    @Test
    fun `spend wallet kaya = kebutuhan minimal bukan drain`() {
        // Dulu: min(9.9, 9.9-0.1)=9.8 → drain hampir semua saldo.
        // Kini: max(0.5, null)=0.5 — secukupnya.
        val spend = engine().computeSpend(9.9, null, cfg)
        assertEquals(0.5, spend!!, 1e-9)
    }

    @Test
    fun `spend mengikuti escrow penawaran bila lebih tinggi dari minFlop`() {
        val spend = engine().computeSpend(9.9, 1.2, cfg)
        assertEquals(1.2, spend!!, 1e-9)
    }

    @Test
    fun `spend null saat saldo kurang dari kebutuhan + reserve`() {
        // saldo 0.55 - reserve 0.1 = 0.45 < need 0.5 → null (dulu juga null, tetap).
        assertNull(engine().computeSpend(0.55, null, cfg))
        // batas tepat: 0.6 - 0.1 = 0.5 >= 0.5 → lolos.
        assertEquals(0.5, engine().computeSpend(0.6, null, cfg)!!, 1e-9)
    }

    // ================= 2. batas penawaran =================

    @Test
    fun `penawaran di atas batas 2 FLOP tidak usable`() {
        val e = engine()
        assertFalse(e.offerUsable(offer(2.5), cfg))
        assertFalse(e.offerUsable(offer(8.9), cfg)) // penawaran mahal tak pernah dibeli
    }

    @Test
    fun `penawaran murah usable`() {
        val e = engine()
        assertTrue(e.offerUsable(offer(0.49), cfg)) // termurah live saat uji
        assertTrue(e.offerUsable(offer(2.0), cfg)) // tepat batas
    }

    @Test
    fun `batas penawaran bisa dinaikkan via setting`() {
        val e = engine()
        val naik = cfg.copy(agentOfferMaxEscrow = 5.0)
        assertTrue(e.offerUsable(offer(2.5), naik))
        assertFalse(e.offerUsable(offer(8.9), naik))
    }

    // ================= 3. kombinasi end-to-end kecil =================

    @Test
    fun `urutan belanja - penawaran termurah terpilih, spend secukupnya`() {
        // mirror buildPlan: offers sortedBy minEscrow, first yang terjangkau.
        // spend = max(minFlop, minEscrow): offer termurah 0.49 < lantai 0.5
        // → 0.5 (lantai tetap berlaku); bukan drain 1.9 (saldo-reserve).
        val e = engine()
        val offers = listOf(offer(0.49), offer(0.89), offer(1.95)).filter { e.offerUsable(it, cfg) }
        val balance = 2.0
        val best = offers.sortedBy { it.minEscrow }.firstOrNull { it.minEscrow <= balance - cfg.agentSpendReserve }
        val spend = e.computeSpend(balance, best?.minEscrow, cfg)
        assertEquals(0.5, spend!!, 1e-9) // lantai minFlop menang atas offer termurah — bukan 1.9 (drain)
    }

    @Test
    fun `urutan belanja - offer di atas lantai menentukan spend`() {
        // minEscrow 1.95 > minFlop 0.5 → spend mengikuti offer (bukan lantai).
        val e = engine()
        val spend = e.computeSpend(3.0, 1.95, cfg)
        assertEquals(1.95, spend!!, 1e-9) // secukupnya utk offer — bukan 2.9 (drain)
    }
}
