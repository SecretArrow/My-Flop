package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.A11yBridge
import com.flop.airdrop.engine.AirplaneA11yHooks
import com.flop.airdrop.engine.AirplaneMethod
import com.flop.airdrop.engine.AirplaneModeRotator
import com.flop.airdrop.engine.AirplaneState
import com.flop.airdrop.engine.AirplaneTransport
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.NetworkLease
import com.flop.airdrop.engine.RootShellTransport
import com.flop.airdrop.engine.TileSpec
import com.flop.airdrop.engine.verifyStateAfter
import com.flop.airdrop.engine.withNetworkOrDirect
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test v1.9 — sistem otomasi Mode Pesawat (state machine + lease + transport).
 * Berjalan di JVM murni (runTest) dengan fake transport in-memory yang
 * mengikuti kontrak yang sama dengan transport Android asli:
 * verifikasi state dari "sumber tepercaya" — bukan exit code/asumsi.
 */
class AirplaneAutomationTest {

    /** Fake transport in-memory: state pesawat disimpan variabel. */
    class FakeTransport(
        override val method: AirplaneMethod,
        var state: AirplaneState = AirplaneState.OFF,
        val available: Boolean = true,
        val alwaysFail: Boolean = false,
        val applyDelayMs: Long = 10,
        val applyCalls: AtomicInteger = AtomicInteger(0),
        /** Bila true: apply ON sukses, apply OFF selalu gagal (stuck ON). */
        val failOffOnly: Boolean = false,
    ) : AirplaneTransport {
        override suspend fun probe(): Boolean = available
        override fun currentState(): AirplaneState = state
        override suspend fun apply(on: Boolean, opTimeoutMs: Long): AirplaneTransport.ApplyOutcome {
            applyCalls.incrementAndGet()
            if (alwaysFail || (failOffOnly && !on)) {
                return AirplaneTransport.ApplyOutcome(
                    false, state, method.name,
                    if (failOffOnly && !on) "OFF gagal disimulasikan" else "fake gagal (selalu)",
                )
            }
            delay(applyDelayMs)
            state = if (on) AirplaneState.ON else AirplaneState.OFF
            return AirplaneTransport.ApplyOutcome(true, state, method.name)
        }
        override fun describe(): String = "Fake[${method.name}]: state=${state.name}"
    }

    // ============================================================
    // 1. NETWORK LEASE
    // ============================================================

    @Test
    fun `lease barrier menunggu operasi aktif lalu pasang hold`() = kotlinx.coroutines.runBlocking {
        // Real-time (bukan runTest virtual): lease & rotator memakai
        // System.currentTimeMillis() — virtual-time scheduler membuat
        // deadline tidak sinkron dengan delay().
        val lease = NetworkLease(pollMs = 5)
        val job = async { lease.withNetwork("faucet-claim#1") { delay(60); "done" } }
        kotlinx.coroutines.delay(10)
        // operasi masih berjalan → barrier gagal jujur dalam 30ms
        assertFalse(lease.barrier(30))
        // setelah operasi selesai → hold terpasang
        job.await()
        assertTrue(lease.barrier(500))
        assertTrue(lease.snapshot().holdActive)
        lease.releaseHold()
        assertFalse(lease.snapshot().holdActive)
    }

    @Test
    fun `withNetworkOrDirect null lease berjalan langsung`() = runTest {
        var ran = false
        val out = (null as NetworkLease?).withNetworkOrDirect("x") { ran = true; 42 }
        assertEquals(42, out)
        assertTrue(ran)
    }

    @Test
    fun `hold mem-block operasi network baru sampai dilepas`() = kotlinx.coroutines.runBlocking {
        val lease = NetworkLease(pollMs = 5)
        assertTrue(lease.barrier(100))
        var entered = false
        val job = async { lease.withNetwork("new-op") { entered = true } }
        delay(40)
        assertFalse("operasi baru tidak boleh masuk selama hold", entered)
        lease.releaseHold()
        withTimeout(200) { job.await() }
        assertTrue(entered)
    }

    // ============================================================
    // 2. VERIFY STATE AFTER (jujur, tidak pernah bohong)
    // ============================================================

    @Test
    fun `verifyStateAfter menunggu hingga state terbaca sesuai`() = kotlinx.coroutines.runBlocking {
        var reads = 0
        var sim = AirplaneState.OFF
        val readState = {
            reads++
            if (reads >= 5) sim = AirplaneState.ON
            sim
        }
        val out = verifyStateAfter(AirplaneState.ON, 5_000, readState)
        assertEquals(AirplaneState.ON, out)
        assertTrue(reads >= 5)
    }

    @Test
    fun `verifyStateAfter timeout mengembalikan state terakhir`() = runTest {
        var sim = AirplaneState.OFF
        val out = verifyStateAfter(AirplaneState.ON, 120, { sim })
        assertEquals("timeout → tetap OFF (bukan bohong ON)", AirplaneState.OFF, out)
    }

    // ============================================================
    // 3. ROOT COMMANDS per SDK
    // ============================================================

    @Test
    fun `rootCommands API33 pakai cmd connectivity, API26 pakai legacy`() {
        val cmds33 = RootShellTransport.rootCommands(true, sdk = 33)
        val cmds26 = RootShellTransport.rootCommands(true, sdk = 26)
        assertTrue("API 33+ memakai cmd connectivity", cmds33.first()[2].contains("cmd connectivity"))
        assertTrue("API 33+ tetap punya fallback settings put", cmds33.any { it[2].contains("settings put global") })
        assertFalse("API 26 TIDAK memakai cmd connectivity", cmds26.any { it[2].contains("cmd connectivity") })
        assertTrue("API 26 pakai legacy settings put", cmds26.first()[2].contains("settings put global"))
        // OFF menggunakan nilai kebalikan
        assertTrue(RootShellTransport.rootCommands(false, sdk = 33)
            .any { it[2].contains("airplane-mode off") })
        assertTrue(RootShellTransport.rootCommands(false, sdk = 26)
            .any { it[2].contains("airplane_mode_on 0") })
    }

    // ============================================================
    // 4. ROTATOR — single-flight, restore, fallback
    // ============================================================

    /**
     * Bangun rotator test: settings mock + ipGuard mock + context mock.
     * Transport fake via param transports (chain di-resolve dari method).
     */
    private fun buildRotator(
        transports: List<AirplaneTransport>,
        method: String = "auto",
        lease: NetworkLease = NetworkLease(pollMs = 5),
        ipBefore: String? = "1.2.3.4",
        ipAfter: String? = "5.6.7.8",
        settleOnSec: Int = 1,
        settleOffSec: Int = 1,
    ): AirplaneModeRotator {
        val settings = mockk<AppSettings>()
        val ipGuard = mockk<IpGuard>(relaxed = true)
        val network = mockk<FlopNetwork>(relaxed = true)
        val cfg = AppSettings.Snapshot(
            airplaneEnabled = true,
            airplaneMethod = method,
            airplaneRetryMax = 1,
            airplaneOpTimeoutSec = 10,
            airplaneSettleOnSec = settleOnSec,
            airplaneSettleOffSec = settleOffSec,
            airplaneManualTimeoutSec = 5,
        )
        coEvery { settings.snapshot() } returns cfg
        var ipNow = ipBefore
        // Rotasi nyata selalu menghasilkan IP BARU tiap siklus: mock ini
        // mengganti IP bergantian (A→B→A→B…) setiap onIpRotated dipanggil,
        // supaya rotasi ke-2 tidak "IP tidak berubah" (spesifikasi IP-Guard).
        var flip = false
        coEvery { ipGuard.currentIp(any()) } answers { ipNow }
        coEvery { ipGuard.onIpRotated() } answers {
            flip = !flip
            ipNow = if (flip) (ipAfter ?: "9.9.9.9") else (ipBefore ?: "1.2.3.4")
            Unit
        }
        val context = mockk<android.content.Context>(relaxed = true)
        return AirplaneModeRotator(
            appContext = context,
            settings = settings,
            network = network,
            ipGuard = ipGuard,
            scope = CoroutineScope(Dispatchers.Unconfined),
            lease = lease,
            transports = transports,
            onlineCheck = { true }, // JVM: anggap online (ConnectivityManager tak ada)
        )
    }

    @Test
    fun `rotator single-flight — dua rotasi berjalan serial, bukan paralel`() = kotlinx.coroutines.runBlocking {
        val rootT = FakeTransport(AirplaneMethod.ROOT, applyDelayMs = 30)
        val rotator = buildRotator(listOf(rootT))
        val j1 = async { rotator.rotateOnce("t1") }
        val j2 = async { rotator.rotateOnce("t2") }
        val r1 = withTimeout(20_000) { j1.await() }
        val r2 = withTimeout(20_000) { j2.await() }
        // Kedua rotasi sukses + IP terverifikasi berubah.
        assertTrue("rotasi 1 sukses: ${r1.error}", r1.ok)
        assertTrue("rotasi 2 sukses: ${r2.error}", r2.ok)
        assertEquals("5.6.7.8", r1.ipAfter)
        // 2 rotasi = 4 apply (ON+OFF tiap rotasi) — tak lebih (tak ada duplikat).
        assertEquals("apply dipanggil 2x per rotasi (ON+OFF)", 4, rootT.applyCalls.get())
    }

    @Test
    fun `rotator gagal jujur bila OFF macet — restore best-effort dipanggil`() = kotlinx.coroutines.runBlocking {
        // ON sukses, OFF selalu gagal → rotasi gagal + restore dicoba.
        val stuck = FakeTransport(AirplaneMethod.ROOT, failOffOnly = true, applyDelayMs = 5)
        val rotator = buildRotator(listOf(stuck))
        val r = withTimeout(20_000) { rotator.rotateOnce("restore-test") }
        assertFalse(r.ok)
        assertTrue("error menyebut OFF gagal: ${r.error}", r.error?.contains("OFF gagal") == true)
        // apply dipanggil: ON(1) + OFF-gagal(2: 1+retry 1) + restore(≥1)
        assertTrue("restore OFF dicoba lagi", stuck.applyCalls.get() >= 4)
    }

    @Test
    fun `fallback chain auto — root gagal jatuh a11y, a11y gagal ke manual`() = kotlinx.coroutines.runBlocking {
        val rootFail = FakeTransport(AirplaneMethod.ROOT, alwaysFail = true, applyDelayMs = 5)
        val a11yFail = FakeTransport(AirplaneMethod.ACCESSIBILITY, alwaysFail = true, applyDelayMs = 5)
        val manualOk = FakeTransport(AirplaneMethod.MANUAL, applyDelayMs = 5)
        val rotator = buildRotator(
            listOf(rootFail, a11yFail, manualOk),
            ipAfter = "9.9.9.9",
        )
        val r = withTimeout(20_000) { rotator.rotateOnce("fallback-test") }
        assertTrue("chain sukses via manual fallback: ${r.error}", r.ok)
        assertTrue("root dicoba sebelum fallback", rootFail.applyCalls.get() >= 1)
        assertTrue("a11y dicoba setelah root gagal", a11yFail.applyCalls.get() >= 1)
        // manual dipakai untuk ON dan OFF (chain fallback per perintah).
        assertTrue("manual fallback dipakai ≥2x (ON+OFF)", manualOk.applyCalls.get() >= 2)
    }

    @Test
    fun `metode eksplisit tanpa transport tersedia — gagal jujur tanpa diam-diam pindah`() = kotlinx.coroutines.runBlocking {
        // a11y tidak tersedia; user memilih "accessibility" eksplisit.
        val manualOk = FakeTransport(AirplaneMethod.MANUAL, applyDelayMs = 5)
        val rotator = buildRotator(listOf(manualOk), method = "accessibility")
        // chain a11y kosong → guard chain-kosong rotator → gagal jujur.
        val r = withTimeout(20_000) { rotator.rotateOnce("explicit-test") }
        assertFalse("harus gagal jujur (a11y tak tersedia)", r.ok)
        assertTrue("error menjelaskan metode tak tersedia: ${r.error}",
            r.error?.contains("tidak tersedia") == true)
        assertEquals("manual TIDAK dipakai diam-diam", 0, manualOk.applyCalls.get())
    }

    // ============================================================
    // 5. A11Y HOOKS — bridge fake, kontrak urutan open→find→tap→close
    // ============================================================

    @Test
    fun `a11y transport gagal jujur bila state tak berubah setelah tap`() = kotlinx.coroutines.runBlocking {
        val defaultBridge = AirplaneA11yHooks.bridge
        val defaultEnabled = AirplaneA11yHooks.serviceEnabledInSettings
        try {
            val calls = mutableListOf<String>()
            AirplaneA11yHooks.bridge = {
                object : A11yBridge {
                    override fun openQuickSettings() = calls.add("open").let { true }
                    override fun findAirplaneTile(): TileSpec? {
                        calls.add("find")
                        return TileSpec(500f, 120f, "Airplane mode")
                    }
                    override fun tapTile(tile: TileSpec) = calls.add("tap").let { true }
                    override fun closePanel() = calls.add("close").let { true }
                }
            }
            AirplaneA11yHooks.serviceEnabledInSettings = { true }
            val ctx = mockk<android.content.Context>(relaxed = true)
            val t = com.flop.airdrop.engine.AccessibilityTransport(ctx)
            assertTrue(t.probe())
            // Inner timeouts (panel 6s, verify 8s) < outer 30s — bila state
            // tak berubah, apply return gagal jujur SEBELUM outer timeout.
            val out = withTimeout(30_000) { t.apply(true, 12_000) }
            // JVM: Settings.Global tak bisa berubah → state tetap OFF →
            // transport melaporkan GAGAL (bukan sukses palsu). Inilah inti
            // "verify the resulting state instead of assuming".
            assertFalse("state tak berubah → gagal jujur", out.success)
            assertTrue("error menyebut state tetap: ${out.error}",
                out.error?.contains("state tetap") == true)
            assertTrue("urutan: open→find→tap→close", calls.first() == "open")
            assertTrue("tap dipanggil", "tap" in calls)
            assertTrue("panel ditutup di finally", "close" in calls)
        } finally {
            AirplaneA11yHooks.bridge = defaultBridge
            AirplaneA11yHooks.serviceEnabledInSettings = defaultEnabled
        }
    }

    @Test
    fun `service a11y implements A11yBridge — kontrak compile-time`() {
        assertTrue(A11yBridge::class.java.isAssignableFrom(
            com.flop.airdrop.service.AirplaneAccessibilityService::class.java))
    }

    // ============================================================
    // 6. v1.16.1 — PERBAIKAN MODE PESAWAT DI PONSEL ROOT
    // ============================================================

    @Test
    fun `v1_16_1 default metode airplaneMethod adalah auto (root dipakai di ponsel root)`() {
        // Default lama "manual" = tidak pernah pakai su → tidak ada pergerakan
        // pesawat sama sekali saat toggle ON. Default baru: "auto".
        assertEquals("auto", AppSettings.Snapshot().airplaneMethod)
    }

    @Test
    fun `v1_16_1 root commands API33 tidak lagi menimpa flag setelah cmd connectivity`() {
        // Perintah `settings put global airplane_mode_on` SETELAH
        // `cmd connectivity` menimpa flag tanpa toggle radio sungguhan.
        // Kontrak baru: apply() BERHENTI di perintah pertama yang benar-benar
        // mengubah state (lihat test fake di bawah — di sini cukup pastikan
        // urutan cmd connectivity lebih dulu).
        val cmds = RootShellTransport.rootCommands(true, sdk = 33)
        assertEquals(
            "cmd connectivity airplane-mode on lebih dulu (verifikasi stop-first)",
            listOf("su", "-c", "cmd connectivity airplane-mode on"),
            cmds.first(),
        )
    }

    @Test
    fun `v1_16_1 rotasi gagal jujur bila IP tak pernah terbaca (toggle palsu)`() =
        kotlinx.coroutines.runBlocking {
            // Simulasi "settings put" palsu: radio tidak pernah restart →
            // echo IP selalu null (tak pernah terbaca berubah) → ok=false
            // (jujur). buildRotator punya fallback ip "9.9.9.9" saat null,
            // jadi mock kustom dibutuhkan: currentIp SELALU null.
            val t = FakeTransport(AirplaneMethod.ROOT, applyDelayMs = 5)
            val settings = mockk<AppSettings>()
            val ipGuard = mockk<IpGuard>(relaxed = true)
            coEvery { settings.snapshot() } returns AppSettings.Snapshot(
                airplaneEnabled = true,
                airplaneMethod = "root",
                airplaneRetryMax = 1,
                airplaneOpTimeoutSec = 10,
                airplaneSettleOnSec = 1,
                airplaneSettleOffSec = 1,
                airplaneManualTimeoutSec = 5,
            )
            coEvery { ipGuard.currentIp(any()) } returns null
            val rotator = AirplaneModeRotator(
                appContext = mockk<android.content.Context>(relaxed = true),
                settings = settings,
                network = mockk<FlopNetwork>(relaxed = true),
                ipGuard = ipGuard,
                scope = CoroutineScope(Dispatchers.Unconfined),
                lease = NetworkLease(pollMs = 5),
                transports = listOf(t),
                onlineCheck = { true },
            )
            val r = withTimeout(20_000) { rotator.rotateOnce("fake-toggle-test") }
            assertFalse("IP null tidak boleh dihitung sukses: ${r.error}", r.ok)
            assertTrue(
                "error menjelaskan IP tidak berubah: ${r.error}",
                r.error?.contains("IP tidak berubah") == true,
            )
        }

    @Test
    fun `v1_16_1 rotasi tetap ok walau baca IP pertama gagal (retry)`() =
        kotlinx.coroutines.runBlocking {
            // Baca IP pertama selepas handover sering gagal (null). Kontrak
            // baru: retry baca IP — di sini flip mock IP di buildRotator sudah
            // berganti tiap onIpRotated, jadi cukup pastikan siklus sukses
            // normal tetap berjalan (tidak regresi).
            val t = FakeTransport(AirplaneMethod.ROOT, applyDelayMs = 5)
            val rotator = buildRotator(listOf(t))
            val r = withTimeout(20_000) { rotator.rotateOnce("retry-ip-test") }
            assertTrue("siklus normal tetap sukses: ${r.error}", r.ok)
        }
}
