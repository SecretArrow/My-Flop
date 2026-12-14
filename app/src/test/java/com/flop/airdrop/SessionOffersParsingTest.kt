package com.flop.airdrop

import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test PARSING BODY /api/session-offers (AgentEngine.fetchOffers →
 * parseOffers). Audit 06 lapisan A: path kritis parsing network session-offers
 * TIDAK punya test sama sekali — padahal format live flopmesh memakai objek
 * nested di bawah key "offer" ({"data":[{"offer":{…}}]}), elemen langsung
 * juga didukung, dan elemen tanpa minEscrow harus dilewati. Salah baca
 * format = sesi compute tidak pernah terbeli (dampak finansial, terkait
 * audit 03 semantik spend: buildPlan bergantung pada daftar offer ini).
 *
 * Strategi: AgentEngine ASLI dengan seluruh kolaborator mockk relaxed
 * (pola SpendSemanticsTest); FlopNetwork di-mock fetchSessionOffers →
 * HttpResult dengan body yang dikendalikan test. fetchOffers() tanpa proxy
 * (lease null default) mengeksekusi parseOffers pada body tersebut.
 */
class SessionOffersParsingTest {

    private fun engineWith(body: String, code: Int = 200): AgentEngine {
        val network = mockk<FlopNetwork>()
        coEvery { network.fetchSessionOffers(any()) } returns HttpResult(code, body)
        return AgentEngine(
            app = mockk(relaxed = true),
            settings = mockk(relaxed = true),
            store = mockk(relaxed = true),
            walletManager = mockk(relaxed = true),
            network = network,
            faucetEngine = mockk(relaxed = true),
        )
    }

    @Test
    fun `format live nested offer di bawah key data offer terbaca`() = runTest {
        val body = """
            {"data":[{"offer":{
                "id":"offer-1","miner":"5MinerLive00000000000000000000000000",
                "minEscrow":"0.58","maxDuration":1200,
                "routable":true,"capacityHint":1}}]}
        """.trimIndent()

        val offers = engineWith(body).fetchOffers()

        assertEquals(1, offers.size)
        assertEquals("offer-1", offers[0].id)
        assertEquals(0.58, offers[0].minEscrow, 1e-9)
        assertEquals(1200, offers[0].maxDurationSec)
        assertTrue(offers[0].routable)
    }

    @Test
    fun `elemen langsung tanpa wrapper offer tetap didukung - fallback minEscrowFlop`() = runTest {
        val body = """
            {"data":[{"id":"offer-2","miner":"5M2","minEscrowFlop":"1.5","maxDurationSec":900}]}
        """.trimIndent()

        val offers = engineWith(body).fetchOffers()

        assertEquals(1, offers.size)
        assertEquals(1.5, offers[0].minEscrow, 1e-9)
    }

    @Test
    fun `offer tidak routable dan capacityHint nol difilter`() = runTest {
        val body = """
            {"data":[
              {"offer":{"id":"nr","miner":"5M","minEscrow":"0.5","routable":false}},
              {"offer":{"id":"cap0","miner":"5M","minEscrow":"0.5","capacityHint":0}},
              {"offer":{"id":"ok","miner":"5M","minEscrow":"0.5","capacityHint":1}}
            ]}
        """.trimIndent()

        val offers = engineWith(body).fetchOffers()

        assertEquals("hanya offer routable + capacity cukup yang lolos", 1, offers.size)
        assertEquals("ok", offers[0].id)
    }

    @Test
    fun `http non-200 dan body aneh menghasilkan daftar kosong - tidak crash`() = runTest {
        assertEquals("http 404 → kosong", 0, engineWith("{}", code = 404).fetchOffers().size)
        assertEquals("body bukan JSON → kosong", 0, engineWith("bukan json").fetchOffers().size)
        assertEquals("root array bukan object → kosong", 0, engineWith("[1,2,3]").fetchOffers().size)
        assertEquals(
            "elemen tanpa minEscrow dilewati",
            0,
            engineWith("""{"data":[{"id":"x","miner":"5M"}]}""").fetchOffers().size,
        )
    }
}
