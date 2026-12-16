package com.flop.airdrop

import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Regression test fix "hex null": RPC result JSON null (akun belum ada di
 * chain) tidak boleh jadi string "null" — fromHex("null") akan crash
 * "invalid hex char". FlopNetwork dibuat dengan lambda URL (tanpa Context
 * Android, pola FaucetFlowE2eTest) dan MockWebServer sebagai RPC node.
 *
 * v1.17.2 semantik decodeFreeBalance BERUBAH: null/kosong/string-"null"
 * kini return null (bukan "0") — pemanggil membedakan "akun belum ada / cek
 * gagal" dari "saldo 0" (TransferEngine.liveBalanceFlopOrNull → UI peringatan,
 * FaucetEngine menulis entry error). Test ini disesuaikan dengan kontrak baru.
 */
class HexNullFixTest {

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

    private fun network(): FlopNetwork =
        FlopNetwork({ server.url("/").toString().trimEnd('/') })

    @Test
    fun `rpc result JSON null dikembalikan sebagai null bukan string null`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"jsonrpc":"2.0","id":1,"result":null}"""))
        val net = network()

        val res = net.rpc("state_getStorage", listOf("0xkey"))

        assertNull("result HARUS null (bukan string \"null\")", res.result)
        assertNull(res.error)
        assertEquals("200 tunggal tanpa retry", 1, server.requestCount)

        // v1.17.2: result null → decodeFreeBalance null (pemanggil yang
        // memutuskan fallback — liveBalanceFlop → 0.0, liveBalanceFlopOrNull
        // → null/"cek gagal"), BUKAN string "0" yang menyembunyikan kegagalan.
        assertNull(net.decodeFreeBalance(res.result))
    }

    @Test
    fun `rpc error object menghasilkan result null dan error terisi`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}"""))
        val res = network().rpc("state_getMetadata", emptyList())
        assertNull(res.result)
        assertNotNull(res.error)
    }

    @Test
    fun `decodeFreeBalance v1 17 2 - null string-null dan kosong return null`() {
        val net = network()
        // v1.17.2: input tidak terbaca → null (sinyal "cek gagal/akun belum
        // ada"), bukan "0" — mencegah saldo palsu 0 yang menyesatkan.
        assertNull(net.decodeFreeBalance(null))
        assertNull(net.decodeFreeBalance("null"))
        assertNull(net.decodeFreeBalance(""))
        assertNull(net.decodeFreeBalance("   "))
        assertNull(net.decodeFreeBalance("  \"null\"  "))
    }

    @Test
    fun `decodeFreeBalance hex valid tetap terbaca`() {
        val net = network()
        // AccountInfo: 16 byte header + free u128 LE = 5 wei
        val hex = "0x" + "00".repeat(16) + "05" + "00".repeat(15)
        val decoded = net.decodeFreeBalance(hex)
        assertNotNull("hex valid != null", decoded)
        assertEquals("5", decoded)
        // hex terlalu pendek (< 32 byte) -> tidak valid -> null
        assertNull(net.decodeFreeBalance("0x1234"))
    }
}
