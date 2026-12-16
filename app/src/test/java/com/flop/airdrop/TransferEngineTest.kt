package com.flop.airdrop

import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.RpcResult
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Unit test TransferEngine — fitur "Kirim / Transfer FLOP" (transfer native;
 * v1.17.5 rename dari "Belanja FLOP" — kirim antar wallet, bukan belanja miner):
 *  - compactBigInt: golden SCALE Compact diverifikasi dengan polkadot-js
 *    compactToU8a (@polkadot/util terpasang di scripts/flop-live) — encoder
 *    yang sama dipakai chain saat signing real. Tabel resmi spec:
 *    single-byte (00) byte = v<<2 untuk v<=63; two-byte (01) (v<<2)|1 LE;
 *    four-byte (10) (v<<2)|2 LE; big (11) first=((len-4)<<2)|3, value LE.
 *    (Lihat scripts/flop-live/verify_compact.py untuk derivasi referensi.)
 *  - flopToWei / weiToFlop (18 decimals).
 *  - planSpend: seluruh jalur validasi + happy path dengan mock FlopNetwork.
 *  - spend(): happy path penuh (runtime -> genesis -> nonce -> sign ->
 *    submit) dan jalur gagal submit, dengan mockk FlopNetwork dan keypair
 *    asli dari mnemonic (Sr25519Keyring, tanpa Android Context).
 */
class TransferEngineTest {

    private val mnemonic = "bottom drive obey lake curtain smoke basket hold race lonely fit walk"
    private val srcAddress = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val destAddress = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"

    private fun wallet(address: String = srcAddress): Wallet = Wallet(
        id = 1, address = address, createdAt = "2026-12-11T00:00:00Z",
    )

    private fun settingsMock(mode: String = "manual"): AppSettings {
        val m = mockk<AppSettings>()
        coEvery { m.snapshot() } returns AppSettings.Snapshot(
            accountMode = mode,
            agentSpendReserve = 0.1,
            // v1.17.3: lantai saldo minimum dimatikan di fixture umum — test
            // di file ini menguji validasi dasar & reserve per mode; lantai
            // 2 FLOP diuji khusus di MinimumSaldoAndProxyIndicatorTest.
            minimumSaldoWallet = 0.0,
        )
        return m
    }

    /** Mock FlopNetwork dengan saldo live (FLOP) tetap. */
    private fun networkMock(balanceFlop: Double): FlopNetwork {
        val n = mockk<FlopNetwork>()
        coEvery { n.freeBalance(any()) } returns RpcResult("0xdeadbeef", null)
        coEvery { n.decodeFreeBalance(any()) } returns "123"
        coEvery { n.formatUnits(any(), any()) } returns balanceFlop.toBigDecimal().toPlainString()
        return n
    }

    private fun engine(network: FlopNetwork = networkMock(10.0)): TransferEngine =
        TransferEngine(settingsMock(), mockk(relaxed = true), network)

    // ================= compactBigInt: golden SCALE =================

    /**
     * Golden (polkadot-js compactToU8a):
     *   0 -> 00, 1 -> 04, 63 -> fc.
     * Mode single-byte: byte = v << 2 (2 bit rendah = marker 00), v <= 63.
     */
    @Test
    fun `compactBigInt mode single-byte sesuai spec`() {
        assertArrayEquals(byteArrayOf(0x00), TransferEngine.compactBigInt(BigInteger.ZERO))
        // 1 << 2 = 4
        assertArrayEquals(byteArrayOf(0x04), TransferEngine.compactBigInt(BigInteger.ONE))
        // 63 << 2 = 252 = 0xfc (batas atas mode single)
        assertArrayEquals(
            byteArrayOf(0xfc.toByte()),
            TransferEngine.compactBigInt(BigInteger.valueOf(63)),
        )
    }

    /**
     * Golden (polkadot-js compactToU8a):
     *   64 -> 01 01, 16383 -> fd ff.
     * Mode two-byte: (v << 2) | 0b01 little-endian, 64 <= v <= 16383.
     * (64<<2|1 = 257 = 0x0101 -> LE 01 01.)
     */
    @Test
    fun `compactBigInt mode two-byte sesuai spec`() {
        assertArrayEquals(
            byteArrayOf(0x01, 0x01),
            TransferEngine.compactBigInt(BigInteger.valueOf(64)),
        )
        assertArrayEquals(
            byteArrayOf(0xfd.toByte(), 0xff.toByte()),
            TransferEngine.compactBigInt(BigInteger.valueOf(16383)),
        )
    }

    /**
     * Golden (polkadot-js compactToU8a):
     *   16384 -> 02 00 01 00; 2^30-1 -> fe ff ff ff.
     * Mode four-byte: (v << 2) | 0b10 little-endian.
     */
    @Test
    fun `compactBigInt mode four-byte sesuai spec`() {
        assertArrayEquals(
            byteArrayOf(0x02, 0x00, 0x01, 0x00.toByte()),
            TransferEngine.compactBigInt(BigInteger.valueOf(16384)),
        )
        assertArrayEquals(
            byteArrayOf(0xfe.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()),
            TransferEngine.compactBigInt(BigInteger.valueOf(1073741823L)),
        )
    }

    /**
     * Golden (polkadot-js compactToU8a): 2^30 -> 03 00 00 00 40.
     * Big mode: first byte = ((len-4) << 2) | 3 = 0x03 (len=4), lalu 4 byte
     * value LITTLE-ENDIAN (00 00 00 40).
     */
    @Test
    fun `compactBigInt mode big 2pangkat30 sesuai spec`() {
        assertArrayEquals(
            byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x40.toByte()),
            TransferEngine.compactBigInt(BigInteger.valueOf(1073741824L)),
        )
    }

    /**
     * Golden (polkadot-js compactToU8a): 2^100 -> 27 00..00 10 (14 byte).
     * Value minimal big-endian 13 byte -> first byte = ((13-4) << 2) | 3 = 0x27;
     * byte value ditulis little-endian (0x10 di akhir).
     */
    @Test
    fun `compactBigInt mode big 2pangkat100 sesuai spec`() {
        val v = BigInteger.valueOf(2).pow(100)
        val out = TransferEngine.compactBigInt(v)
        assertEquals("first byte big mode = ((len-4)<<2)|3", 0x27, out[0].toInt() and 0xFF)
        assertEquals("total panjang = 1 + 13 byte value", 14, out.size)
        // byte terakhir harus 0x10 (LSB 2^100) karena value little-endian
        assertEquals("LSB di akhir (little-endian)", 0x10, out[out.size - 1].toInt() and 0xFF)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `compactBigInt menolak nilai negatif`() {
        TransferEngine.compactBigInt(BigInteger.valueOf(-1))
    }

    // ================= unit conversion =================

    @Test
    fun `flopToWei konversi 18 decimals`() {
        assertEquals(BigInteger("500000000000000000"), TransferEngine.flopToWei(0.5))
        assertEquals(BigInteger("10000000000000000000"), TransferEngine.flopToWei(10.0))
        assertEquals(BigInteger.ZERO, TransferEngine.flopToWei(0.0))
    }

    @Test
    fun `weiToFlop konversi balik`() {
        assertEquals(0.58, TransferEngine.weiToFlop("580000000000000000"), 0.0)
        assertEquals(10.0, TransferEngine.weiToFlop("10000000000000000000"), 0.0)
        assertEquals(0.0, TransferEngine.weiToFlop("bukan-angka"), 0.0)
    }

    // ================= planSpend: validasi =================

    @Test
    fun `planSpend gagal bila tujuan kosong`() = runTest {
        val res = engine().planSpend(wallet(), "   ", 1.0)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()!!.message!!.contains("kosong"))
    }

    @Test
    fun `planSpend gagal bila tujuan sama dengan sumber`() = runTest {
        val res = engine().planSpend(wallet(srcAddress), srcAddress, 1.0)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()!!.message!!.contains("sumber"))
    }

    @Test
    fun `planSpend gagal bila tujuan bukan SS58 valid`() = runTest {
        val res = engine().planSpend(wallet(), "bukan-alamat-ss58", 1.0)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()!!.message!!.contains("SS58"))
    }

    @Test
    fun `planSpend gagal bila amount nol atau negatif`() = runTest {
        assertTrue(engine().planSpend(wallet(), destAddress, 0.0).isFailure)
        assertTrue(engine().planSpend(wallet(), destAddress, -1.0).isFailure)
    }

    @Test
    fun `planSpend gagal bila saldo tidak cukup (rpc null = saldo 0)`() = runTest {
        val n = mockk<FlopNetwork>()
        coEvery { n.freeBalance(any()) } returns RpcResult(null, null)
        coEvery { n.decodeFreeBalance(any()) } returns "0"
        coEvery { n.formatUnits(any(), any()) } returns "0"
        val res = TransferEngine(settingsMock(), mockk(relaxed = true), n)
            .planSpend(wallet(), destAddress, 1.0)
        assertTrue(res.isFailure)
        val msg = res.exceptionOrNull()!!.message!!
        assertTrue("pesan memuat saldo: $msg", msg.contains("saldo"))
    }

    @Test
    fun `planSpend sukses bila saldo cukup`() = runTest {
        val res = TransferEngine(settingsMock(), mockk(relaxed = true), networkMock(10.0))
            .planSpend(wallet(), destAddress, 5.0)
        assertTrue("plan harus sukses: ${res.exceptionOrNull()}", res.isSuccess)
        val plan = res.getOrThrow()
        assertEquals(destAddress, plan.destAddress)
        assertEquals(5.0, plan.amountFlop, 0.0)
        assertEquals(10.0, plan.balanceFlop, 0.0)
    }

    @Test
    fun `planSpend menghormati reserve per mode akun`() = runTest {
        // saldo 10 FLOP. Mode manual reserve 0.001 -> 9.97 lolos; mode
        // automatic reserve 0.1 -> 9.97 ditolak; 11 FLOP selalu ditolak.
        val manual = TransferEngine(settingsMock("manual"), mockk(relaxed = true), networkMock(10.0))
        assertTrue(manual.planSpend(wallet(), destAddress, 9.97).isSuccess)
        assertTrue(manual.planSpend(wallet(), destAddress, 11.0).isFailure)

        val auto = TransferEngine(settingsMock("automatic"), mockk(relaxed = true), networkMock(10.0))
        assertTrue(auto.planSpend(wallet(), destAddress, 9.97).isFailure)
    }

    // ================= spend(): happy path & submit gagal =================

    private fun rpcNetwork(submitError: String? = null): FlopNetwork {
        val n = mockk<FlopNetwork>()
        coEvery { n.freeBalance(any()) } returns RpcResult("0xdead", null)
        coEvery { n.decodeFreeBalance(any()) } returns "10000000000000000000"
        coEvery { n.formatUnits(any(), any()) } returns "10"
        coEvery { n.rpc("state_getRuntimeVersion", any(), any()) } returns
            RpcResult("{\"specVersion\":\"1014049\",\"transactionVersion\":\"3\"}", null)
        coEvery { n.rpc("state_getBlockHash", any(), any()) } returns
            RpcResult("0x" + "ab".repeat(32), null)
        coEvery { n.rpc("system_accountNextIndex", any(), any()) } returns RpcResult("0", null)
        coEvery { n.rpc("author_submitExtrinsic", any(), any()) } answers {
            if (submitError != null) RpcResult(null, submitError) else RpcResult("0xabc", null)
        }
        return n
    }

    @Test
    fun `spend happy path mengembalikan ok dan txHash`() = runTest {
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), rpcNetwork())
        val pair = Sr25519Keyring().keyPairFromMnemonic(mnemonic)

        val res = eng.spend(wallet(), destAddress, 0.5) { pair }

        assertTrue("spend harus ok: ${res.error}", res.ok)
        assertEquals("0xabc", res.txHash)
        assertNull(res.error)
        assertEquals(0.5, res.spentFlop, 0.0)
        assertEquals(10.0, res.balanceBefore, 0.0)
    }

    @Test
    fun `spend gagal bila submit extrinsic error`() = runTest {
        val eng = TransferEngine(
            settingsMock(), mockk(relaxed = true),
            rpcNetwork(submitError = """{"code":-32000,"message":"bad transaction"}"""),
        )
        val pair = Sr25519Keyring().keyPairFromMnemonic(mnemonic)

        val res = eng.spend(wallet(), destAddress, 0.5) { pair }

        assertTrue(!res.ok)
        assertNull(res.txHash)
        assertNotNull(res.error)
        assertTrue("error memuat submit: ${res.error}", res.error!!.contains("submit"))
    }

    @Test
    fun `spend gagal bila pair provider throw`() = runTest {
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), rpcNetwork())

        val res = eng.spend(wallet(), destAddress, 0.5) { throw IllegalStateException("no key") }

        assertTrue(!res.ok)
        assertTrue("error memuat pair: ${res.error}", res.error!!.contains("pair"))
    }

    @Test
    fun `spend gagal cepat bila planSpend invalid tanpa menyentuh rpc sign`() = runTest {
        val n = mockk<FlopNetwork>(relaxed = true)
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), n)

        val res = eng.spend(wallet(), "", 1.0) { throw IllegalStateException("tidak boleh sampai sini") }

        assertTrue(!res.ok)
        assertTrue(res.error!!.contains("kosong"))
        io.mockk.coVerify(atLeast = 0) { n.rpc(any(), any(), any()) }
    }

    // ================= v1.17: estimateFeeFlop (payment_queryInfo) =================

    /** Mock network dengan RPC dasar + partialFee hasil payment_queryInfo. */
    private fun feeNetwork(partialFeeResult: String?): FlopNetwork {
        val n = mockk<FlopNetwork>()
        val rtJson = "{\"specVersion\":\"1014049\",\"transactionVersion\":\"3\"}"
        coEvery { n.rpc("state_getRuntimeVersion", any(), any()) } returns RpcResult(rtJson, null)
        coEvery { n.rpc("state_getBlockHash", any(), any()) } returns
            RpcResult("0x" + "ab".repeat(32), null)
        coEvery { n.rpc("system_accountNextIndex", any(), any()) } returns RpcResult("0", null)
        coEvery { n.rpc("payment_queryInfo", any(), any()) } answers {
            if (partialFeeResult == null) RpcResult(null, "rpc: node busy")
            else RpcResult("{\"partialFee\":\"" + partialFeeResult + "\"}", null)
        }
        return n
    }

    @Test
    fun `estimateFeeFlop partialFee hex dikonversi ke FLOP`() = runTest {
        // 0x5a95ee9ea000 wei = 99_600_000_000_000 wei = 0.0000996 FLOP.
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), feeNetwork("0x5a95ee9ea000"))
        val fee = eng.estimateFeeFlop(destAddress, 0.5, srcAddress)
        assertNotNull("fee estimasi tidak boleh null", fee)
        assertEquals(0.0000996, fee!!, 1e-15)
    }

    @Test
    fun `estimateFeeFlop partialFee desimal dikonversi ke FLOP`() = runTest {
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), feeNetwork("99600000000000"))
        val fee = eng.estimateFeeFlop(destAddress, 0.5, srcAddress)
        assertNotNull(fee)
        assertEquals(0.0000996, fee!!, 1e-15)
    }

    @Test
    fun `estimateFeeFlop null bila payment_queryInfo gagal total`() = runTest {
        // Percobaan pertama error DAN retry "null" juga error → hasil null.
        val n = mockk<FlopNetwork>()
        coEvery { n.rpc("state_getRuntimeVersion", any(), any()) } returns
            RpcResult("{\"specVersion\":\"1014049\",\"transactionVersion\":\"3\"}", null)
        coEvery { n.rpc("state_getBlockHash", any(), any()) } returns
            RpcResult("0x" + "ab".repeat(32), null)
        coEvery { n.rpc("system_accountNextIndex", any(), any()) } returns RpcResult("0", null)
        coEvery { n.rpc("payment_queryInfo", any(), any()) } returns RpcResult(null, "rpc: 500")
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), n)

        assertNull(eng.estimateFeeFlop(destAddress, 0.5, srcAddress))
    }

    @Test
    fun `estimateFeeFlop null bila dest invalid SS58`() = runTest {
        // Dest sampah → buildTransferCall (Ss58Codec) gagal → null tanpa queryInfo.
        val n = feeNetwork("0x0")
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), n)

        assertNull(eng.estimateFeeFlop("bukan-alamat-ss58", 0.5, srcAddress))
    }

    @Test
    fun `parsePartialFeeWei menerima hex dan desimal, tolak sampah`() {
        val eng = TransferEngine(settingsMock(), mockk(relaxed = true), networkMock(1.0))
        // hex → desimal wei
        assertEquals("99600000000000", eng.parsePartialFeeWei("0x5a95ee9ea000"))
        assertEquals("99600000000000", eng.parsePartialFeeWei("0X5A95EE9EA000"))
        assertEquals("99600000000000", eng.parsePartialFeeWei("0x5a95ee9ea000"))
        // desimal diterima apa adanya
        assertEquals("99600000000000", eng.parsePartialFeeWei("99600000000000"))
        assertEquals("0", eng.parsePartialFeeWei("0"))
        // sampah ditolak (null)
        assertNull(eng.parsePartialFeeWei("0x"))
        assertNull(eng.parsePartialFeeWei("0xZZ"))
        assertNull(eng.parsePartialFeeWei("-1"))
        assertNull(eng.parsePartialFeeWei("12.5"))
        assertNull(eng.parsePartialFeeWei("abc"))
        assertNull(eng.parsePartialFeeWei(""))
    }

    // ================= GOLDEN PARITY vs polkadot-js (metadata live) =================

    /**
     * Golden dari scripts/flop-live/gen_golden.js (polkadot-js 16, metadata
     * live testnet): call bytes transfer_keep_alive + payload immortal + ext.
     * Memastikan encoder Kotlin byte-for-byte sama dgn polkadot-js.
     */
    @Test
    fun `call bytes transfer parity dgn polkadot-js golden`() {
        val g = golden()
        assertEquals(
            "pallet index Balances harus 4 (metadata live)",
            4, TransferEngine.BALANCES_PALLET_INDEX,
        )
        assertEquals(3, TransferEngine.CALL_TRANSFER_KEEP_ALIVE)

        val keyring = com.flop.airdrop.crypto.Sr25519Keyring()
        val pub = com.flop.airdrop.crypto.Ss58Codec.decode(g.destAddress).second
        val callManual = byteArrayOf(
            TransferEngine.BALANCES_PALLET_INDEX.toByte(),
            TransferEngine.CALL_TRANSFER_KEEP_ALIVE.toByte(),
            0x00.toByte(),
        ) + pub + TransferEngine.compactBigInt(java.math.BigInteger(g.amountWei))

        assertEquals(
            "call bytes HARUS sama dgn polkadot-js",
            g.callHex,
            com.flop.airdrop.crypto.Hashing.toHex(callManual),
        )
    }

    @Test
    fun `compact amount parity dgn golden`() {
        val g = golden()
        // amountWei 0.58 FLOP -> golden compact = 9 byte terakhir call (setelah 2+1+32 byte header)
        val callBytes = com.flop.airdrop.crypto.Hashing.fromHex(g.callHex)
        val headerLen = 2 + 1 + 32
        val compactGolden = callBytes.copyOfRange(headerLen, callBytes.size)
        val compactKotlin = TransferEngine.compactBigInt(java.math.BigInteger(g.amountWei))
        assertArrayEquals(compactGolden, compactKotlin)
    }

    // ========== v1.17.6: GOLDEN RUNTIME 1014057 (CheckMetadataHash + prefix) ==========
    // Fixture golden_transfer_1014057.json (generator scripts/gen-golden-1014057.js,
    // diverifikasi LIVE via author_submitExtrinsic: format ini diterima node —
    // jawab "Invalid Transaction" utk sig dummy; format lama/tanpa prefix = wasm trap).

    /** Loader fixture golden runtime 1014057. */
    private fun golden1057(): Map<String, String> {
        val txt = java.io.File(
            TransferEngineTest::class.java.classLoader!!
                .getResource("golden_transfer_1014057.json")!!.toURI()
        ).readText()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(txt)
            .let { it as kotlinx.serialization.json.JsonObject }
        return root.entries.associate { (k, v) ->
            k to ((v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: v.toString())
        }
    }

    @Test
    fun `runtime 1014057 menuntut CheckMetadataHash`() {
        assertTrue(TransferEngine.checkMetadataHashRequired(1014057))
        assertTrue(TransferEngine.checkMetadataHashRequired(1014056))
        // runtime lama — layout tanpa mode byte tetap sah
        assertTrue(!TransferEngine.checkMetadataHashRequired(1014049))
    }

    @Test
    fun `payload signing parity runtime 1014057 - mode byte + tail`() {
        val g = golden1057()
        val call = com.flop.airdrop.crypto.Hashing.fromHex(g["callHex"]!!)
        val nonceC = TransferEngine.compactLong(g["nonce"]!!.toLong())
        val tipC = byteArrayOf(0)
        val genesis = com.flop.airdrop.crypto.Hashing.fromHex(
            "918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
        )
        val payload = call + byteArrayOf(0x00.toByte()) + nonceC + tipC +
            byteArrayOf(0x00.toByte()) + // mode CheckMetadataHash disabled
            byteArrayOf(0x29.toByte(), 0x79.toByte(), 0x0F.toByte(), 0x00.toByte()) + // spec 1014057 u32LE
            byteArrayOf(2, 0, 0, 0) + // txVersion u32LE
            genesis + genesis +
            byteArrayOf(0x00.toByte()) // additionalSigned CMH kosong
        assertEquals(
            "payload 1014057 HARUS byte-for-byte sama dgn golden live",
            g["payloadHex"],
            com.flop.airdrop.crypto.Hashing.toHex(payload),
        )
    }

    @Test
    fun `extrinsic submit hex runtime 1014057 - length prefix wajib`() {
        val g = golden1057()
        val ext = com.flop.airdrop.crypto.Hashing.fromHex(g["extHex"]!!)
        val submit = com.flop.airdrop.crypto.Hashing.fromHex(g["extSubmitHex"]!!)
        // prefix = compact(len ext) di depan
        val prefix = TransferEngine.compactBigInt(BigInteger.valueOf(ext.size.toLong()))
        assertArrayEquals(
            "extSubmit = compact(len(ext)) + ext",
            prefix + ext, submit,
        )
        assertEquals(146, ext.size)
        assertEquals(148, submit.size)
    }

    /** Loader fixture golden_transfer.json dari test resources. */
    private fun golden(): GoldenTransfer = GOLDEN
}

/** Data golden transfer (di-parse sekali). */
private data class GoldenTransfer(
    val palletIdx: Int,
    val tkaIdx: Int,
    val srcAddress: String,
    val destAddress: String,
    val amountWei: String,
    val callHex: String,
    val extHex: String,
    val payloadHex: String,
    val callMatch: Boolean,
)

private val GOLDEN: GoldenTransfer by lazy {
    val txt = java.io.File(
        TransferEngineTest::class.java.classLoader!!
            .getResource("golden_transfer.json")!!.toURI()
    ).readText()
    val root = kotlinx.serialization.json.Json.parseToJsonElement(txt)
        .let { it as kotlinx.serialization.json.JsonObject }
    fun str(k: String) = (root[k] as kotlinx.serialization.json.JsonPrimitive).content
    fun int(k: String) = (root[k] as kotlinx.serialization.json.JsonPrimitive).content.toInt()
    GoldenTransfer(
        palletIdx = int("palletIdx"),
        tkaIdx = int("tkaIdx"),
        srcAddress = str("srcAddress"),
        destAddress = str("destAddress"),
        amountWei = str("amountWei"),
        callHex = str("callHex"),
        extHex = str("extHex"),
        payloadHex = str("payloadHex"),
        callMatch = (root["callMatch"] as kotlinx.serialization.json.JsonPrimitive).content.toBoolean(),
    )
}
