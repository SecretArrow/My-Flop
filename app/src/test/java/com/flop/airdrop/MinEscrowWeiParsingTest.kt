package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.AgentEngine
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresi R2 (audit 03 P0 #1): parsing minEscrow STRING WEI.
 * Live flopmesh mengirim "890000000000000000" — toDoubleOrNull LAMA mem-parse
 * 8.9e17 → semua offer ditolak offerUsable → pipeline spend/refill mati.
 * Fix: BigDecimal dulu; >= 1e12 wei → /1e18. "890000000000000000" → 0.89.
 */
class MinEscrowWeiParsingTest {

    private val cfg = AppSettings.Snapshot() // offerMax 2.0 default v1.12

    private fun engine(): AgentEngine = AgentEngine(
        app = mockk(relaxed = true),
        settings = mockk(relaxed = true),
        store = mockk(relaxed = true),
        walletManager = mockk(relaxed = true),
        network = mockk(relaxed = true),
        faucetEngine = mockk(relaxed = true),
    )

    // Bentuk live persis: {"data":[{"offer":{...}}]}, minEscrow string wei.
    private val liveBody = """
        {"data":[
          {"offer":{"minEscrow":"890000000000000000","maxDuration":"1200",
             "miner":"5Ey8Miner1","capacityHint":2,"expiry":null}},
          {"offer":{"minEscrow":"580000000000000000","maxDuration":"900",
             "miner":"5Ey8Miner2","capacityHint":1,"expiry":null}},
          {"offer":{"minEscrow":"1750000000000000000","maxDuration":"1200",
             "miner":"5Ey8Miner3","capacityHint":4,"expiry":null}}
        ]}
    """.trimIndent()

    @Test
    fun `string wei 890000000000000000 ter-parse 0_89 FLOP dan usable`() {
        val offers = engine().parseOffers(liveBody)
        assertEquals(3, offers.size)
        assertEquals(0.89, offers[0].minEscrow, 1e-9)   // "890000000000000000" / 1e18
        assertEquals(0.58, offers[1].minEscrow, 1e-9)   // "580000000000000000" / 1e18
        assertEquals(1.75, offers[2].minEscrow, 1e-9)   // "1750000000000000000" / 1e18
        // Semua lolos batas v1.12 (0.89/0.58/1.75 <= 2.0) — pipeline hidup lagi.
        offers.forEach { o -> assertTrue("offer usable: ${o.minEscrow}", engine().offerUsable(o, cfg)) }
    }

    @Test
    fun `desimal FLOP murni tetap apa adanya (minEscrowFlop live 1_80)`() {
        val body = """{"data":[{"offer":{"minEscrow":"1.80","maxDuration":"1200","miner":"5M"}}]}"""
        val offers = engine().parseOffers(body)
        assertEquals(1, offers.size)
        assertEquals(1.80, offers[0].minEscrow, 1e-9)
    }

    @Test
    fun `nilai non-numerik ditolak tanpa crash`() {
        val body = """{"data":[{"offer":{"minEscrow":"abc","maxDuration":"1200","miner":"5M"}}]}"""
        assertTrue(engine().parseOffers(body).isEmpty())
    }

    @Test
    fun `batas 1e12 memisahkan wei dari FLOP`() {
        // 2 FLOP sebagai FLOP (2e0 < 1e12) — tetap 2.0, BUKAN 2e-18.
        val flop = engine().parseOffers("""{"data":[{"offer":{"minEscrow":"2","maxDuration":"60","miner":"5M"}}]}""")
        assertEquals(2.0, flop[0].minEscrow, 1e-9)
        // 2e12 wei = 2000 FLOP → /1e18 sebelum batas ini.
        val wei = engine().parseOffers("""{"data":[{"offer":{"minEscrow":"2000000000000000","maxDuration":"60","miner":"5M"}}]}""")
        assertEquals(0.002, wei[0].minEscrow, 1e-12) // 2e15 wei / 1e18 = 0.002
    }
}
