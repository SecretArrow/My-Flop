package com.flop.airdrop

import com.flop.airdrop.ai.FlopWatchdog
import com.flop.airdrop.data.AppSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.18 — AI SCHEDULER (tugas terjadwal paralel):
 *  - reconcile: tugas enabled → state berisi; scheduler off → state kosong.
 *  - interval: tugas dieksekusi setelah intervalMin berlalu (virtual time).
 *  - paralel: dua tugas berjalan bersamaan (runner kedua jalan walau
 *    pertama masih sibuk).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiSchedulerTest {

    private fun task(
        id: String = "t1",
        name: String = "Tugas A",
        prompt: String = "cek saldo",
        intervalMin: Int = 10,
        enabled: Boolean = true,
    ) = AppSettings.AiScheduledTask(id, name, prompt, intervalMin, enabled)

    private fun settingsMock(
        tasks: List<AppSettings.AiScheduledTask>,
        enabled: Boolean = true,
        aiEnabled: Boolean = true,
    ): AppSettings {
        val cfg = AppSettings.Snapshot(
            aiEnabled = aiEnabled,
            aiSchedulerEnabled = enabled,
            aiScheduledTasks = tasks,
        )
        val m = mockk<AppSettings>(relaxed = true)
        coEvery { m.snapshot() } returns cfg
        return m
    }

    @Test
    fun `reconcile - tugas enabled masuk state, disable mengosongkan`() = runTest {
        val settings = settingsMock(listOf(task(), task(id = "t2", name = "Tugas B")))
        val runnerCalls = ArrayList<String>()
        val scheduler = com.flop.airdrop.ai.AiScheduler(
            settings = settings,
            scope = backgroundScope,
            runner = { t -> runnerCalls.add(t.id); "hasil ${t.name}" },
            baseDelayMs = 0,
        )
        scheduler.reconcile(settings.snapshot())
        advanceUntilIdle()
        assertEquals(2, scheduler.state.value.tasks.size)
        assertTrue(scheduler.state.value.enabled)
        // disable → kosong
        val off = settingsMock(listOf(task()), enabled = false)
        scheduler.reconcile(off.snapshot())
        advanceUntilIdle()
        assertTrue(scheduler.state.value.tasks.isEmpty())
        assertFalseSafe(scheduler.state.value.enabled)
        backgroundScope.coroutineContext.cancelChildren()
    }

    @Test
    fun `interval - runner terpanggil setelah interval berlalu`() = runTest {
        val settings = settingsMock(listOf(task(intervalMin = 5)))
        var calls = 0
        val scheduler = com.flop.airdrop.ai.AiScheduler(
            settings = settings,
            scope = backgroundScope,
            runner = { calls++; "ok" },
            baseDelayMs = 0,
        )
        scheduler.reconcile(settings.snapshot())
        runCurrent() // jalankan startup job
        // sebelum interval: belum jalan
        assertEquals(0, calls)
        advanceTimeBy(5 * 60_000L + 1_000)
        runCurrent()
        assertTrue("runner harus terpanggil setelah interval, calls=$calls", calls >= 1)
        backgroundScope.coroutineContext.cancelChildren()
    }

    @Test
    fun `runOnce - runner langsung dipanggil`() = runTest {
        val settings = settingsMock(listOf(task()))
        var calls = 0
        val scheduler = com.flop.airdrop.ai.AiScheduler(
            settings = settings,
            scope = backgroundScope,
            runner = { calls++; "manual ok" },
            baseDelayMs = 0,
        )
        scheduler.reconcile(settings.snapshot())
        runCurrent() // pastikan reconcile selesai
        scheduler.runOnce("t1")
        runCurrent() // jalankan coroutine runOnce sampai selesai (runner non-suspend cepat)
        assertEquals(1, calls)
        backgroundScope.coroutineContext.cancelChildren()
    }

    private fun assertFalseSafe(v: Boolean) = org.junit.Assert.assertFalse(v)
}

/**
 * Unit test v1.18 — FLOP WATCHDOG (deteksi perubahan ekosistem):
 *  - SDK npm baru ≠ versi app → finding "sdk".
 *  - runtime naik dari 1014057 → finding "runtime".
 *  - genesis beda → finding "genesis".
 *  - semuanya sama → tidak ada finding.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlopWatchdogTest {

    private class FakeHttp(
        private val npmSdkVersion: String = "0.17.2",
        private val npmCliVersion: String = "0.12.2",
        private val runtimeSpec: Int = 1014057,
        private val genesis: String = "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
    ) : FlopWatchdog.HttpText {
        override suspend fun get(url: String, timeoutSec: Long): Pair<Int, String> =
            200 to """{"dist-tags":{"latest":"${if (url.contains("sdk")) npmSdkVersion else npmCliVersion}"}}"""

        override suspend fun post(url: String, body: String, timeoutSec: Long): Pair<Int, String> = when {
            body.contains("state_getRuntimeVersion") ->
                200 to """{"jsonrpc":"2.0","result":{"specVersion":$runtimeSpec,"transactionVersion":2}}"""
            body.contains("chain_getBlockHash") ->
                200 to """{"jsonrpc":"2.0","result":"$genesis"}"""
            else -> 200 to "{}"
        }
    }

    private fun cfg(
        sdkVersion: String = "0.17.2",
        runtime: Int = 1014057,
        genesis: String = "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
    ) = AppSettings.Snapshot(
        sdkVersion = sdkVersion,
        genesisHash = genesis,
        rpcUrl = "https://testnet.flop.network",
    )

    @Test
    fun `semua sesuai - tidak ada temuan`() = runTest {
        val w = FlopWatchdog(mockk(relaxed = true), backgroundScope, http = FakeHttp())
        val findings = w.checkOnce(cfg())
        assertTrue(findings.isEmpty())
        assertTrue(w.state.value.lastReport.contains("Semuanya sesuai"))
    }

    @Test
    fun `SDK baru di npm - temuan sdk`() = runTest {
        val w = FlopWatchdog(mockk(relaxed = true), backgroundScope, http = FakeHttp(npmSdkVersion = "0.18.0"))
        val findings = w.checkOnce(cfg(sdkVersion = "0.17.2"))
        assertTrue(findings.any { it.kind == "sdk" && it.detail.contains("0.18.0") })
    }

    @Test
    fun `runtime naik - temuan runtime`() = runTest {
        val w = FlopWatchdog(mockk(relaxed = true), backgroundScope, http = FakeHttp(runtimeSpec = 1014060))
        val findings = w.checkOnce(cfg())
        assertTrue(findings.any { it.kind == "runtime" && it.detail.contains("1014060") })
    }

    @Test
    fun `genesis berubah - temuan genesis`() = runTest {
        val w = FlopWatchdog(mockk(relaxed = true), backgroundScope, http = FakeHttp(genesis = "0xdeadbeef"))
        val findings = w.checkOnce(cfg())
        assertTrue(findings.any { it.kind == "genesis" })
    }
}
