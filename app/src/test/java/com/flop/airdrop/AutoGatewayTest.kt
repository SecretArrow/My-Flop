package com.flop.airdrop

import com.flop.airdrop.engine.AutoGatewayEngine
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit test pure-logic AutoGateway (v1.4.0): pickCandidate & parseFirstFreeModel.
 */
class AutoGatewayTest {

    @Test
    fun pickCandidate_sehatTercepatMenang() {
        val results = listOf(
            AutoGatewayEngine.Companion.Candidate("https://a", false, null),
            AutoGatewayEngine.Companion.Candidate("https://b", true, 250),
            AutoGatewayEngine.Companion.Candidate("https://c", true, 90),
            AutoGatewayEngine.Companion.Candidate("https://d", true, null), // sehat tapi tanpa latency
        )
        assertEquals("https://c", AutoGatewayEngine.pickCandidate(results))
    }

    @Test
    fun pickCandidate_takAdaYangSehat_null() {
        val results = listOf(
            AutoGatewayEngine.Companion.Candidate("https://a", false, 100),
            AutoGatewayEngine.Companion.Candidate("https://b", false, null),
        )
        assertNull(AutoGatewayEngine.pickCandidate(results))
    }

    @Test
    fun parseFirstFreeModel_modelGratisPertama() {
        val body = """
            {"data":[
              {"id":"vendor/paid","pricing":{"prompt":"0.001"}},
              {"id":"vendor/free","pricing":{"prompt":"0"}},
              {"id":"other/free2","pricing":{"prompt":"0.0"}}
            ]}
        """.trimIndent()
        assertEquals("vendor/free", AutoGatewayEngine.parseFirstFreeModel(body))
    }

    @Test
    fun parseFirstFreeModel_bodyRusak_null() {
        assertNull(AutoGatewayEngine.parseFirstFreeModel("bukan json {"))
        assertNull(AutoGatewayEngine.parseFirstFreeModel("{}"))
        assertNull(AutoGatewayEngine.parseFirstFreeModel("""{"data":[]}"""))
    }

    @Test
    fun kandidatRpc_satuSatunyaSesuaiDefault() {
        assertEquals(1, AutoGatewayEngine.RPC_CANDIDATES.size)
        assertEquals("https://testnet.flop.network", AutoGatewayEngine.RPC_CANDIDATE_MAIN)
        assertTrue(AutoGatewayEngine.RPC_CANDIDATES.first() == AutoGatewayEngine.RPC_CANDIDATE_MAIN)
    }
}
