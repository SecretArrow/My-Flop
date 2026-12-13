package com.flop.airdrop

import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E2E alur klaim faucet level client (spec 02): sign -> claim -> classify OK.
 *
 * FaucetEngine butuh Context Android sehingga terlalu berat untuk JVM test;
 * alur inti identik dengan FaucetEngine.singleClaim (signClaimPayload ->
 * claim -> classifyOutcome) dan diuji di sini memakai FaucetClient nyata +
 * FlopNetwork nyata + MockWebServer sebagai faucet & RPC.
 *
 * Pair dibuat dari mnemonic test vector @polkadot lewat Sr25519Keyring
 * (WalletManager hanya membungkus keyring yang sama, tanpa Context pun sah).
 */
class FaucetFlowE2eTest {

    private val mnemonic = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
    private val address = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val genesis = "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800"

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun base(): String = server.url("/").toString().trimEnd('/')

    private fun network(): FlopNetwork = FlopNetwork({ base() })

    private fun faucetClient(): FaucetClient = FaucetClient(network()) { base() }

    // ================= sign (murni, tanpa server) =================

    @Test
    fun `signClaimPayload menghasilkan hex 0x yang terverifikasi`() {
        val keyring = Sr25519Keyring()
        val pair = keyring.keyPairFromMnemonic(mnemonic)
        assertEquals(address, pair.address)

        val client = faucetClient()
        val nonce = client.canonicalNonce(1730000000000)
        assertEquals("1730000000000", nonce)

        val sigHex = client.signClaimPayload(pair, genesis, address, nonce)
        assertTrue("signature harus 0x-hex", sigHex.startsWith("0x"))
        assertEquals("panjang signature sr25519 = 64 byte + prefix 0x", 2 + 64 * 2, sigHex.length)

        // pesan kanonik persis format spec 02 — verifikasi dengan sr25519 nyata
        val msg = "flop-faucet-agent/v1|$genesis|$address|$nonce"
        val sigBytes = com.flop.airdrop.crypto.Hashing.fromHex(sigHex.removePrefix("0x"))
        assertEquals(64, sigBytes.size)
        assertTrue("signature valid atas payload kanonik", pair.verify(msg.toByteArray(Charsets.UTF_8), sigBytes))
    }

    // ================= claim end-to-end via MockWebServer =================

    @Test
    fun `klaim sukses sign claim classify OK`() = runTest {
        val keyring = Sr25519Keyring()
        val pair = keyring.keyPairFromMnemonic(mnemonic)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"txHash":"0xabc"}"""))

        val client = faucetClient()
        val nonce = client.canonicalNonce(1730000000001)
        val sig = client.signClaimPayload(pair, genesis, address, nonce)
        val result = client.claim(address, nonce, sig, userAgent = null)

        assertTrue("klaim 200 harus ok", result.ok)
        assertEquals(200, result.httpCode)
        assertEquals("0xabc", result.txHash)
        assertEquals("OK", client.classifyOutcome(result))
        assertEquals("success", client.classifyRound(result))

        val req = server.takeRequest()
        assertEquals("/v1/testnet/agent-claims", req.path)
        assertEquals("POST", req.method)
        val body = req.body.readUtf8()
        assertTrue("body memuat address", body.contains(address))
        assertTrue("body memuat nonce kanonik", body.contains("1730000000001"))
        assertTrue("body memuat signature", body.contains(sig))
    }

    @Test
    fun `klaim gagal sign 401 diklasifikasikan SIGN`() = runTest {
        val keyring = Sr25519Keyring()
        val pair = keyring.keyPairFromMnemonic(mnemonic)

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"reason":"claim_signature_invalid"}"""))

        val client = faucetClient()
        val nonce = client.canonicalNonce(1730000000002)
        val sig = client.signClaimPayload(pair, genesis, address, nonce)
        val result = client.claim(address, nonce, sig, userAgent = null)

        assertTrue(!result.ok)
        assertEquals("SIGN", client.classifyOutcome(result))
        server.takeRequest()
    }

    @Test
    fun `genesis chain endpoint terbaca sebagai metadata klaim`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"genesisHash":"$genesis","network":"flop-testnet"}"""))
        val net = network()
        val chain = net.faucetChain(base(), cacheSec = 0, force = true)
        assertNotNull(chain)
        assertEquals(genesis, chain!!["genesisHash"]?.toString()?.trim('"'))
        val req = server.takeRequest()
        assertEquals("/chain", req.path)
    }

    @Test
    fun `rpc freeBalance mengambil storage System Account`() = runTest {
        val net = network()
        val storageKey = net.systemAccountKey(address)
        assertTrue(storageKey.startsWith("0x26aa394eea5630e07c48ae0c9558cef7"))

        // AccountInfo 32 byte: free u128 LE = 10 FLOP pada offset 16 (18 decimals)
        val free = java.math.BigInteger("10000000000000000000")
        val freeLe = ByteArray(16).also { arr ->
            val b = free.toByteArray().reversedArray() // BigInteger big-endian -> little-endian
            System.arraycopy(b, 0, arr, 0, b.size)
        }
        val storage = ByteArray(16) + freeLe
        val storageHex = "0x" + com.flop.airdrop.crypto.Hashing.toHex(storage)

        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"jsonrpc":"2.0","id":1,"result":"$storageHex"}"""
        ))
        val rpc = net.freeBalance(address)
        assertEquals(storageHex, rpc.result)
        assertEquals("10000000000000000000", net.decodeFreeBalance(rpc.result!!))  // 18 decimals
        assertEquals("10", net.formatUnits("10000000000000000000"))  // 18 decimals (chain /chain)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        // Buffer body hanya bisa dibaca sekali — simpan ke variabel dulu.
        val bodyStr = req.body.readUtf8()
        assertTrue(bodyStr.contains("state_getStorage"))
        assertTrue("body memuat storageKey", bodyStr.contains(storageKey))
    }
}
