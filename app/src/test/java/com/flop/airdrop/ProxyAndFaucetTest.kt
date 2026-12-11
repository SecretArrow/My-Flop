package com.flop.airdrop

import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import com.flop.airdrop.network.ProxyParser
import com.flop.airdrop.network.ProxySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test proxy parser (normalisasi semua format — spec 05) dan
 * faucet classification (spec 02 §6).
 */
class ProxyAndFaucetTest {

    // ================= Proxy normalize =================

    private fun norm(line: String): ProxySpec? = ProxyParser.normalize(line)

    @Test
    fun `http full with auth`() {
        val p = norm("http://user:pass@1.2.3.4:8080")!!
        assertEquals("http", p.scheme); assertEquals("1.2.3.4", p.host)
        assertEquals(8080, p.port); assertEquals("user", p.username); assertEquals("pass", p.password)
    }

    @Test
    fun `host port only defaults http`() {
        val p = norm("1.2.3.4:8080")!!
        assertEquals("http", p.scheme); assertEquals(8080, p.port)
        assertNull(p.username)
    }

    @Test
    fun `user pass host port`() {
        val p = norm("user:pass@1.2.3.4:8080")!!
        assertEquals("http", p.scheme); assertEquals("user", p.username)
    }

    @Test
    fun `socks5 explicit`() {
        val p = norm("socks5://1.2.3.4:1080")!!
        assertEquals("socks5", p.scheme); assertEquals(1080, p.port)
    }

    @Test
    fun `socks5h remote dns`() {
        val p = norm("socks5h://1.2.3.4:1080")!!
        assertEquals("socks5h", p.scheme)
    }

    @Test
    fun `suffix type SOCKS5`() {
        val p = norm("1.2.3.4:1080:SOCKS5")!!
        assertEquals("socks5", p.scheme)
    }

    @Test
    fun `four parts host port user pass`() {
        val p = norm("1.2.3.4:8080:user:pass")!!
        assertEquals("http", p.scheme); assertEquals("user", p.username); assertEquals("pass", p.password)
    }

    @Test
    fun `https scheme kept`() {
        val p = norm("https://1.2.3.4:443")!!
        assertEquals("https", p.scheme)
    }

    @Test
    fun `comment and blank ignored`() {
        assertNull(norm("# comment"))
        assertNull(norm(""))
        assertNull(norm("   "))
    }

    @Test
    fun `invalid scheme rejected`() {
        assertNull(norm("ftp://1.2.3.4:21"))
    }

    @Test
    fun `http variant for https`() {
        val p = norm("https://u:p@1.2.3.4:8080")!!
        val v = ProxyParser.httpVariant(p)!!
        assertEquals("http", v.scheme); assertEquals(8080, v.port)
        assertEquals("u", v.username)
    }

    // ================= Faucet classification =================

    private fun client(): FaucetClient {
        val net = FlopNetwork({ "https://testnet.flop.network" })
        return FaucetClient(net) { "https://faucet.flop.network" }
    }

    private fun res(code: Int, body: String = "{}", retry: String? = null, error: String? = null) =
        HttpResult(code, body, retry, error)

    @Test
    fun `classify ok`() {
        val c = client()
        assertEquals("OK", c.classifyOutcome(c.parseClaimResponse(res(200, """{"txHash":"0xabc"}"""))))
    }

    @Test
    fun `classify busy`() {
        val c = client()
        assertEquals("BUSY", c.classifyOutcome(c.parseClaimResponse(res(503, """{"refusal":"faucet_busy"}"""))))
    }

    @Test
    fun `classify cooldown 429`() {
        val c = client()
        assertEquals("COOLDOWN", c.classifyOutcome(c.parseClaimResponse(res(429, "{}"))))
    }

    @Test
    fun `classify sign 401`() {
        val c = client()
        assertEquals("SIGN", c.classifyOutcome(c.parseClaimResponse(res(401, """{"reason":"claim_signature_invalid"}"""))))
    }

    @Test
    fun `classify daily cap 402`() {
        val c = client()
        assertEquals("DAILY_CAP", c.classifyOutcome(c.parseClaimResponse(res(402, "{}"))))
    }

    @Test
    fun `classify nonce reused 409`() {
        val c = client()
        assertEquals("RETRY", c.classifyOutcome(c.parseClaimResponse(res(409, """{"refusal":"nonce_reused"}"""))))
    }

    @Test
    fun `classify net offline`() {
        val c = client()
        assertEquals("NET", c.classifyOutcome(c.parseClaimResponse(res(-1, "", null, "timeout"))))
    }

    @Test
    fun `classify pending 503`() {
        val c = client()
        assertEquals("PENDING", c.classifyOutcome(c.parseClaimResponse(res(503, """{"refusal":"grant_pending"}"""))))
    }

    @Test
    fun `round classification`() {
        val c = client()
        assertEquals("success", c.classifyRound(c.parseClaimResponse(res(200, """{"txHash":"0x"}"""))))
        assertEquals("transient", c.classifyRound(c.parseClaimResponse(res(503, "{}"))))
        assertEquals("terminal", c.classifyRound(c.parseClaimResponse(res(402, "{}"))))
    }

    @Test
    fun `nonce canonical`() {
        val c = client()
        assertEquals("1730000000000", c.canonicalNonce(1730000000000))
        assertTrue(c.canonicalNonce(1).matches(Regex("^\\d+$")))
    }

    // ================= system account key =================

    @Test
    fun `system account key format`() {
        val net = FlopNetwork({ "https://testnet.flop.network" })
        val addr = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
        val key = net.systemAccountKey(addr)
        assertTrue(key.startsWith("0x26aa394eea5630e07c48ae0c9558cef7"))
        assertEquals(162, key.length) // 0x + twox128 System + twox128 Account + blake2b128 + pubkey (80 byte)
    }

    @Test
    fun `decode free balance u128`() {
        val net = FlopNetwork({ "https://testnet.flop.network" })
        // AccountInfo: 16 byte prefix + free u128 LE
        val free = java.math.BigInteger("10000000000000000000") // 10 FLOP @18 dec
        val hex = ByteArray(16) + free.toByteArray().reversedArray().let {
            // u128 LE: byte nilai di awal field, sisanya nol (left-aligned).
            val b = it; ByteArray(16).also { arr -> System.arraycopy(b, 0, arr, 0, b.size) }
        }
        val decoded = net.decodeFreeBalance("0x" + com.flop.airdrop.crypto.Hashing.toHex(hex))
        assertEquals("10000000000000000000", decoded)
        assertEquals("10", net.formatUnits(decoded!!))  // 18 decimals default
    }
}
