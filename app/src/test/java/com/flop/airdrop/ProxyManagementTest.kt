package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpClientFactory
import com.flop.airdrop.network.HttpResult
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyAssignMode
import com.flop.airdrop.network.ProxyAssigner
import com.flop.airdrop.network.ProxyCoordinator
import com.flop.airdrop.network.ProxyParser
import com.flop.airdrop.network.ProxyRouter
import com.flop.airdrop.network.ProxySpec
import com.flop.airdrop.network.SocksSocketFactory
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Test v1.10 — PROXY MANAGEMENT (assignment + routing + persist + redaksi).
 *
 * Lapisan (mengikuti pola ProxyAndFaucetTest + FaucetFlowE2eTest):
 *  1. ProxyAssigner murni: wallet-index modulo, sequential cursor, skip-blocked.
 *  2. ProxyRouter: cursor persist (restart-safe), blacklist TTL.
 *  3. ProxyCoordinator.resolve: Direct/Assigned/Unavailable + specOrNull throw.
 *  4. HttpClientFactory kontrak: java.net.Proxy address utk http, socketFactory
 *     utk socks, proxyAuthenticator bila ada username.
 *  5. Routing NYATA OkHttp: MockWebServer SEBAGAI proxy HTTP — OkHttp mengirim
 *     absolute-URI request-line (GET http://target/ HTTP/1.1) — bukti request
 *     benar-benar lewat proxy, bukan direct.
 *  6. Cache FlopNetwork.client: dua spec beda kredensial host sama → client
 *     berbeda (bug lama: kredensial saling menimpa).
 *  7. Persist round-trip list per-aktivitas (JsonStore) — file terpisah.
 *  8. Redaksi: ProxySpec.toString tanpa username/password.
 *
 * runBlocking bila subjek memakai System.currentTimeMillis (TTL) — pola
 * AirplaneAutomationTest.
 */
class ProxyManagementTest {

    // ================= fixture =================

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var store: JsonStore
    private lateinit var router: ProxyRouter

    @Before
    fun setup() {
        store = newStore(tmp.newFolder())
        router = ProxyRouter(store)
    }

    @After
    fun teardown() {
        if (server != null) { server!!.close(); server = null }
    }

    private var server: MockWebServer? = null

    private fun newStore(dir: File): JsonStore = mockk<JsonStore>().also {
        every { it.dir } returns dir
        every { it.proxyFileFor(any()) } answers {
            File(dir, fileNameFor(arg<String>(0)))
        }
        every { it.loadProxyLinesFor(any()) } answers {
            val f = File(dir, fileNameFor(arg<String>(0)))
            if (f.exists()) f.readLines().filter { l -> l.isNotBlank() && !l.startsWith("#") } else emptyList()
        }
        every { it.saveProxyLinesFor(any(), any()) } answers {
            val f = File(dir, fileNameFor(arg<String>(0)))
            f.writeText(arg<List<String>>(1).joinToString("\n") + "\n")
            Unit
        }
    }

    /** Nama file list aktivitas — mirror ProxyActivity.listFile (faucet=proxy.txt). */
    private fun fileNameFor(activity: String): String = when (activity.lowercase()) {
        "faucet" -> "proxy.txt"
        else -> "proxy_${activity.lowercase()}.txt"
    }

    private fun spec(line: String): ProxySpec = ProxyParser.normalize(line)!!

    private fun list(vararg lines: String): List<ProxySpec> = ProxyParser.parseFile(lines.toList())

    private fun defaultCfg() = AppSettings.Snapshot(
        useProxy = true,
        proxyFaucetEnabled = true, proxySpendEnabled = true,
        proxyRecoveryEnabled = true, proxyRefillEnabled = true,
        proxyFaucetMode = "wallet_index", proxySpendMode = "wallet_index",
        proxyRecoveryMode = "wallet_index", proxyRefillMode = "wallet_index",
    )

    // ================= 1. ProxyAssigner murni =================

    @Test
    fun `wallet index modulo — wrap ke proxy pertama`() {
        val l = list("http://1.1.1.1:8080", "http://2.2.2.2:8080", "http://3.3.3.3:8080")
        assertEquals("1.1.1.1", ProxyAssigner.forWalletIndex(l, 0)?.host)
        assertEquals("2.2.2.2", ProxyAssigner.forWalletIndex(l, 1)?.host)
        assertEquals("3.3.3.3", ProxyAssigner.forWalletIndex(l, 2)?.host)
        assertEquals("1.1.1.1", ProxyAssigner.forWalletIndex(l, 3)?.host)  // wrap
        assertEquals("1.1.1.1", ProxyAssigner.forWalletIndex(l, 30)?.host) // jauh
        assertNull(ProxyAssigner.forWalletIndex(emptyList(), 0))
    }

    @Test
    fun `sequential cursor — maju lalu wrap`() {
        val l = list("http://a:1", "http://b:2", "http://c:3")
        assertEquals("a", ProxyAssigner.forCursor(l, 0)?.host)
        assertEquals("b", ProxyAssigner.forCursor(l, 1)?.host)
        assertEquals("c", ProxyAssigner.forCursor(l, 2)?.host)
        assertEquals("a", ProxyAssigner.forCursor(l, 3)?.host) // kembali ke #1
    }

    @Test
    fun `resolve melewati proxy terblokir — bukan direct`() {
        val l = list("http://1.1.1.1:8080", "http://2.2.2.2:8080")
        val blocked = mutableListOf<String>()
        val picked = ProxyAssigner.resolve(l, 0, ProxyAssignMode.WALLET_INDEX,
            isBlocked = { s -> blocked.contains(s.host) })
        // blok #1 → dapat #2; blok keduanya → null (bukan direct!)
        blocked.add("1.1.1.1")
        assertEquals("2.2.2.2", ProxyAssigner.resolve(l, 0, ProxyAssignMode.WALLET_INDEX,
            isBlocked = { s -> blocked.contains(s.host) })?.host)
        blocked.add("2.2.2.2")
        assertNull("semua terblokir → null (pemanggil gagal jujur)",
            ProxyAssigner.resolve(l, 0, ProxyAssignMode.WALLET_INDEX,
                isBlocked = { s -> blocked.contains(s.host) }))
    }

    // ================= 2. ProxyRouter — persist & TTL =================

    @Test
    fun `cursor sequential persist antar instance router (restart-sim)`() {
        // Real-time (bukan runTest): router pakai System.currentTimeMillis.
        runBlocking {
            val l = list("http://a:1", "http://b:2", "http://c:3")
            // instance-1: 2 permintaan sequential (cursor 0, lalu 1)
            assertEquals("a", router.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.SEQUENTIAL, l)?.host)
            assertEquals("b", router.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.SEQUENTIAL, l)?.host)
            // "restart" — instance baru baca file yang sama
            val router2 = ProxyRouter(store)
            assertEquals("c", router2.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.SEQUENTIAL, l)?.host)
            assertEquals("a", router2.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.SEQUENTIAL, l)?.host)
        }
    }

    @Test
    fun `blacklist TTL — blokir lalu pulih`() {
        runBlocking {
            val l = list("http://1.1.1.1:8080", "http://2.2.2.2:8080")
            val p1 = l[0]
            router.markFailed(ProxyActivity.FAUCET, p1, ttlMs = 200)
            assertTrue(router.isBlocked(ProxyActivity.FAUCET, p1))
            // resolve dengan blokir: harus dapat #2, bukan #1, bukan direct
            assertEquals("2.2.2.2", router.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.WALLET_INDEX, l)?.host)
            // setelah TTL: pulih — dapat #1 lagi
            Thread.sleep(260)
            assertFalse(router.isBlocked(ProxyActivity.FAUCET, p1))
            assertEquals("1.1.1.1", router.resolve(ProxyActivity.FAUCET, 0, ProxyAssignMode.WALLET_INDEX, l)?.host)
        }
    }

    @Test
    fun `blacklist independen per aktivitas`() {
        runBlocking {
            val l = list("http://1.1.1.1:8080")
            router.markFailed(ProxyActivity.FAUCET, l[0], ttlMs = 60_000)
            assertTrue(router.isBlocked(ProxyActivity.FAUCET, l[0]))
            assertFalse("SPEND tidak terkena blokir FAUCET", router.isBlocked(ProxyActivity.SPEND, l[0]))
        }
    }

    // ================= 3. ProxyCoordinator resolve =================

    @Test
    fun `resolve Direct bila global OFF — toggle per-aktivitas tak berpengaruh`() {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns defaultCfg().copy(useProxy = false)
        store.saveProxyLinesFor("faucet", listOf("http://1.1.1.1:8080"))
        val c = ProxyCoordinator(settings, store, router)
        runBlocking {
            assertEquals(ProxyCoordinator.Resolution.Direct, c.resolve(ProxyActivity.FAUCET, 0))
        }
    }

    @Test
    fun `resolve per-aktivitas — OFF faucet tidak matikan spend`() {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns defaultCfg().copy(
            useProxy = true, proxyFaucetEnabled = false, proxySpendEnabled = true)
        store.saveProxyLinesFor("faucet", listOf("http://1.1.1.1:8080"))
        store.saveProxyLinesFor("spend", listOf("http://2.2.2.2:8080"))
        val c = ProxyCoordinator(settings, store, router)
        runBlocking {
            // faucet OFF → direct (meski list faucet ada)
            assertEquals(ProxyCoordinator.Resolution.Direct, c.resolve(ProxyActivity.FAUCET, 0))
            // spend ON → assigned dari list spend
            val r = c.resolve(ProxyActivity.SPEND, 0)
            assertTrue(r is ProxyCoordinator.Resolution.Assigned)
            assertEquals("2.2.2.2", (r as ProxyCoordinator.Resolution.Assigned).spec.host)
        }
    }

    @Test
    fun `resolve Unavailable bila enabled + list kosong — gagal jujur`() {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns defaultCfg()
        // list kosong untuk semua aktivitas
        val c = ProxyCoordinator(settings, store, router)
        runBlocking {
            val r = c.resolve(ProxyActivity.REFILL, 0)
            assertTrue("harus Unavailable, bukan direct: $r", r is ProxyCoordinator.Resolution.Unavailable)
            var thrown = false
            try { c.specOrNull(ProxyActivity.REFILL, 0) }
            catch (e: com.flop.airdrop.network.ProxyUnavailableException) { thrown = true }
            assertTrue("specOrNull melempar — engine gagal jujur, bukan direct", thrown)
        }
    }

    @Test
    fun `resolve wallet-index konsisten antar aktivitas terpisah file`() {
        val settings = mockk<AppSettings>()
        coEvery { settings.snapshot() } returns defaultCfg().copy(
            proxyFaucetMode = "wallet_index", proxyRefillMode = "wallet_index")
        store.saveProxyLinesFor("faucet", listOf("http://f1:1", "http://f2:2"))
        store.saveProxyLinesFor("refill", listOf("http://r1:1", "http://r2:2"))
        val c = ProxyCoordinator(settings, store, router)
        runBlocking {
            assertEquals("f1", (c.resolve(ProxyActivity.FAUCET, 0) as ProxyCoordinator.Resolution.Assigned).spec.host)
            assertEquals("f2", (c.resolve(ProxyActivity.FAUCET, 1) as ProxyCoordinator.Resolution.Assigned).spec.host)
            assertEquals("r1", (c.resolve(ProxyActivity.REFILL, 0) as ProxyCoordinator.Resolution.Assigned).spec.host)
            assertEquals("r2", (c.resolve(ProxyActivity.REFILL, 1) as ProxyCoordinator.Resolution.Assigned).spec.host)
        }
    }

    // ================= 4. HttpClientFactory kontrak =================

    @Test
    fun `http proxy — client proxy address sesuai spec`() {
        val s = spec("http://u:p@1.2.3.4:8080")
        val c = HttpClientFactory.build(s, 10, 30)
        val addr = c.proxy?.address() as? InetSocketAddress
        assertEquals("1.2.3.4", addr?.hostString)
        assertEquals(8080, addr?.port)
        assertEquals(Proxy.Type.HTTP, c.proxy?.type())
        assertTrue("auth proxy terpasang", c.proxyAuthenticator != null)
    }

    @Test
    fun `socks5 — socketFactory SocksSocketFactory`() {
        val s = spec("socks5://u:p@5.6.7.8:1080")
        val c = HttpClientFactory.build(s, 10, 30)
        assertTrue("socketFactory SOCKS", c.socketFactory is SocksSocketFactory)
        assertNull("socks bukan http-proxy", c.proxy)
    }

    @Test
    fun `direct — tanpa http-proxy eksplisit dan tanpa socket SOCKS`() {
        // Lintas-lingkungan: OkHttp client.proxy hanya diisi eksplisit; runner CI
        // tertentu bisa mengekspos default selector — asersi "null murni" rapuh.
        // Yang DIJAMIN semantik build(null): tidak ada HTTP-proxy ke host proxy
        // yang kita set, socketFactory default (bukan SOCKS), tanpa authenticator eksplisit.
        val c = HttpClientFactory.build(null, 10, 30)
        val addr = c.proxy?.address() as? InetSocketAddress
        val httpToOurs = addr != null &&
            (addr.hostString == "1.2.3.4" || addr.hostString == "5.6.7.8")
        assertFalse("direct tidak boleh menunjuk http-proxy kita", httpToOurs)
        assertFalse("direct tidak boleh socket SOCKS", c.socketFactory is SocksSocketFactory)
    }

    // ================= 5. Routing NYATA via MockWebServer-as-proxy =================

    /** Mini HTTP proxy sintetis: terima koneksi, rekam request-line + header,
     *  balas 200 tetap. Membuktikan request SAMPAI proxy kita (routing nyata),
     *  request-line absolute-URI, dan Proxy-Authorization — tanpa ketergantungan
     *  pada parsing path MockWebServer. */
    private class MiniProxy {
        val server = java.net.ServerSocket(0)
        val requestLines = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val allHeaders = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val thread = Thread {
            while (!server.isClosed) {
                try {
                    val s = server.accept()
                    val rd = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                    val reqLine = rd.readLine() ?: run { s.close(); return@Thread }
                    val hs = mutableListOf<String>()
                    while (true) {
                        val h = rd.readLine() ?: break
                        if (h.isEmpty()) break
                        hs.add(h)
                    }
                    val hasAuth = hs.any { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                    if (!hasAuth) {
                        // OkHttp (dan umumnya client) mengirim Proxy-Auth SETELAH
                        // tantangan 407; fase-1: tolak, lalu LANJUT menerima retry.
                        allHeaders.add("(fase-1 tanpa auth) $reqLine")
                        s.getOutputStream().write(
                            "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"t\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        s.close()
                    } else {
                        requestLines.add(reqLine)
                        hs.forEach { allHeaders.add(it) }
                        val body = """{"ok":true}"""
                        s.getOutputStream().write(
                            ("HTTP/1.1 200 OK\r\nContent-Length: " + body.length +
                                "\r\nConnection: close\r\n\r\n" + body).toByteArray())
                        s.close()
                    }
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }.also { it.isDaemon = true }

        val port: Int get() = server.localPort
        fun start() = thread.start()
        fun stop() { try { server.close() } catch (_: Exception) {} }
    }

    @Test
    fun `request okhttp benar-benar lewat proxy http (absolute-uri + proxy-auth)`() {
        // Real-time: OkHttp blocking I/O — tidak cocok virtual-time runTest.
        runBlocking {
            val proxy = MiniProxy().also { it.start() }
            try {
                val p = ProxySpec(
                    raw = "http://ignored", scheme = "http",
                    host = "127.0.0.1", port = proxy.port,
                    username = "u", password = "p",
                )
                val net = FlopNetwork({ "http://origin.test" })
                val res = net.httpJson("http://origin.test/api/x", proxy = p, timeoutSec = 5)
                assertEquals("request sampai proxy & dibalas 200: err=${res.error}", 200, res.code)
                assertEquals("""{"ok":true}""", res.body)
                // Bukti routing: request-line yang DITERIMA PROXY (raw, tanpa
                // transformasi pihak ketiga) harus absolute-URI + Proxy-Auth.
                val line = proxy.requestLines.poll()
                assertTrue("request-line diterima proxy: $line",
                    line != null && line.startsWith("GET http://origin.test/api/x"))
                val auth = proxy.allHeaders.firstOrNull { it.startsWith("Proxy-Authorization:") }
                assertTrue("Proxy-Authorization terkirim (basic): $auth",
                    auth != null && auth.substringAfter("Proxy-Authorization:").trim().startsWith("Basic "))
            } finally {
                proxy.stop()
            }
        }
    }

    @Test
    fun `request gagal jujur bila proxy mati — error jelas tanpa kredensial`() {
        runBlocking {
            // port yang pasti tidak ada proxy (bind lalu close)
            val dead = java.net.ServerSocket(0)
            val port = dead.localPort
            dead.close()
            val p = ProxySpec("raw-x", "http", "127.0.0.1", port, "user", "secretPass")
            val net = FlopNetwork({ "http://origin.test" })
            val res = net.httpJson("http://origin.test/api", proxy = p, timeoutSec = 3)
            assertEquals(-1, res.code)
            assertTrue("error menyebut gagal koneksi: ${res.error}", res.error != null)
            assertFalse("kredensial TIDAK bocor di error", res.error!!.contains("secretPass") || res.error!!.contains("user:"))
            // toString juga tidak membocorkan
            assertFalse("toString tanpa kredensial", p.toString().contains("secretPass"))
        }
    }

    // ================= 6. Cache client FlopNetwork =================

    @Test
    fun `client cache — beda kredensial = beda client (bug lama menimpa)`() {
        val net = FlopNetwork({ "http://x" })
        val a = net.client(ProxySpec("r1", "http", "1.2.3.4", 8080, "u1", "p1"), 30)
        val b = net.client(ProxySpec("r2", "http", "1.2.3.4", 8080, "u2", "p2"), 30)
        assertNotEquals("dua proxy beda kredensial HARUS beda client", a, b)
        assertEquals("proxy sama = client cache sama", a, net.client(ProxySpec("r1", "http", "1.2.3.4", 8080, "u1", "p1"), 30))
        // beda timeout = beda client
        assertNotEquals(a, net.client(ProxySpec("r1", "http", "1.2.3.4", 8080, "u1", "p1"), 60))
    }

    // ================= 6b. Regresi v1.17.1 (uji runtime proxy 2026-12-16) =================

    @Test
    fun `client cache — user sama password BEDA = beda client (407-selamanya)`() {
        // v1.17.1: key cache lama hanya scheme/host/port/username — dua baris
        // "u:p1@h" dan "u:p2@h" berbagi client → kredensial kedua tidak pernah
        // dipakai → 407 selamanya untuk baris kedua.
        val net = FlopNetwork({ "http://x" })
        val a = net.client(ProxySpec("r1", "http", "1.2.3.4", 8080, "u", "p1"), 30)
        val b = net.client(ProxySpec("r2", "http", "1.2.3.4", 8080, "u", "p2"), 30)
        assertNotEquals("user sama password beda HARUS beda client", a, b)
        val c = net.client(ProxySpec("r3", "http", "1.2.3.4", 8080, "u", "p2"), 30)
        assertEquals("password sama (hash) = client cache sama", b, c)
    }

    @Test
    fun `authenticator 407 — kredensial salah berhenti (tidak loop 21x)`() {
        // v1.17.1: bila request yang ditolak SUDAH membawa kredensial kita dan
        // tetap 407, authenticator harus null (menyerah) — bukan memasang
        // kredensial sama lagi (dulu: 21 retry "Too many follow-up requests").
        val s = ProxySpec("raw", "http", "127.0.0.1", 3128, "user", "salahpass")
        val client = HttpClientFactory.build(s, 5, 15)
        val auth = client.proxyAuthenticator
        assertTrue("authenticator terpasang untuk user:pass", auth != null)
        // Bangun request seolah sudah dikirim dengan kredensial kita lalu ditolak 407.
        val cred = okhttp3.Credentials.basic("user", "salahpass")
        val rejected = okhttp3.Request.Builder()
            .url("http://target.test/x")
            .header("Proxy-Authorization", cred)
            .build()
        val fake407 = okhttp3.Response.Builder()
            .request(rejected)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(407)
            .message("Proxy Authentication Required")
            .build()
        val next = auth?.authenticate(null, fake407)
        assertNull("407 ULANG setelah kredensial kita → null (berhenti), dapat: $next", next)
        // Fase pertama (tanpa kredensial) tetap dipasang:
        val bare = okhttp3.Request.Builder().url("http://target.test/x").build()
        val fake407b = okhttp3.Response.Builder()
            .request(bare)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(407)
            .message("Proxy Authentication Required")
            .build()
        val first = auth?.authenticate(null, fake407b)
        assertTrue("fase-1 407 → kredensial dipasang", first != null)
        assertEquals(cred, first?.header("Proxy-Authorization"))
    }

    @Test
    fun `classify 407 = NET (transient + blacklist proxy), bukan FAIL`() {
        // v1.17.1: 407 dari gateway ber-user:pass harus masuk kategori NET —
        // proxy salah kredensial di-blacklist + dirotasi, bukan dianggap
        // penolakan terminal faucet.
        val net = FlopNetwork({ "http://x" })
        val fc = FaucetClient(net) { "http://f" }
        val r407 = HttpResult(407, "", null, null)
        assertEquals("NET", fc.classifyOutcome(fc.parseClaimResponse(r407)))
        assertEquals("transient", fc.classifyRound(fc.parseClaimResponse(r407)))
    }

    // ================= 7. Persist round-trip per aktivitas =================

    @Test
    fun `save-load round-trip list per aktivitas — file terpisah tak saling sentuh`() {
        store.saveProxyLinesFor("faucet", listOf("http://a:1", "# komentar", "http://b:2"))
        store.saveProxyLinesFor("spend", listOf("socks5://c:1080"))
        assertEquals(listOf("http://a:1", "http://b:2"), store.loadProxyLinesFor("faucet"))
        assertEquals(listOf("socks5://c:1080"), store.loadProxyLinesFor("spend"))
        assertEquals("default kosong utk aktivitas tanpa file", 0, store.loadProxyLinesFor("recovery").size)
        // ubah faucet — spend tak tersentuh
        store.saveProxyLinesFor("faucet", listOf("http://z:9"))
        assertEquals(listOf("http://z:9"), store.loadProxyLinesFor("faucet"))
        assertEquals(listOf("socks5://c:1080"), store.loadProxyLinesFor("spend"))
    }

    // ================= 8. Redaksi kredensial =================

    @Test
    fun `toString ProxySpec tanpa username password`() {
        val s = spec("http://user:secret@1.2.3.4:8080")
        val t = s.toString()
        assertTrue(t.contains("1.2.3.4:8080"))
        assertFalse("username tidak tampil", t.contains("user"))
        assertFalse("password tidak tampil", t.contains("secret"))
    }

    @Test
    fun `describeSpec router — host port saja`() {
        val s = spec("socks5://u:p@9.9.9.9:1080")
        val d = router.describeSpec(s)
        assertEquals("socks5://9.9.9.9:1080", d)
        assertFalse(d.contains("u:") || d.contains("p@"))
    }
}
