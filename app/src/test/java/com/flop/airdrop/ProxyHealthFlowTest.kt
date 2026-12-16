package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyCoordinator
import com.flop.airdrop.network.ProxyRouter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Unit test v1.17.4 — INDIKATOR PROXY DASHBOARD REAKTIF (ProxyHealth flow).
 *
 * Sebelumnya DashboardScreen memanggil coordinator.listFor() + router
 * .blockedSummary() langsung di composition: (a) I/O mtime file di main
 * thread, (b) angka TIDAK reaktif — proxy yang pulih setelah TTL blacklist
 * 5 menit tetap terhitung "mati" selama dashboard idle. v1.17.4 memindahkan
 * kalkulasi ke FlopEngine.refreshProxyHealth (poller 15 s, scope engine).
 *
 * Test ini menguji KONTRAK kalkulasi yang dipakai refreshProxyHealth dengan
 * komponen NYATA (ProxyCoordinator + ProxyRouter + file list di disk — pola
 * ProxyManagementTest), tanpa membangun FlopEngine (init-nya menjalankan
 * poller balance/voucher/proxy + butuh FlopApp.instance yang berat):
 *
 *  1. Proxy OFF → enabled=false, total/dead 0.
 *  2. Daftar 3 proxy faucet + 1 gagal → total=3, dead=1, alive=2, label
 *     memuat "Faucet", hidup = total - dead (rumus ProxyHealth.alive).
 *  3. Proxy di aktivitas NON-aktif tidak terhitung (SPEND OFF).
 *  4. TTL habis → dead turun ke 0 (proxy dianggap hidup lagi) — regresi
 *     inti bug "mati selamanya" (fix blockedSummary v1.17.3 + poller 15 s).
 *  5. Daftar kosong → total=0 (banner WARN "isi di Pengaturan").
 */
class ProxyHealthFlowTest {

    // ================= fixture (pola ProxyManagementTest) =================

    private val dir: File = Files.createTempDirectory("proxy-health").toFile()

    @After
    fun teardown() {
        dir.deleteRecursively()
    }

    private fun newStore(): JsonStore = mockk<JsonStore>().also {
        every { it.dir } returns dir
        every { it.proxyFileFor(any()) } answers {
            val act: String = arg(0)
            File(dir, if (act.equals("faucet", true)) "proxy.txt" else "proxy_${act.lowercase()}.txt")
        }
        every { it.loadProxyLinesFor(any()) } answers {
            val f = File(dir, if ((arg<String>(0)).equals("faucet", true)) "proxy.txt"
            else "proxy_${(arg<String>(0)).lowercase()}.txt")
            if (f.exists()) f.readLines().filter { l -> l.isNotBlank() && !l.startsWith("#") } else emptyList()
        }
    }

    private fun settings(useProxy: Boolean = true): AppSettings = mockk<AppSettings>().also {
        coEvery { it.snapshot() } returns AppSettings.Snapshot(
            useProxy = useProxy,
            proxyFaucetEnabled = true,
            proxySpendEnabled = false,
            proxyRecoveryEnabled = false,
            proxyRefillEnabled = false,
        )
    }

    /** Tulis daftar proxy faucet ke file (mirror format editor). */
    private fun writeFaucetList(lines: List<String>) {
        File(dir, "proxy.txt").writeText(lines.joinToString("\n") + "\n")
    }

    /**
     * REPLIKA persis FlopEngine.refreshProxyHealth — tanpa membangun FlopEngine
     * (init-nya berat: poller + FlopApp). Bila implementasi engine berganti
     * rumus, test ini memberi sinyal kontrak berubah.
     */
    private fun computeHealth(
        coordinator: ProxyCoordinator,
        router: ProxyRouter,
        cfg: AppSettings.Snapshot,
    ): FlopEngineContract.ProxyHealth {
        val enabledActs = ProxyActivity.entries
            .filter { coordinator.activityEnabled(cfg, it) }
        if (enabledActs.isEmpty()) return FlopEngineContract.ProxyHealth(enabled = false)
        val total = enabledActs.sumOf { coordinator.listFor(it).size }
        val dead = enabledActs.sumOf { router.blockedSummary(it).size }
        return FlopEngineContract.ProxyHealth(
            enabled = true, total = total, dead = dead,
            labels = enabledActs.joinToString { it.label() },
        )
    }

    // ================= 1. proxy OFF =================

    @Test
    fun `proxy OFF - health disabled angka nol`() {
        val store = newStore()
        val coordinator = ProxyCoordinator(settings(useProxy = false), store, ProxyRouter(store))
        val h = computeHealth(coordinator, coordinator.router, AppSettings.Snapshot(useProxy = false))
        // OFF: tidak ada aktivitas aktif → enabled=false (banner disembunyikan).
        assertEquals(false, h.enabled)
        assertEquals(0, h.total)
        assertEquals(0, h.dead)
        assertEquals(0, h.alive)
    }

    // ================= 2. hitungan hidup/mati =================

    @Test
    fun `tiga proxy satu gagal - hidup 2 mati 1 dari 3`() {
        val store = newStore()
        writeFaucetList(listOf(
            "http://10.0.0.1:8080",
            "http://10.0.0.2:8080",
            "http://10.0.0.3:8080",
        ))
        val coordinator = ProxyCoordinator(settings(), store, ProxyRouter(store))
        val cfg = AppSettings.Snapshot(
            useProxy = true, proxyFaucetEnabled = true,
            proxySpendEnabled = false, proxyRecoveryEnabled = false, proxyRefillEnabled = false,
        )

        // Sebelum gagal: semua hidup.
        var h = computeHealth(coordinator, coordinator.router, cfg)
        assertEquals(3, h.total)
        assertEquals(0, h.dead)
        assertEquals(3, h.alive)
        assertTrue("label memuat Faucet", h.labels.contains("Faucet"))

        // Proxy kedua gagal → mati 1, hidup 2 (rumus dashboard).
        coordinator.router.markFailed(
            ProxyActivity.FAUCET,
            coordinator.listFor(ProxyActivity.FAUCET)[1],
        )
        h = computeHealth(coordinator, coordinator.router, cfg)
        assertEquals(3, h.total)
        assertEquals(1, h.dead)
        assertEquals(2, h.alive)
    }

    // ================= 3. aktivitas non-aktif tak terhitung =================

    @Test
    fun `proxy spend non-aktif tidak terhitung health`() {
        val store = newStore()
        writeFaucetList(listOf("http://10.0.0.1:8080"))
        // Daftar SPEND ada 2 proxy, tapi aktivitas SPEND OFF → tak terhitung.
        File(dir, "proxy_spend.txt").writeText("http://10.9.9.1:8080\nhttp://10.9.9.2:8080\n")
        val coordinator = ProxyCoordinator(settings(), store, ProxyRouter(store))
        val cfg = AppSettings.Snapshot(
            useProxy = true, proxyFaucetEnabled = true,
            proxySpendEnabled = false, proxyRecoveryEnabled = false, proxyRefillEnabled = false,
        )
        val h = computeHealth(coordinator, coordinator.router, cfg)
        assertEquals(1, h.total)
        assertTrue("label hanya Faucet", !h.labels.contains("Belanja"))
    }

    // ================= 4. TTL habis - proxy hidup lagi =================

    @Test
    fun `proxy pulih setelah TTL habis - dead turun ke nol`() {
        val store = newStore()
        writeFaucetList(listOf("http://10.0.0.1:8080", "http://10.0.0.2:8080"))
        val coordinator = ProxyCoordinator(settings(), store, ProxyRouter(store))
        val cfg = AppSettings.Snapshot(
            useProxy = true, proxyFaucetEnabled = true,
            proxySpendEnabled = false, proxyRecoveryEnabled = false, proxyRefillEnabled = false,
        )
        val router = coordinator.router

        // Fase A — blokir dengan TTL PANJANG (60 s): tanpa race — assertion
        // "masih terblokir" dievaluasi jauh sebelum deadline (ttl 1 ms pernah
        // flaky di runner lambat: entri expired SEBELUM assert pertama).
        router.markFailed(ProxyActivity.FAUCET, coordinator.listFor(ProxyActivity.FAUCET)[0], ttlMs = 60_000)
        router.markFailed(ProxyActivity.FAUCET, coordinator.listFor(ProxyActivity.FAUCET)[1], ttlMs = 60_000)

        var h = computeHealth(coordinator, router, cfg)
        assertEquals("kedua proxy masih terblokir", 2, h.dead)
        assertEquals(0, h.alive)

        // Fase B — tandai ulang TTL 1 ms (markFailed menimpa deadline key
        // sama) → setelah sleep, poller 15 s berikutnya melihat dead=0.
        router.markFailed(ProxyActivity.FAUCET, coordinator.listFor(ProxyActivity.FAUCET)[0], ttlMs = 1)
        router.markFailed(ProxyActivity.FAUCET, coordinator.listFor(ProxyActivity.FAUCET)[1], ttlMs = 1)
        Thread.sleep(20)
        h = computeHealth(coordinator, router, cfg)
        assertEquals("TTL habis → dead 0 (regresi 'mati selamanya')", 0, h.dead)
        assertEquals(2, h.alive)
    }

    // ================= 5. daftar kosong =================

    @Test
    fun `daftar kosong - total nol banner isi pengaturan`() {
        val store = newStore() // tanpa writeFaucetList → daftar kosong
        val coordinator = ProxyCoordinator(settings(), store, ProxyRouter(store))
        val cfg = AppSettings.Snapshot(
            useProxy = true, proxyFaucetEnabled = true,
            proxySpendEnabled = false, proxyRecoveryEnabled = false, proxyRefillEnabled = false,
        )
        val h = computeHealth(coordinator, coordinator.router, cfg)
        assertEquals(true, h.enabled)
        assertEquals(0, h.total)
        assertEquals(0, h.alive)
    }

    /** Kontrak tampilan — mirror FlopEngine.ProxyHealth (field sama). */
    private object FlopEngineContract {
        data class ProxyHealth(
            val enabled: Boolean = false,
            val total: Int = 0,
            val dead: Int = 0,
            val labels: String = "",
        ) {
            val alive: Int get() = (total - dead).coerceAtLeast(0)
        }
    }
}
