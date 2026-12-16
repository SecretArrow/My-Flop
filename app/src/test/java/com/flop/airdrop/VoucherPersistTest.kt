package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.BalanceEntry
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.VoucherWalletEntry
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import com.flop.airdrop.network.RpcResult
import com.flop.airdrop.ui.formatFlopShort
import io.mockk.coEvery
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * v1.17 test: cek saldo/voucher LANGSUNG + persist yang BENAR.
 *
 *  (a) checkAllVouchers → saveVouchers dipanggil dengan entry ter-merge
 *      (voucherFlop benar dari summary.agentVouchers ?: freeFlop, field lama
 *      wallet sama preserved via .copy, wallet lain tidak tersentuh).
 *  (b) checkAllBalances → saveBalances MERGE: entry wallet tak terpilih
 *      (AccountMode subset) tetap ada di file (tidak ditimpa penuh).
 *  (c) TransferEngine.liveBalanceFlopOrNull → null saat rpc error/decode
 *      null/parse null, nilai benar saat ok.
 *  (d) formatFlopShort murni — tabel batas presisi.
 *
 * FaucetEngine JVM-mockable: ctor (app, settings, store, walletManager,
 * network, faucetClient, scope) dengan mockk<Context>(relaxed=true).
 * JsonStore butuh Context Android → mock `dir` ke TemporaryFolder +
 * load/save generik diarahkan ke IO file nyata (pola SpendJournalTest).
 */
class VoucherPersistTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val addr1 = "5DfhGyQdFobKM8NsWvEeAKk5EQQgYe9AydgJ7rMB6E1EqRzV"
    private val addr2 = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"

    private fun wallet(id: Int, address: String) =
        Wallet(id = id, address = address, createdAt = "2026-12-11T00:00:00Z")

    /** JsonStore mock: dir → folder temp, load/save generik = IO file nyata. */
    private fun newStore(dir: File): JsonStore = mockk<JsonStore>().also { st ->
        every { st.dir } returns dir
        io.mockk.every { st.load<Map<String, BalanceEntry>>(any(), any(), any()) } answers {
            val f = firstArg<File>()
            if (!f.exists()) thirdArg()
            else JsonStoreFileIo.read(f, secondArg<KSerializer<Map<String, BalanceEntry>>>(), thirdArg())
        }
        io.mockk.every { st.save<Map<String, BalanceEntry>>(any(), any(), any()) } answers {
            JsonStoreFileIo.write(firstArg(), secondArg<KSerializer<Map<String, BalanceEntry>>>(), thirdArg())
        }
        io.mockk.every { st.load<Map<String, VoucherWalletEntry>>(any(), any(), any()) } answers {
            val f = firstArg<File>()
            if (!f.exists()) thirdArg()
            else JsonStoreFileIo.read(f, secondArg<KSerializer<Map<String, VoucherWalletEntry>>>(), thirdArg())
        }
        io.mockk.every { st.save<Map<String, VoucherWalletEntry>>(any(), any(), any()) } answers {
            JsonStoreFileIo.write(firstArg(), secondArg<KSerializer<Map<String, VoucherWalletEntry>>>(), thirdArg())
        }
        io.mockk.every { st.load<List<Wallet>>(any(), any(), any()) } answers {
            val f = firstArg<File>()
            if (!f.exists()) thirdArg()
            else JsonStoreFileIo.read(f, secondArg<KSerializer<List<Wallet>>>(), thirdArg())
        }
        io.mockk.every { st.save<List<Wallet>>(any(), any(), any()) } answers {
            JsonStoreFileIo.write(firstArg(), secondArg<KSerializer<List<Wallet>>>(), thirdArg())
        }
        // Wrapper konkret yang dipakai test & jalur produksi (AccountMode.select
        // memanggil loadWallets; FaucetEngine persist memanggil load/saveBalances
        // & saveVouchers/loadVouchers) — delegasikan ke IO file nyata langsung
        // (wallets/balances/vouchers .json di folder temp dir).
        every { st.loadWallets() } answers {
            @Suppress("UNCHECKED_CAST")
            JsonStoreFileIo.read(
                File(dir, "wallets.json"),
                kotlinx.serialization.builtins.ListSerializer(Wallet.serializer()),
                emptyList<Wallet>(),
            ).map { com.flop.airdrop.data.WalletCrypto.fromStorage(it) }.toMutableList()
        }
        every { st.saveWallets(any(), any()) } answers {
            JsonStoreFileIo.write(
                File(dir, "wallets.json"),
                kotlinx.serialization.builtins.ListSerializer(Wallet.serializer()),
                firstArg<List<Wallet>>().map { com.flop.airdrop.data.WalletCrypto.toStorage(it.copy()) },
            )
        }
        every { st.loadBalances() } answers {
            JsonStoreFileIo.read(
                File(dir, "balances.json"),
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.builtins.String.serializer(), BalanceEntry.serializer()),
                emptyMap(),
            )
        }
        every { st.saveBalances(any()) } answers {
            JsonStoreFileIo.write(
                File(dir, "balances.json"),
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.builtins.String.serializer(), BalanceEntry.serializer()),
                firstArg(),
            )
        }
        every { st.loadVouchers() } answers {
            JsonStoreFileIo.read(
                File(dir, "vouchers.json"),
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.builtins.String.serializer(), VoucherWalletEntry.serializer()),
                emptyMap(),
            )
        }
        every { st.saveVouchers(any()) } answers {
            JsonStoreFileIo.write(
                File(dir, "vouchers.json"),
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.builtins.String.serializer(), VoucherWalletEntry.serializer()),
                firstArg(),
            )
        }
    }

    private fun settingsMock(mode: String = "automatic"): AppSettings {
        val m = mockk<AppSettings>()
        coEvery { m.snapshot() } returns AppSettings.Snapshot(
            accountMode = mode,
            activeWalletAddress = addr1,
            balanceBatchSize = 1,
            balanceConcurrency = 1,
            balanceRetryAttempts = 0,
            voucherConcurrency = 1,
            voucherRetryAttempts = 1,
            voucherMinIntervalSec = 0.0,
        )
        return m
    }

    private fun faucetEngine(
        store: JsonStore,
        settings: AppSettings,
        network: FlopNetwork,
    ) = FaucetEngine(
        app = mockk(relaxed = true),
        settings = settings,
        store = store,
        walletManager = mockk(relaxed = true),
        network = network,
        faucetClient = mockk(relaxed = true),
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
    )

    // ================= (a) checkAllVouchers persist merge =================

    @Test
    fun `checkAllVouchers persist merge - entry baru benar + field lama preserved`() = runTest {
        val dir = tmp.newFolder()
        val store = newStore(dir)
        store.saveWallets(listOf(wallet(1, addr1), wallet(2, addr2)))
        // cache lama: addr2 sudah pernah dicek (ada id/streams/head), addr1 tidak.
        store.saveVouchers(
            mapOf(
                addr2 to VoucherWalletEntry(id = 7, voucherFlop = 1.25, checkedAt = "old", lastGoodAt = "old", streams = 3, head = "h7"),
            )
        )
        val net = mockk<FlopNetwork>()
        // server mengembalikan agentVouchers utk addr1; hanya freeFlop utk addr2.
        coEvery { net.fetchVoucherSummary(addr1, any()) } returns HttpResult(
            200, """{"summary":{"agentVouchers":"2.5","vouchers":[{},{}],"head":"0xabc"}}""",
        )
        coEvery { net.fetchVoucherSummary(addr2, any()) } returns HttpResult(
            200, """{"summary":{"freeFlop":"1.75"}}""",
        )
        val engine = faucetEngine(store, settingsMock(), net)

        val out = engine.checkAllVouchers { _, _ -> }

        assertEquals(2.5, out[addr1]!!, 1e-9)
        assertEquals(1.75, out[addr2]!!, 1e-9)
        // saveVouchers dipanggil engine dengan map ter-merge (verifikasi mock).
        verify(atLeast = 1) { store.saveVouchers(any()) }
        // file harus berisi KEDUA entry: baru addr1 + lama addr2 ter-update.
        val persisted = store.loadVouchers()
        assertEquals(2, persisted.size)
        val e1 = persisted[addr1]
        assertNotNull(e1)
        assertEquals(2.5, e1!!.voucherFlop!!, 1e-9)
        assertNotNull(e1.checkedAt)
        assertNotNull(e1.lastGoodAt)
        val e2 = persisted[addr2]
        assertNotNull(e2)
        assertEquals(7, e2!!.id)                    // id lama preserved
        assertEquals(1.75, e2.voucherFlop!!, 1e-9)  // nilai baru
        assertEquals(3, e2.streams)                  // field lama preserved
        assertEquals("h7", e2.head)
    }

    @Test
    fun `checkAllVouchers gagal semua retry - cache lama tidak dihapus`() = runTest {
        val dir = tmp.newFolder()
        val store = newStore(dir)
        store.saveWallets(listOf(wallet(1, addr1)))
        store.saveVouchers(mapOf(addr1 to VoucherWalletEntry(id = 3, voucherFlop = 0.9)))
        val net = mockk<FlopNetwork>()
        coEvery { net.fetchVoucherSummary(any(), any()) } returns HttpResult(500, "")
        val engine = faucetEngine(store, settingsMock(), net)

        val out = engine.checkAllVouchers { _, _ -> }

        assertTrue(out.isEmpty())
        // entry lama tetap ada — error tidak menghapus data sukses sebelumnya.
        assertEquals(0.9, store.loadVouchers()[addr1]?.voucherFlop!!, 1e-9)
    }

    // ================= (b) checkAllBalances merge =================

    @Test
    fun `checkAllBalances merge - wallet tak terpilih tetap ada di balances.json`() = runTest {
        val dir = tmp.newFolder()
        val store = newStore(dir)
        store.saveWallets(listOf(wallet(1, addr1), wallet(2, addr2)))
        // cache lama: addr2 (TIDAK terpilih mode manual) punya saldo.
        store.saveBalances(mapOf(addr2 to BalanceEntry(addr2, "0xold", "3.5")))
        val net = mockk<FlopNetwork>()
        coEvery { net.freeBalance(addr1, any()) } returns RpcResult("0xdead", null)
        every { net.decodeFreeBalance("0xdead") } returns "1000000000000000000"
        every { net.formatUnits("1000000000000000000", any()) } returns "1"
        val engine = faucetEngine(store, settingsMock(mode = "manual"), net)

        val out = engine.checkAllBalances { _, _ -> }

        assertEquals("1", out[addr1]?.flop)
        // saveBalances dipanggil dengan map ter-merge (verifikasi mock).
        verify(atLeast = 1) { store.saveBalances(any()) }
        // MERGE: entry addr2 tak terpilih harus TETAP di file setelah save.
        val persisted = store.loadBalances()
        assertEquals(2, persisted.size)
        assertEquals("3.5", persisted[addr2]?.flop)
        assertEquals("1", persisted[addr1]?.flop)
    }

    // ================= (c) TransferEngine.liveBalanceFlopOrNull =================

    private fun transferSettings(): AppSettings {
        val s = mockk<AppSettings>()
        coEvery { s.snapshot() } returns AppSettings.Snapshot(accountMode = "manual")
        return s
    }

    @Test
    fun `liveBalanceFlopOrNull null saat rpc error - liveBalanceFlop 0`() = runTest {
        val net = mockk<FlopNetwork>()
        coEvery { net.freeBalance(any(), any()) } returns RpcResult(null, "node down")
        val engine = TransferEngine(transferSettings(), mockk(relaxed = true), net)

        assertNull(engine.liveBalanceFlopOrNull(addr1))
        assertEquals(0.0, engine.liveBalanceFlop(addr1), 1e-12)
    }

    @Test
    fun `liveBalanceFlopOrNull null saat decode null`() = runTest {
        val net = mockk<FlopNetwork>()
        coEvery { net.freeBalance(any(), any()) } returns RpcResult("0xshort", null)
        every { net.decodeFreeBalance(any()) } returns null
        val engine = TransferEngine(transferSettings(), mockk(relaxed = true), net)

        assertNull(engine.liveBalanceFlopOrNull(addr1))
    }

    @Test
    fun `liveBalanceFlopOrNull nilai benar saat ok`() = runTest {
        val net = mockk<FlopNetwork>()
        coEvery { net.freeBalance(any(), any()) } returns RpcResult("0xdead", null)
        every { net.decodeFreeBalance(any()) } returns "123"
        every { net.formatUnits("123", any()) } returns "10.5"
        val engine = TransferEngine(transferSettings(), mockk(relaxed = true), net)

        assertEquals(10.5, engine.liveBalanceFlopOrNull(addr1)!!, 1e-12)
    }

    @Test
    fun `liveBalanceFlopOrNull null saat parse flop null`() = runTest {
        val net = mockk<FlopNetwork>()
        coEvery { net.freeBalance(any(), any()) } returns RpcResult("0xdead", null)
        every { net.decodeFreeBalance(any()) } returns "123"
        every { net.formatUnits("123", any()) } returns "bukan-angka"
        val engine = TransferEngine(transferSettings(), mockk(relaxed = true), net)

        assertNull(engine.liveBalanceFlopOrNull(addr1))
    }

    // ================= (d) formatFlopShort murni =================

    @Test
    fun `formatFlopShort tabel batas presisi`() {
        assertEquals("1234.50", formatFlopShort(1234.5))
        assertEquals("999.9999", formatFlopShort(999.9999))
        assertEquals("1.5000", formatFlopShort(1.5))
        assertEquals("0.123456", formatFlopShort(0.123456))
        assertEquals("0.000100", formatFlopShort(0.0001))
        assertEquals("0.00000001", formatFlopShort(0.00000001))
        assertEquals("0.00", formatFlopShort(0.0))
    }
}
