package com.flop.airdrop

import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regresi v1.8.2: server testnet mengirim 503 dengan body
 * {"reason":"faucet_busy","retryAfterSeconds":N} — tanpa field refusal/code
 * dan sering tanpa header Retry-After. Dulu app hanya membaca refusal/code +
 * header → salah klasifikasi PENDING (delay 60s) padahal seharusnya BUSY
 * (delay 5s / honor retryAfter). Paritas referensi main.js:5920-5922:
 * reason body dibaca; retryAfter = header OR body.retryAfterSeconds.
 */
class FaucetBusyBodyTest {

    private val network = mockk<FlopNetwork>(relaxed = true)
    private val client = FaucetClient(network, { "https://faucet.example" })

    @Test
    fun `503 body faucet_busy tanpa header retry-after diklasifikasi BUSY`() {
        val r = client.parseClaimResponse(
            HttpResult(503, """{"reason":"faucet_busy","retryAfterSeconds":7}""", null, null)
        )
        assertEquals("faucet_busy", r.refusal)
        assertEquals(7L, r.retryAfterSec)
        assertEquals("BUSY", client.classifyOutcome(r))
        assertEquals("transient", client.classifyRound(r))
    }

    @Test
    fun `header retry-after diutamakan, body retryAfterSeconds jadi fallback`() {
        val withHeader = client.parseClaimResponse(
            HttpResult(503, """{"reason":"faucet_busy","retryAfterSeconds":7}""", "9", null)
        )
        assertEquals(9L, withHeader.retryAfterSec)
        val bodyOnly = client.parseClaimResponse(
            HttpResult(503, """{"reason":"faucet_busy","retryAfterSeconds":7}""", null, null)
        )
        assertEquals(7L, bodyOnly.retryAfterSec)
        val noHeaderNoBody = client.parseClaimResponse(
            HttpResult(503, """{"reason":"faucet_busy"}""", null, null)
        )
        assertNull(noHeaderNoBody.retryAfterSec)
        assertEquals("BUSY", client.classifyOutcome(noHeaderNoBody))
    }

    @Test
    fun `503 grant_pending tetap PENDING bukan BUSY`() {
        val r = client.parseClaimResponse(
            HttpResult(503, """{"refusal":"grant_pending"}""", null, null)
        )
        assertEquals("grant_pending", r.refusal)
        assertEquals("PENDING", client.classifyOutcome(r))
        assertEquals("transient", client.classifyRound(r))
    }

    @Test
    fun `503 reason lain tidak dianggap faucet_busy`() {
        val r = client.parseClaimResponse(
            HttpResult(503, """{"reason":"internal error"}""", null, null)
        )
        // tanpa refusal/code dan reason bukan faucet_busy → default 5xx retry_later
        assertEquals("retry_later", r.refusal)
        assertEquals("internal error", r.reason)
        assertEquals("PENDING", client.classifyOutcome(r))
    }

    @Test
    fun `200 txHash tetap OK dan tak terpengaruh`() {
        val r = client.parseClaimResponse(
            HttpResult(200, """{"txHash":"0xabc"}""", null, null)
        )
        assertEquals(true, r.ok)
        assertEquals("0xabc", r.txHash)
        assertEquals("OK", client.classifyOutcome(r))
    }
}
