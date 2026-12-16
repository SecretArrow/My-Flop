package com.flop.airdrop.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test AiSessionManager (v1.14.4: MULTI-TASKING AI) — memastikan:
 *  1. Sesi default dibuat saat manager start (perilaku lama: 1 sesi).
 *  2. DUA sesi bisa BUSY BERSAMAAN (multi-tasking nyata — dulu mustahil:
 *     satu orchestrator global memblokir send() kedua).
 *  3. closeSession menghapus sesi + entri busy; sesi TERAKHIR tak boleh tutup.
 *  4. stopSession membatalkan tugas berjalan tanpa menutup sesi.
 * Sesi di-stub lewat interface AiChatSession — manajer agnostik orchestrator.
 */
class AiSessionManagerTest {

    /** Sesi palsu ringan: busy bisa dikontrol manual dari test. */
    private class FakeSession : AiChatSession {
        private val _state = MutableStateFlow(AiUiState())
        override val state: StateFlow<AiUiState> = _state.asStateFlow()
        var cancelled = false
            private set

        fun setBusy(busy: Boolean) {
            _state.value = _state.value.copy(busy = busy)
        }

        override fun send(userText: String) {
            _state.value = _state.value.copy(busy = true)
        }

        override fun clear() {
            _state.value = AiUiState()
        }

        override fun cancelCurrent() {
            cancelled = true
            _state.value = _state.value.copy(busy = false)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Sesi yang dibuat factory, diindeks per id sesi (peta dari manager). */
    private val sessionsById = LinkedHashMap<String, FakeSession>()

    @Before
    fun setup() {
        sessionsById.clear()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    // v1.14.4 (fix CI): factory WAJIB named argument — trailing lambda akan
    // terikat ke parameter TERAKHIR constructor (clock), bukan factory.
    private fun manager(): AiSessionManager = AiSessionManager(scope = scope, orchestratorFactory = { id, _ ->
        FakeSession().also { sessionsById[id] = it }
    })

    private fun sessionOf(meta: AiSessionManager.SessionMeta): FakeSession =
        sessionsById.getValue(meta.id)

    private suspend fun awaitBusy(
        manager: AiSessionManager,
        pred: (Map<String, Boolean>) -> Boolean,
    ) = withTimeout(5000) { manager.busyMap.first { pred(it) } }

    @Test
    fun `init membuat satu sesi default`() {
        val m = manager()
        assertEquals(1, m.sessionList.value.size)
        assertEquals("Sesi 1", m.sessionList.value.first().title)
        assertNotNull(m.orchestrator(m.sessionList.value.first().id))
        assertEquals(false, m.busyMap.value.values.first())
        assertEquals(0, m.runningCount())
    }

    @Test
    fun `dua sesi bisa busy bersamaan - multi-tasking nyata`() = runBlocking {
        val m = manager()
        m.createSession()
        assertEquals(2, m.sessionList.value.size)
        val s1 = sessionOf(m.sessionList.value[0])
        val s2 = sessionOf(m.sessionList.value[1])
        // kedua sesi dikirim permintaan BERSAMAAN — dulu ditolak satu sama lain.
        s1.send("cek saldo")
        s2.send("analisa belanja")
        awaitBusy(m) { it.values.count { b -> b } == 2 }
        assertEquals(2, m.runningCount())
        // setelah s1 selesai, s2 masih jalan — satu selesai tak memblokir lainnya.
        s1.setBusy(false)
        awaitBusy(m) { it.values.count { b -> b } == 1 }
        assertEquals(1, m.runningCount())
    }

    @Test
    fun `closeSession menghapus sesi dan entri busy`() = runBlocking {
        val m = manager()
        val first = m.sessionList.value.first()
        val second = m.createSession()
        sessionOf(second).setBusy(true)
        awaitBusy(m) { it[second.id] == true }
        assertTrue(m.closeSession(first.id))
        assertEquals(1, m.sessionList.value.size)
        assertEquals(second.id, m.sessionList.value.first().id)
        assertNull(m.orchestrator(first.id))
        // entri busy sesi terhapus; busy sesi tersisa tetap terpelihara
        awaitBusy(m) { !it.containsKey(first.id) }
        assertEquals(true, m.busyMap.value[second.id])
        assertNotNull(m.orchestrator(second.id))
    }

    @Test
    fun `sesi terakhir tidak boleh ditutup`() {
        val m = manager()
        assertFalse(m.closeSession(m.sessionList.value.first().id))
        assertEquals(1, m.sessionList.value.size)
    }

    @Test
    fun `stopSession membatalkan tugas tanpa menutup sesi`() = runBlocking {
        val m = manager()
        val meta = m.sessionList.value.first()
        val s = sessionOf(meta)
        s.setBusy(true)
        awaitBusy(m) { it[meta.id] == true }
        m.stopSession(meta.id)
        assertTrue(s.cancelled)
        awaitBusy(m) { it[meta.id] == false }
        // sesi masih ada — hanya tugasnya yang dibatalkan
        assertEquals(1, m.sessionList.value.size)
        assertNotNull(m.orchestrator(meta.id))
    }

    @Test
    fun `judul sesi baru bernomor lanjut`() {
        val m = manager()
        val second = m.createSession()
        val third = m.createSession()
        assertEquals("Sesi 2", second.title)
        assertEquals("Sesi 3", third.title)
        assertEquals(3, m.sessionList.value.size)
    }
}
