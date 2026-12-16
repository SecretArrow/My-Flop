package com.flop.airdrop.ai

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * v1.14.4: MULTI-TASKING AI — manajer sesi chat AI yang bisa berjalan PARALEL.
 *
 * Sebelumnya app hanya punya SATU AiOrchestrator global (FlopApp.aiOrchestrator)
 * dengan satu send-mutex: selama satu permintaan diproses, permintaan berikut
 * ditolak ("Masih memproses permintaan sebelumnya"). Kini tiap sesi memegang
 * instance [AiChatSession] sendiri (AiOrchestrator dengan scope coroutine
 * sendiri) sehingga N permintaan bisa berjalan bersamaan — sesi A "cek saldo
 * semua wallet" tidak lagi memblokir sesi B "analisa belanja".
 *
 * Kontrak UI:
 *  - [sessionList]: daftar sesi (id, judul, dibuat-pada) untuk tab bar.
 *  - [busyMap]: id -> sedang memproses (dot berjalan di tab + hitungan tugas).
 *  - [createSession] / [closeSession] / [stopSession] / [orchestrator].
 *
 * Sesi diuji lewat interface [AiChatSession] — manajer tidak tahu detail
 * AiOrchestrator, sehingga unit test bisa memakai sesi palsu ringan.
 */
interface AiChatSession {
    /** State UI percakapan sesi ini (messages/busy/error/lastActions). */
    val state: StateFlow<AiUiState>

    /** Kirim permintaan pengguna ke sesi ini (non-blocking). */
    fun send(userText: String)

    /** Bersihkan riwayat sesi ini. */
    fun clear()

    /** Batalkan permintaan yang sedang berjalan di sesi ini (jika ada). */
    fun cancelCurrent()
}

class AiSessionManager(
    /** Scope induk (app-level) — kolektor busy-state di-launch di sini. */
    private val scope: CoroutineScope,
    /** Factory sesi: (id, sessionScope) -> AiChatSession. Injeksi demi test. */
    private val orchestratorFactory: (id: String, sessionScope: CoroutineScope) -> AiChatSession,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Metadata satu sesi untuk UI (tab bar). */
    data class SessionMeta(val id: String, val title: String, val createdAt: Long)

    private val lock = Any()
    private val sessions = LinkedHashMap<String, AiChatSession>()
    private val metas = LinkedHashMap<String, SessionMeta>()
    private val sessionScopes = LinkedHashMap<String, CoroutineScope>()
    private val collectorJobs = LinkedHashMap<String, Job>()
    private var counter = 0

    private val _sessionList = MutableStateFlow<List<SessionMeta>>(emptyList())
    val sessionList: StateFlow<List<SessionMeta>> = _sessionList.asStateFlow()

    /** id sesi -> sedang memproses permintaan? (multi-sesi: bisa >1 true). */
    private val _busyMap = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val busyMap: StateFlow<Map<String, Boolean>> = _busyMap.asStateFlow()

    init {
        // v1.14.4: sesi default dibuat saat start — perilaku lama (1 sesi)
        // tetap tersedia, tambahan sesi opsional lewat createSession().
        createSession()
    }

    /** Buat sesi baru (judul otomatis "Sesi N"). Kembali metadata sesinya. */
    fun createSession(title: String? = null): SessionMeta = synchronized(lock) {
        counter++
        val id = "ai-session-$counter-${clock()}"
        val meta = SessionMeta(id, title ?: "Sesi ${_sessionList.value.size + 1}", clock())
        val sessionScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineName("ai-$id"),
        )
        val session = orchestratorFactory(id, sessionScope)
        sessions[id] = session
        metas[id] = meta
        sessionScopes[id] = sessionScope
        _sessionList.value = metas.values.toList()
        _busyMap.value = _busyMap.value + (id to false)
        // kolektor busy-state: dipasang di sessionScope supaya ikut mati saat
        // sesi ditutup (tidak bocor kolektor StateFlow abadi).
        collectorJobs[id] = sessionScope.launch {
            session.state.collect { st ->
                _busyMap.value = _busyMap.value + (id to st.busy)
            }
        }
        meta
    }

    /** Ambil sesi berdasar id (null bila sudah ditutup). */
    fun orchestrator(id: String): AiChatSession? = synchronized(lock) { sessions[id] }

    /**
     * Tutup sesi: batalkan permintaan berjalan, matikan scope + kolektor,
     * hapus dari daftar. Sesi TERAKHIR tidak boleh ditutup (UI selalu punya
     * minimal satu tab) — kembali false dan biarkan sesi tetap ada.
     */
    fun closeSession(id: String): Boolean = synchronized(lock) {
        if (sessions.size <= 1) return false
        val session = sessions.remove(id) ?: return false
        metas.remove(id)
        sessionScopes.remove(id)?.cancel()
        collectorJobs.remove(id)
        _sessionList.value = metas.values.toList()
        _busyMap.value = _busyMap.value - id
        true
    }

    /** Batalkan permintaan berjalan di sesi tsb tanpa menutup sesinya. */
    fun stopSession(id: String) {
        synchronized(lock) { sessions[id] }?.cancelCurrent()
    }

    /** Jumlah sesi yang sedang memproses permintaan (>1 = multi-tasking). */
    fun runningCount(): Int = _busyMap.value.count { it.value }

    /**
     * Mutex pembantu untuk aksi yang TIDAK boleh paralel antar sesi (dipakai
     * manajer pengujian / fitur lanjutan). Sesi biasa TIDAK dipegang mutex ini —
     * paralelisme penuh adalah tujuan utama kelas ini.
     */
    private val heavyOpMutex = Mutex()
    suspend fun <T> withGlobalLock(block: suspend () -> T): T = heavyOpMutex.withLock { block() }
}
