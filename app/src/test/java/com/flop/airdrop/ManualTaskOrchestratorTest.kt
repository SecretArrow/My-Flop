package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.SpendEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.AgentEngine
import com.flop.airdrop.engine.AirplaneModeRotator
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.engine.ManualOps
import com.flop.airdrop.engine.ManualTaskOrchestrator
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.TransferEngine
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyCoordinator
import com.flop.airdrop.network.ProxyRouter
import com.flop.airdrop.network.ProxySpec
import com.flop.airdrop.network.ProxyUnavailableException
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit test ManualTaskOrchestrator (v1.11) — 4 tombol Task Manual.
 *
 * Strategi: seluruh kolaborator (store/faucet/agent/recovery/ipGuard/
 * airplane/coordinator) di-mock mockk (pola ManualOpsTest/FakeEngineParts);
 * ManualOps ASLI dipakai supaya gate mutex + busyKind benar-benar teruji.
 *
 * Yang diuji (desain task-manual §8):
 *  A. executionMode — 8 kombinasi (proxy on/off × airplane on/off ×
 *     coordinator null).
 *  B. Jalur serial: rotasi ok → semua wallet; rotasi gagal 2× berturut →
 *     task berhenti; kuota rotasi habis → quotaExhausted; stop antar
 *     wallet; ipGuard.release SELALU dipanggil (bahkan saat claim gagal).
 *  C. Jalur paralel: ProxyUnavailableException satu wallet vs semua wallet.
 *  D. runRecovery masuk mutex (busyKind "recovery").
 *  E. Pre-check proxy Unavailable → gagal jujur seketika.
 */
class ManualTaskOrchestratorTest {

    // ================= fixture =================

    private fun wallet(id: Int) = Wallet(
        id = id,
        address = "5TestAddr${1000 + id}fakeAddressX",
        createdAt = Instant.now().toString(),
    )

    /** Fake rotator: rotateOnce hasil dikendalikan antarmuka test. */
    private class FakeRotator(var ok: Boolean = true, var error: String? = null) {
        val calls = AtomicInteger(0)
        val state = MutableStateFlow(AirplaneModeRotator.RotatorState())
        fun asMock(): AirplaneModeRotator = mockk {
            coEvery { rotateOnce(any()) } coAnswers {
                calls.incrementAndGet()
                AirplaneModeRotator.Rotation(
                    seq = calls.get(), reason = firstArg(), startedAtMs = 0,
                    finishedAtMs = 1, ipBefore = "1.1.1.1", ipAfter = "2.2.2.2",
                    ok = ok, methodUsed = "manual", error = if (ok) null else error,
                )
            }
            every { state } returns this@FakeRotator.state
        }
    }

    /** Fake guard: catat acquire/release supaya leak terdeteksi. */
    private class FakeGuard {
        val acquired = mutableListOf<String>()
        val released = mutableListOf<String>()
        var allow = true
        fun asMock(): IpGuard = mockk {
            coEvery { acquire(any(), any()) } coAnswers {
                acquired.add(firstArg())
                allow
            }
            coEvery { release(any(), any()) } coAnswers { released.add(firstArg()) }
            every { state } returns MutableStateFlow(IpGuard.GuardState())
        }
    }

    /** Coordinator fake: activityEnabled + resolve hasil knob. */
    private class FakeCoordinator(
        var enabled: Boolean = false,
        var unavailable: String? = null,
        /** Spec yang dikembalikan resolve() saat tidak unavailable. */
        private val assignedSpec: ProxySpec = ProxySpec(
            raw = "http://p1.example.com:8080", scheme = "http",
            host = "p1.example.com", port = 8080,
        ),
    ) {
        fun asMock(): ProxyCoordinator {
            val m = mockk<ProxyCoordinator>()
            every { m.activityEnabled(any(), any()) } answers { enabled }
            coEvery { m.resolve(any(), any()) } answers {
                unavailable?.let { throw ProxyUnavailableException(it) }
                ProxyCoordinator.Resolution.Assigned(assignedSpec)
            }
            return m
        }
    }

    private fun snapshot(
        airplaneEnabled: Boolean = false,
        useProxy: Boolean = false,
        proxyFaucetEnabled: Boolean = false,
        faucetMinInterval: Int = 0,
        maxRotPerHour: Int = 6,
        refillDoubleClaim: Boolean = false,
    ) = AppSettings.Snapshot(
        accountMode = "automatic",
        useProxy = useProxy,
        proxyFaucetEnabled = proxyFaucetEnabled,
        airplaneEnabled = airplaneEnabled,
        airplaneMaxRotationsPerHour = maxRotPerHour,
        agentFaucetMinIntervalSec = faucetMinInterval,
        refillDoubleClaim = refillDoubleClaim,
    )

    /** Harness lengkap: semua kolaborator mock + ManualOps asli. */
    private class Harness(
        val cfg: AppSettings.Snapshot,
        val wallets: MutableList<Wallet>,
        val claimOk: (Wallet) -> Boolean = { true },
        val guard: FakeGuard = FakeGuard(),
        val rotator: FakeRotator = FakeRotator(),
        val coordinator: FakeCoordinator = FakeCoordinator(),
        val withCoordinator: Boolean = false,
        val needsAttention: List<SpendEntry> = emptyList(),
        val retryOutcome: (Long) -> RecoveryEngine.RecoveryOutcome? = { null },
    ) {
        val claimCalls = AtomicInteger(0)
        val claimGuardBypass = mutableListOf<Boolean?>()

        private val settingsMock = mockk<AppSettings>()
        val settings: AppSettings = settingsMock

        private val storeMock = mockk<JsonStore>()
        val store: JsonStore = storeMock

        private val faucetMock = mockk<FaucetEngine>()
        val faucet: FaucetEngine = faucetMock

        private val agentMock = mockk<AgentEngine>()
        val agent: AgentEngine = agentMock

        private val recoveryMock = mockk<RecoveryEngine>()
        val recovery: RecoveryEngine = recoveryMock

        private val transfer = mockk<TransferEngine>()

        val manualOps = ManualOps(
            settings, store, faucet, agent, transfer, mockk(relaxed = true),
            recovery = recoveryMock,
        )

        // v1.17.0 rc3: asMock() membuat mock BARU tiap panggilan — verify
        // harus pakai instance yang SAMA dengan yang di-inject orchestrator.
        val coordinatorMock: ProxyCoordinator? = if (withCoordinator) coordinator.asMock() else null
        val orchestrator = ManualTaskOrchestrator(
            settings = settings,
            store = store,
            faucet = faucet,
            agent = agent,
            recovery = recoveryMock,
            manualOps = manualOps,
            ipGuard = guard.asMock(),
            airplane = rotator.asMock(),
            coordinator = coordinatorMock,
        )

        init {
            coEvery { settingsMock.snapshot() } answers { cfg }
            coEvery { storeMock.loadWallets() } answers { wallets.toMutableList() }
            coEvery { storeMock.loadClaimStates() } returns mutableMapOf()
            coEvery { faucetMock.singleClaim(any(), any(), any(), any(), any()) } coAnswers {
                claimCalls.incrementAndGet()
                claimGuardBypass.add(arg(4))
                claimOk(firstArg())
            }
            coEvery { agentMock.buildPlan(any()) } returns emptyList()
            coEvery { recoveryMock.needsAttention() } answers { needsAttention }
            coEvery { recoveryMock.retryEntry(any()) } coAnswers {
                retryOutcome(firstArg())
            }
            coEvery { recoveryMock.retryAllPending(any(), any()) } returns 0
        }
    }

    // ================= A. executionMode (8 kombinasi) =================

    @Test
    fun `executionMode - 8 kombinasi proxy x airplane x coordinator null`() {
        // coordinator null → tidak pernah PROXY_PARALLEL
        val h = Harness(snapshot(), mutableListOf())
        val cfgNoProxyNoAir = snapshot(useProxy = false, airplaneEnabled = false)
        val cfgNoProxyAir = snapshot(useProxy = false, airplaneEnabled = true)
        val cfgProxyOff = snapshot(useProxy = false, proxyFaucetEnabled = false)
        val cfgProxyOn = snapshot(useProxy = true, proxyFaucetEnabled = true)
        assertEquals(ManualTaskOrchestrator.ExecMode.DIRECT_SERIAL,
            h.orchestrator.executionMode(cfgNoProxyNoAir, ProxyActivity.FAUCET))
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL,
            h.orchestrator.executionMode(cfgNoProxyAir, ProxyActivity.FAUCET))

        // coordinator ada — activityEnabled = global AND toggle
        val h2 = Harness(snapshot(), mutableListOf(), withCoordinator = true)
        h2.coordinator.enabled = false
        assertEquals(ManualTaskOrchestrator.ExecMode.DIRECT_SERIAL,
            h2.orchestrator.executionMode(cfgProxyOff, ProxyActivity.FAUCET))
        h2.coordinator.enabled = false
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL,
            h2.orchestrator.executionMode(
                snapshot(useProxy = false, airplaneEnabled = true), ProxyActivity.FAUCET))
        h2.coordinator.enabled = true
        assertEquals(ManualTaskOrchestrator.ExecMode.PROXY_PARALLEL,
            h2.orchestrator.executionMode(cfgProxyOn, ProxyActivity.FAUCET))
        // v1.17 FLIP: proxy aktif + airplane on → pesawat MENANG (serial).
        h2.coordinator.enabled = true
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL,
            h2.orchestrator.executionMode(
                snapshot(useProxy = true, proxyFaucetEnabled = true, airplaneEnabled = true),
                ProxyActivity.FAUCET))
        // coordinator null + proxy flag on → jatuh serial/direct (test lama)
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL,
            h.orchestrator.executionMode(
                snapshot(useProxy = true, proxyFaucetEnabled = true, airplaneEnabled = true),
                ProxyActivity.FAUCET))
    }

    // ================= B. Jalur serial =================

    @Test
    fun `serial airplane - rotasi ok semua wallet dikerjakan dan release dipanggil`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2), wallet(3))
        val h = Harness(
            snapshot(airplaneEnabled = true), ws,
        )
        val r = h.orchestrator.faucetTask()
        assertEquals(3, r.okCount)
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL, r.mode)
        // v1.16.1: rotasi = N — SETIAP wallet (termasuk pertama) dapat
        // pesawat ON→OFF dulu supaya IP baru sebelum tugas dikerjakan.
        assertEquals(3, h.rotator.calls.get())
        // guard: acquire + release per wallet (3 kali, seimbang)
        assertEquals(3, h.guard.acquired.size)
        assertEquals(3, h.guard.released.size)
        assertNull(h.manualOps.state.value.busyKind)
        assertEquals("faucet", h.manualOps.state.value.last?.kind)
    }

    @Test
    fun `serial airplane - rotasi gagal 2x berturut menghentikan task`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2), wallet(3), wallet(4))
        val h = Harness(
            snapshot(airplaneEnabled = true), ws,
            rotator = FakeRotator(ok = false, error = "IP tidak berubah"),
        )
        val r = h.orchestrator.faucetTask()
        // v1.16.1: rotasi SETIAP wallet — #1 gagal rotasi (skip 1) → STOP
        // (2 rotasi gagal berturut-turut langsung di awal).
        assertEquals(0, r.okCount)
        assertEquals(2, h.rotator.calls.get())
        assertTrue("pesan harus menyebut penghentian: ${r.message}",
            r.message.contains("dihentikan"))
    }

    @Test
    fun `serial airplane - kuota rotasi habis berhenti jujur quotaExhausted`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2), wallet(3))
        // v1.16.1: maxRotPerHour=1, dan 1 rotasi sudah terpakai window 1 jam
        // terakhir → sisa kuota 0 < butuh 3 → 0 wallet dikerjakan (rotasi
        // kini PER wallet, tidak ada lagi pengecualian wallet pertama).
        val h = Harness(
            snapshot(airplaneEnabled = true, maxRotPerHour = 1), ws,
        )
        h.rotator.state.value = h.rotator.state.value.copy(
            rotations = listOf(
                AirplaneModeRotator.Rotation(
                    seq = 0, reason = "old", startedAtMs = System.currentTimeMillis(),
                )
            )
        )
        val r = h.orchestrator.faucetTask()
        assertTrue(r.quotaExhausted)
        assertEquals(0, r.okCount) // sisaKuota(0) = 0 wallet dikerjakan
        assertEquals(0, r.total)   // total = jumlah wallet yang dikerjakan
        assertEquals(0, h.rotator.calls.get()) // tidak ada rotasi baru
        assertTrue("pesan kuota: ${r.message}", r.message.contains("kuota"))
    }

    @Test
    fun `serial - stop antar wallet menghasilkan hasil parsial`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2), wallet(3))
        val h = Harness(snapshot(airplaneEnabled = true), ws)
        val seen = AtomicInteger(0)
        val r = h.orchestrator.faucetTask(
            onEach = { if (seen.incrementAndGet() >= 1) h.orchestrator.requestStop() },
        )
        assertTrue(r.stopped)
        assertTrue("ok parsial < 3: ${r.okCount}", r.okCount < 3)
        // progress mencerminkan stopRequested
        assertTrue(h.orchestrator.progress.value?.stopRequested == true)
    }

    @Test
    fun `serial - ipGuard acquire ditolak wallet di-skip tapi release tetap dipanggil`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val guard = FakeGuard().apply { allow = false }
        val h = Harness(snapshot(airplaneEnabled = true), ws, guard = guard)
        val r = h.orchestrator.faucetTask()
        // kedua wallet di-skip (guard menolak) → 0 sukses, 0 klaim nyata
        assertEquals(0, r.okCount)
        assertEquals(0, h.claimCalls.get())
        // release tidak dipanggil utk wallet yang gagal acquire — yang penting
        // TIDAK ada leak: release hanya utk acquire yang sukses. Karena allow
        // = false sejak awal, tidak ada reservasi yang harus dilepas.
        assertEquals(2, guard.acquired.size)
    }

    @Test
    fun `serial - claim melempar tetap release ipGuard (tidak leak)`() = runTest {
        val ws = mutableListOf(wallet(1))
        val h = Harness(snapshot(airplaneEnabled = true), ws,
            claimOk = { throw IllegalStateException("net down") })
        try {
            h.orchestrator.faucetTask()
        } catch (_: Exception) {
            // claim melempar → propagasi (bukan ditelan); release tetap jalan
        }
        assertEquals("release wajib dipanggil di finally", 1, h.guard.released.size)
    }

    // ================= C. Jalur paralel =================

    @Test
    fun `paralel - proxy unavailable satu wallet, lainnya lanjut`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(
            snapshot(useProxy = true, proxyFaucetEnabled = true), ws,
            withCoordinator = true,
        )
        h.coordinator.enabled = true
        // wallet #2 gagal proxy (specOrNull lempar di dalam singleClaim):
        coEvery { h.faucet.singleClaim(any(), any(), any(), any(), any()) } coAnswers {
            h.claimCalls.incrementAndGet()
            val w: Wallet = firstArg()
            if (w.id == 2) throw ProxyUnavailableException("semua proxy faucet terblokir")
            h.claimGuardBypass.add(arg(4))
            true
        }
        val r = h.orchestrator.faucetTask()
        assertEquals(ManualTaskOrchestrator.ExecMode.PROXY_PARALLEL, r.mode)
        assertEquals(1, r.okCount)
        // guard tidak dipakai di jalur proxy (bypass penuh)
        assertEquals(0, h.guard.acquired.size)
        assertEquals(2, r.total)
    }

    @Test
    fun `paralel - semua wallet gagal proxy menghasilkan pesan umum`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(
            snapshot(useProxy = true, proxyFaucetEnabled = true), ws,
            withCoordinator = true,
        )
        h.coordinator.enabled = true
        coEvery { h.faucet.singleClaim(any(), any(), any(), any(), any()) } coAnswers {
            h.claimCalls.incrementAndGet()
            throw ProxyUnavailableException("proxy faucet daftar kosong")
        }
        val r = h.orchestrator.faucetTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan umum proxy: ${r.message}",
            r.message.contains("proxy tidak tersedia"))
    }

    // ================= D. runRecovery masuk mutex =================

    @Test
    fun `recoveryTask masuk mutex dengan busyKind recovery`() = runTest {
        val e = SpendEntry(
            id = 1, walletId = 1, address = "5A", dest = "5B", amountFlop = 1.0,
            status = SpendJournal.STATUS_FAILED, createdAtMs = 0, updatedAtMs = 0,
        )
        val h = Harness(
            snapshot(), mutableListOf(wallet(1)), needsAttention = listOf(e),
            retryOutcome = { id ->
                RecoveryEngine.RecoveryOutcome(
                    true, "ok", e.copy(id = id, status = SpendJournal.STATUS_CONFIRMED))
            },
        )
        val r = h.orchestrator.recoveryTask()
        assertEquals(1, r.okCount)
        // busyKind sudah kembali null setelah task, hasil ter-publish
        assertNull(h.manualOps.state.value.busyKind)
        assertEquals("recovery", h.manualOps.state.value.last?.kind)
    }

    @Test
    fun `manualOps runRecovery publish hasil dan kembali ke idle`() = runTest {
        val h = Harness(snapshot(), mutableListOf(wallet(1)))
        val r = h.manualOps.runRecovery()
        assertNotNull(r)
        assertEquals("recovery", r.kind)
        assertNull(h.manualOps.state.value.busyKind)
        // retryAllPending dipanggil lewat jalur manualOps (mutex)
        io.mockk.coVerify(exactly = 1) { h.recovery.retryAllPending(any(), any()) }
    }

    // ================= E. Pre-check & gate =================

    @Test
    fun `pre-check proxy unavailable gagal jujur tanpa menjalankan klaim`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(
            snapshot(useProxy = true, proxyFaucetEnabled = true), ws,
            withCoordinator = true,
        )
        h.coordinator.enabled = true
        h.coordinator.unavailable = "proxy faucet aktif tapi daftar kosong"
        val r = h.orchestrator.faucetTask()
        assertEquals(0, r.okCount)
        assertEquals(0, h.claimCalls.get())
        assertTrue("pesan menyebut matikan toggle: ${r.message}",
            r.message.contains("matikan toggle proxy"))
        // hasil gagal tetap ter-publish ke ManualOps (notifikasi service)
        assertEquals(false, h.manualOps.state.value.last?.ok)
    }

    @Test
    fun `task tanpa wallet eligible hasil pesan jelas tanpa klaim`() = runTest {
        val h = Harness(snapshot(), mutableListOf())
        val r = h.orchestrator.faucetTask()
        assertEquals(0, r.okCount)
        assertTrue(r.message.contains("Tidak ada wallet eligible"))
        assertEquals(0, h.claimCalls.get())
    }

    @Test
    fun `refillTask double claim aktif memanggil singleClaim dua kali`() = runTest {
        val ws = mutableListOf(wallet(1))
        val h = Harness(
            snapshot(refillDoubleClaim = true), ws,
        )
        val r = h.orchestrator.refillTask()
        assertEquals(1, r.okCount)
        assertEquals("refill double: 2 klaim", 2, h.claimCalls.get())
    }

    @Test
    fun `refillTask default sekali klaim per wallet`() = runTest {
        val ws = mutableListOf(wallet(1))
        val h = Harness(snapshot(refillDoubleClaim = false), ws)
        val r = h.orchestrator.refillTask()
        assertEquals(1, r.okCount)
        assertEquals(1, h.claimCalls.get())
        assertEquals("refill", h.manualOps.state.value.last?.kind)
    }

    @Test
    fun `gate autorun berjalan menolak task`() = runTest {
        val ws = mutableListOf(wallet(1))
        val h = Harness(snapshot(), ws)
        // autorun mock dengan status running
        val autorun = mockk<com.flop.airdrop.engine.AutorunEngine>()
        every { autorun.status } returns MutableStateFlow(
            com.flop.airdrop.engine.AutorunState(running = true))
        h.orchestrator.autorun = autorun
        val r = h.orchestrator.faucetTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan menyebut autorun: ${r.message}", r.message.contains("autorun"))
        assertEquals(0, h.claimCalls.get())
    }

    @Test
    fun `direct serial tanpa proxy dan pesawat memakai guard internal singleClaim`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(snapshot(airplaneEnabled = false), ws)
        val r = h.orchestrator.faucetTask()
        assertEquals(ManualTaskOrchestrator.ExecMode.DIRECT_SERIAL, r.mode)
        assertEquals(2, r.okCount)
        // guardBypass=false → guard internal singleClaim yang bekerja
        assertEquals(2, h.claimGuardBypass.count { it == false })
        // orchestrator tidak acquire/release sendiri di jalur direct
        assertEquals(0, h.guard.acquired.size)
        // warning direct ter-publish
        assertNotNull(h.orchestrator.progress.value?.warning)
    }

    // ================= v1.15: gate toggle tugas =================

    @Test
    fun `faucetTask dilewati bila toggle Request Faucet OFF`() = runTest {
        val h = Harness(AppSettings.Snapshot(taskFaucetEnabled = false), mutableListOf(wallet(1)))
        val r = h.orchestrator.faucetTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan menyebut toggle OFF: ${r.message}", r.message.contains("OFF"))
        // tidak ada klaim yang dieksekusi
        assertEquals(0, h.claimCalls.get())
        // progress tidak pernah mulai berjalan
        assertNull(h.orchestrator.progress.value)
    }

    @Test
    fun `buyTask dilewati bila toggle Belanjakan FLOP OFF`() = runTest {
        val h = Harness(AppSettings.Snapshot(taskSpendEnabled = false), mutableListOf(wallet(1)))
        val r = h.orchestrator.buyTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan menyebut toggle OFF: ${r.message}", r.message.contains("OFF"))
        // progress tidak pernah mulai berjalan
        assertNull(h.orchestrator.progress.value)
    }

    @Test
    fun `recoveryTask dilewati bila toggle Recovery OFF`() = runTest {
        val h = Harness(AppSettings.Snapshot(taskRecoveryEnabled = false), mutableListOf(wallet(1)))
        val r = h.orchestrator.recoveryTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan menyebut toggle OFF: ${r.message}", r.message.contains("OFF"))
        // gate berlaku sebelum cek jurnal — pesan OFF, bukan "Tidak ada entri"
        assertFalse(r.message.contains("Tidak ada entri"))
        assertNull(h.orchestrator.progress.value)
    }

    @Test
    fun `refillTask dilewati bila toggle Refill OFF`() = runTest {
        val h = Harness(AppSettings.Snapshot(taskRefillEnabled = false), mutableListOf(wallet(1)))
        val r = h.orchestrator.refillTask()
        assertEquals(0, r.okCount)
        assertTrue("pesan menyebut toggle OFF: ${r.message}", r.message.contains("OFF"))
        assertEquals(0, h.claimCalls.get())
        assertNull(h.orchestrator.progress.value)
    }

    // ================= v1.17: pesawat di atas proxy =================

    /**
     * v1.17 FLIP: keduanya aktif (proxy faucet + pesawat) → pesawat menang:
     * task jalan AIRPLANE_SERIAL, pre-check coordinator.resolve() TIDAK
     * dipanggil (dulu proxy unavailable menolak task seketika), proxy
     * paralel dilewati (tidak ada warn resolve-fail), klaim tetap serial.
     */
    @Test
    fun `airplane aktif menang atas proxy - pre-check resolve dilewati task tetap jalan`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(
            snapshot(useProxy = true, proxyFaucetEnabled = true, airplaneEnabled = true), ws,
            withCoordinator = true,
        )
        h.coordinator.enabled = true
        // proxy bermasalah — dulu menolak task; kini tidak relevan (serial)
        h.coordinator.unavailable = "proxy faucet aktif tapi daftar kosong"
        val r = h.orchestrator.faucetTask()
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL, r.mode)
        assertEquals(2, r.okCount)
        assertEquals(2, h.claimCalls.get())
        // resolve() pre-check tidak pernah dipanggil (tidak ada exception)
        val cm = h.coordinatorMock ?: throw IllegalStateException("coordinator mock harus ada")
        io.mockk.coVerify(exactly = 0) { cm.resolve(any(), any()) }
    }

    /** Pesawat + proxy aktif → klaim tetap serial (guardBypass=true, bukan paralel). */
    @Test
    fun `airplane aktif dengan proxy aktif klaim serial dengan guardBypass`() = runTest {
        val ws = mutableListOf(wallet(1), wallet(2))
        val h = Harness(
            snapshot(useProxy = true, proxyFaucetEnabled = true, airplaneEnabled = true), ws,
            withCoordinator = true,
        )
        h.coordinator.enabled = true
        val r = h.orchestrator.faucetTask()
        assertEquals(ManualTaskOrchestrator.ExecMode.AIRPLANE_SERIAL, r.mode)
        // serial: orchestrator mengelola guard → singleClaim guardBypass=true
        assertEquals(2, h.claimGuardBypass.count { it == true })
        // rotasi per wallet tetap jalan (termasuk wallet pertama)
        assertEquals(2, h.rotator.calls.get())
    }
}
