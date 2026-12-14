package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletClaimState
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.NetworkLease
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.engine.WalletManager
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyCoordinator
import com.flop.airdrop.network.ProxyRouter
import com.flop.airdrop.network.ProxySpec
import com.flop.airdrop.network.RpcResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Test v1.10 — ENGINE-LEVEL ROUTING: bukti call-site BENAR-BENAR meneruskan
 * proxy per-aktivitas ke lapisan network (bukan hanya resolve di UI).
 *
 * Strategi (pola riset subagent #2): mock FlopNetwork & FaucetClient, rekam
 * argumen proxy per pemanggilan; assert proxy yang masuk = assignment yang
 * diharapkan untuk aktivitas+wallet tsb.
 *
 * Jalur yang diuji:
 *  A. FaucetEngine.singleClaim (faucet manual)  → proxy FAUCET wallet tsb.
 *  B. FaucetEngine.singleClaim (refill=true)     → proxy REFILL (bukan faucet).
 *  C. TransferEngine.spend (via spendAtomic)     → proxy SPEND/param ke rpc.
 *  D. RecoveryEngine path — proxy RECOVERY diteruskan ke transfer.spend.
 *  E. Engine-arg lama tetap: coordinator null → direct (kompatibilitas test lama).
 */
class ProxyEngineRoutingTest {

    // ================= fixture =================

    private val seenProxy = HashMap<String, ProxySpec?>()

    private fun settingsWith(mode: String, vararg lines: String, enabledAll: Boolean = true): AppSettings {
        val m = mockk<AppSettings>()
        coEvery { m.snapshot() } returns AppSettings.Snapshot(
            useProxy = true,
            proxyFaucetEnabled = enabledAll, proxySpendEnabled = enabledAll,
            proxyRecoveryEnabled = enabledAll, proxyRefillEnabled = enabledAll,
            proxyFaucetMode = mode, proxySpendMode = mode,
            proxyRecoveryMode = mode, proxyRefillMode = mode,
        )
        return m
    }

    /** Coordinator nyata dengan store fake in-memory (pola TemporaryFolder-less). */
    private fun coordinatorOf(dir: java.io.File, mode: String, vararg lines: String): Pair<ProxyCoordinator, AppSettings> {
        val settings = settingsWith(mode, *lines)
        val store = mockk<JsonStore>().also {
            every { it.dir } returns dir
            every { it.proxyFileFor(any()) } answers {
                java.io.File(dir, when (arg<String>(0).lowercase()) {
                    "faucet" -> "proxy.txt"; else -> "proxy_${arg<String>(0).lowercase()}.txt"
                })
            }
            every { it.loadProxyLinesFor(any()) } answers {
                val f = java.io.File(dir, when (arg<String>(0).lowercase()) {
                    "faucet" -> "proxy.txt"; else -> "proxy_${arg<String>(0).lowercase()}.txt"
                })
                if (f.exists()) f.readLines().filter { l -> l.isNotBlank() && !l.startsWith("#") } else emptyList()
            }
            every { it.saveProxyLinesFor(any(), any()) } answers {
                java.io.File(dir, "proxy_${arg<String>(0).lowercase()}.txt")
                    .writeText(arg<List<String>>(1).joinToString("\n") + "\n")
                Unit
            }
        }
        return ProxyCoordinator(settings, store, ProxyRouter(store)) to settings
    }

    private fun writeList(dir: java.io.File, activity: String, lines: List<String>) {
        val f = java.io.File(dir, when (activity.lowercase()) {
            "faucet" -> "proxy.txt"; else -> "proxy_${activity.lowercase()}.txt"
        })
        f.writeText(lines.joinToString("\n") + "\n")
    }

    // Address SS58 valid (checksum lolos Ss58Codec.decode — planSpend butuh itu).
    private val wallet1 = Wallet(id = 1, address = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV", createdAt = "2026-01-01T00:00:00Z")
    private val wallet2 = Wallet(id = 2, address = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY", createdAt = "2026-01-01T00:00:00Z")

    /** Rekam proxy yang diteruskan FaucetClient.claim (mock). */
    private fun recordingFaucetClient(tag: String): FaucetClient {
        val fc = mockk<FaucetClient>()
        coEvery { fc.canonicalNonce(any()) } returns "1"
        coEvery { fc.signClaimPayload(any(), any(), any(), any()) } returns "0xsig"
        every { fc.classifyOutcome(any()) } returns "OK"
        coEvery { fc.claim(any(), any(), any(), any(), any(), any()) } answers {
            // key = tag#<6-char awal address> — deterministik utk fixture valid.
            seenProxy["$tag#${arg<String>(0).take(6)}"] = arg<ProxySpec?>(4)
            FaucetClient.ClaimResult(httpCode = 200, ok = true, body = "{}", txHash = "0xabc")
        }
        return fc
    }

    // ================= A & B: singleClaim faucet vs refill =================

    @Test
    fun `singleClaim faucet manual pakai proxy FAUCET wallet-index`() {
        runBlocking {
            val dir = java.io.File("/tmp/proxytest-${System.nanoTime()}").apply { mkdirs() }
            try {
                writeList(dir, "faucet", listOf("http://faucet-proxy-1:8080", "http://faucet-proxy-2:8080"))
                writeList(dir, "refill", listOf("http://refill-proxy-1:8080", "http://refill-proxy-2:8080"))
                val (coord, settings) = coordinatorOf(dir, "wallet_index")
                // wallet index helper: id-1 (mirror default FlopEngine utk test)
                val engine = FaucetEngine(
                    app = mockk(relaxed = true), settings = settings,
                    store = mockk(relaxed = true), walletManager = mockk(relaxed = true),
                    network = mockk(relaxed = true),
                    faucetClient = recordingFaucetClient("A"), scope = kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.Dispatchers.Unconfined),
                    coordinator = coord, walletIndexOf = { it.id - 1 })
                engine.singleClaim(wallet1) // faucet manual (refill=false)
                assertEquals(
                    "claim faucet manual wallet#1 harus pakai proxy FAUCET #1",
                    "faucet-proxy-1",
                    seenProxy["A#5DfhGy"]?.host)
                engine.singleClaim(wallet2)
                assertEquals("wallet#2 → proxy FAUCET #2", "faucet-proxy-2", seenProxy["A#5Grwva"]?.host)
            } finally { dir.deleteRecursively() }
        }
    }

    @Test
    fun `singleClaim refill=true pakai proxy REFILL bukan FAUCET`() {
        runBlocking {
            val dir = java.io.File("/tmp/proxytest-${System.nanoTime()}").apply { mkdirs() }
            try {
                writeList(dir, "faucet", listOf("http://faucet-proxy-1:8080"))
                writeList(dir, "refill", listOf("http://refill-proxy-1:8080", "http://refill-proxy-2:8080"))
                val (coord, settings) = coordinatorOf(dir, "wallet_index")
                val engine = FaucetEngine(
                    app = mockk(relaxed = true), settings = settings,
                    store = mockk(relaxed = true), walletManager = mockk(relaxed = true),
                    network = mockk(relaxed = true),
                    faucetClient = recordingFaucetClient("B"), scope = kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.Dispatchers.Unconfined),
                    coordinator = coord, walletIndexOf = { it.id - 1 })
                engine.singleClaim(wallet1, refill = true)
                assertEquals(
                    "refill wallet#1 harus pakai proxy REFILL #1 (bukan faucet)",
                    "refill-proxy-1", seenProxy["B#5DfhGy"]?.host)
            } finally { dir.deleteRecursively() }
        }
    }

    // ================= C: TransferEngine.spend meneruskan proxy ke rpc =================

    @Test
    fun `spend meneruskan proxy param ke seluruh rpc calls`() {
        runBlocking {
            val net = mockk<FlopNetwork>(relaxed = true)
            val rpcArgs = java.util.concurrent.ConcurrentHashMap<String, ProxySpec?>()
            coEvery { net.rpc(any(), any(), any()) } answers {
                // Per-method: hasil rpc harus valid utk langkah BERIKUTNYA di
                // spendAtomic (rantai early-return: parse runtime → genesis 32B
                // → nonce → sign → submit). Result "\"0x12\"" polos gagal di
                // 'parse runtime' (jsonObject cast) setelah rpc pertama.
                val method = firstArg<String>()
                rpcArgs[method] = arg(2)
                when (method) {
                    "state_getRuntimeVersion" -> RpcResult(
                        result = "{\"specVersion\":10,\"transactionVersion\":1}", error = null)
                    "state_getBlockHash" -> RpcResult(
                        result = "\"0x" + "ab".repeat(32) + "\"", error = null)
                    "system_accountNextIndex" -> RpcResult(
                        result = "\"3\"", error = null)
                    "author_submitExtrinsic" -> RpcResult(
                        result = "\"0xfeed\"", error = null)
                    else -> RpcResult(result = "\"0x12\"", error = null)
                }
            }
            coEvery { net.freeBalance(any(), any()) } answers {
                // storage 32-byte: nonce/consumers (16B nol) + free u128 (16B besar)
                // → decodeFreeBalance menghasilkan saldo besar, planSpend lolos.
                val storage = "0x" + "00".repeat(16) + "ff".repeat(16)
                RpcResult(result = "\"" + storage + "\"", error = null)
            }
            // mock relaxed decodeFreeBalance/formatUnits mengembalikan default
            // (null/"" → saldo 0) sehingga planSpend early-return 'saldo tidak
            // cukup' SEBELUM rpc — stub eksplisit: 0xff*16 = 65535… u128 →
            // formatUnits(18 desimal) → saldo ~6.5e37 FLOP.
            coEvery { net.decodeFreeBalance(any()) } answers {
                firstArg<String?>()?.let { storage ->
                    storage.trim('"').removePrefix("0x").takeLast(64).padStart(64, '0')
                } ?: "0"
            }
            coEvery { net.formatUnits(any(), any()) } answers { "6.5535" }
            coEvery { net.httpJson(any(), any(), any(), any(), any(), any()) } answers {
                seenProxy["C-http"] = arg(4)
                HttpResult(200, "{}")
            }
            val settings = mockk<AppSettings>()
            coEvery { settings.snapshot() } returns AppSettings.Snapshot(accountMode = "automatic", agentSpendReserve = 0.001)
            val store = mockk<JsonStore>()
            every { store.loadWallets() } returns mutableListOf(wallet1, wallet2)
            val wm = mockk<WalletManager>(relaxed = true)
            val lease = NetworkLease(pollMs = 5)
            val transfer = TransferEngine(settings, store, net, lease)

            val px = ProxySpec("r", "http", "spend-proxy-9", 8080, null, null)
            // pair nyata yang sign 64-byte (mock relaxed sign()=null → early-return
            // 'signature != 64B' sebelum rpc submit).
            val realPair: com.flop.airdrop.crypto.KeyPairFlop = mockk {
                every { sign(any()) } answers {
                    ByteArray(64) { it.toByte() }
                }
                every { publicKey } returns ByteArray(32) { it.toByte() }
            }
            // dest BEDA dari sumber (planSpend menolak dest==sumber) + saldo besar:
            val res = transfer.spend(wallet1, wallet2.address, 0.5, px) { realPair }
            // Assertion membawa res.error — bila spend early-return (plan/pair/sign),
            // pesan langsung menunjukkan titik gagalnya (diagnostik, bukan tebak-tebakan).
            assertTrue(
                "rpc runtime menerima proxy spend — res.ok=${res.ok} res.error=${res.error} rpcArgs=${rpcArgs.keys}",
                rpcArgs.containsKey("state_getRuntimeVersion"))
            assertEquals("proxy spend diteruskan ke rpc", px, rpcArgs["state_getRuntimeVersion"])
            assertEquals(px, rpcArgs["state_getBlockHash"])
            assertEquals(px, rpcArgs["system_accountNextIndex"])
            assertEquals(px, rpcArgs["author_submitExtrinsic"])
        }
    }

    // ================= D: Recovery meneruskan proxy RECOVERY =================

    @Test
    fun `recovery spendLocked resolve proxy RECOVERY dan teruskan ke transfer`() {
        runBlocking {
            val dir = java.io.File("/tmp/proxytest-${System.nanoTime()}").apply { mkdirs() }
            try {
                writeList(dir, "recovery", listOf("http://recovery-proxy-1:8080"))
                val (coord, settingsCoord) = coordinatorOf(dir, "wallet_index")
                // TransferEngine mock yang merekam proxy param terakhir.
                val transfer = mockk<TransferEngine>()
                coEvery { transfer.liveBalanceFlop(any(), any()) } returns 10.0
                coEvery { transfer.spend(any(), any(), any(), any(), any()) } answers {
                    seenProxy["D"] = arg(3)
                    TransferEngine.TransferResult(ok = true, txHash = "0xrc", spentFlop = 1.0, balanceBefore = 2.0, balanceAfter = 1.0)
                }
                val jstore = mockk<JsonStore>()
                every { jstore.dir } returns dir
                val journal = com.flop.airdrop.data.SpendJournal(jstore)
                val pairProvider: suspend (Int) -> Pair<Wallet, String>? = { id ->
                    when (id) { 1 -> wallet1 to "mnemonic-x"; else -> null }
                }
                val rec = RecoveryEngine(
                    journal = journal, transfer = transfer, settings = settingsCoord,
                    scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                    pairProvider = pairProvider, coordinator = coord, walletIndexOf = { it.id - 1 })
                val out = rec.spendWithRecovery(1, wallet1.address, wallet1.address, 1.0)
                assertNotNull("outcome tidak null", out)
                assertEquals(
                    "recovery attempt harus pakai proxy RECOVERY #1",
                    "recovery-proxy-1", seenProxy["D"]?.host)
            } finally { dir.deleteRecursively() }
        }
    }

    // ================= E: kompatibilitas lama — coordinator null = direct =================

    @Test
    fun `coordinator null (test lama) — singleClaim direct lewat pool legacy`() {
        runBlocking {
            val settings = mockk<AppSettings>()
            coEvery { settings.snapshot() } returns AppSettings.Snapshot(
                useProxy = true, maxRetryAttempts = 1, requestTimeoutSec = 5.0)
            val store = mockk<JsonStore>(relaxed = true)
            // pool legacy: engine hanya reloadProxies() saat dipanggil
            every { store.loadProxyLines() } returns emptyList()
            val engine = FaucetEngine(
                app = mockk(relaxed = true), settings = settings, store = store,
                walletManager = mockk(relaxed = true), network = mockk(relaxed = true),
                faucetClient = recordingFaucetClient("E"),
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                coordinator = null) // test lama tanpa coordinator
            engine.singleClaim(wallet1)
            assertNull("tanpa coordinator + pool kosong → direct (null)", seenProxy["E#5DfhGy"])
        }
    }
}
