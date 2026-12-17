package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * AiScheduler (v1.18) — ASISTEN REALTIME: penjadwal tugas AI paralel.
 *
 * Pengguna mendefinisikan tugas (settings.aiScheduledTasks):
 *   { id, name, prompt, intervalMin, enabled }
 * mis. "Laporan saldo tiap 6 jam", "Cek miner offers tiap 30 menit".
 *
 * Saat aktif (aiSchedulerEnabled), scheduler menjalankan TIAP tugas pada
 * intervalnya sendiri — tugas PARALEL (tiap tugas punya job sendiri) dan
 * hasilnya dikirim ke AI orchestrator via [runner] (biasanya: buat sesi
 * chat khusus "⏰ <nama tugas>" lalu send(prompt) — AI menjalankan aksi
 * app seperti biasa lewat tool-calling). Ringkasan hasil masuk LogHub +
 * optional notifikasi (via listener onTaskResult).
 *
 * Interval dievaluasi dinamis: mengubah daftar tugas di Settings langsung
 * berlaku pada siklus reconciling berikutnya (tanpa restart loop).
 */
class AiScheduler(
    private val settings: AppSettings,
    private val scope: CoroutineScope,
    /**
     * Eksekutor satu tugas: kirim prompt ke AI (implementasi FlopApp:
     * sesi chat otomatis). Return ringkasan hasil utk log/notif.
     */
    private val runner: suspend (AppSettings.AiScheduledTask) -> String,
    /** Callback hasil tugas (notifikasi UI) — dipanggil di scope scheduler. */
    private val onTaskResult: suspend (AppSettings.AiScheduledTask, String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Jitter agar dua tugas tidak mulai persis bersamaan (ms, test override). */
    private val baseDelayMs: Long = 5_000,
) {

    /** State eksekusi satu tugas (utk UI). */
    data class TaskRunState(
        val task: AppSettings.AiScheduledTask,
        var lastRunMs: Long = 0,
        var nextRunMs: Long = 0,
        var running: Boolean = false,
        var lastResult: String = "",
        var runCount: Int = 0,
        var failCount: Int = 0,
    )

    data class SchedulerState(
        val enabled: Boolean = false,
        val tasks: List<TaskRunState> = emptyList(),
        val loopRunning: Boolean = false,
    )

    private val _state = MutableStateFlow(SchedulerState())
    val state: StateFlow<SchedulerState> = _state.asStateFlow()

    private val jobs = LinkedHashMap<String, Job>()
    private val loopMutex = Mutex()
    private var loopJob: Job? = null
    private val seq = AtomicLong(0)

    /** Mulai scheduler loop (idempotent — aman dipanggil berkali). */
    fun start() {
        scope.launch {
            loopMutex.withLock {
                if (loopJob?.isActive == true) return@launch
                loopJob = scope.launch { loop() }
            }
        }
    }

    /** Hentikan seluruh tugas + loop. */
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        synchronized(jobs) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
        }
        _state.value = _state.value.copy(enabled = false, loopRunning = false, tasks = emptyList())
    }

    /**
     * Loop utama: tiap 30s baca settings terbaru → reconcile job per tugas
     * (start/stop/update interval) sesuai aiSchedulerEnabled.
     */
    private suspend fun loop() {
        _state.value = _state.value.copy(loopRunning = true)
        while (true) {
            try {
                val cfg = settings.snapshot()
                reconcile(cfg)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.warn("AiScheduler: reconcile gagal — ${e.message}")
            }
            delay(30_000)
        }
    }

    /** Samakan job berjalan dengan daftar tugas settings (dinamis). */
    internal suspend fun reconcile(cfg: AppSettings.Snapshot) {
        val enabled = cfg.aiSchedulerEnabled && cfg.aiEnabled
        if (!enabled) {
            synchronized(jobs) {
                jobs.values.forEach { it.cancel() }
                jobs.clear()
            }
            _state.value = SchedulerState(enabled = false, tasks = emptyList(), loopRunning = true)
            return
        }
        val tasks = cfg.aiScheduledTasks.filter { it.enabled }
        val desiredIds = tasks.map { it.id }.toSet()
        // hentikan job tugas yang hilang/dimatikan
        synchronized(jobs) {
            val toCancel = jobs.keys.filter { it !in desiredIds }
            toCancel.forEach { id ->
                jobs.remove(id)?.cancel()
            }
        }
        // mulai job tugas baru + refresh state
        val runStates = ArrayList<TaskRunState>()
        for (t in tasks) {
            val existing = _state.value.tasks.firstOrNull { it.task.id == t.id }
            val rs = existing?.copy(task = t) ?: TaskRunState(task = t)
            runStates.add(rs)
            synchronized(jobs) {
                if (!jobs.containsKey(t.id)) {
                    jobs[t.id] = scope.launch { taskLoop(rs) }
                }
            }
        }
        _state.value = SchedulerState(enabled = true, tasks = runStates, loopRunning = true)
    }

    /**
     * Loop satu tugas: tunggu interval → jalankan runner → laporkan.
     * Tugas berbeda berjalan di coroutine sendiri = PARALEL.
     */
    private suspend fun taskLoop(initial: TaskRunState) {
        val rs = initial
        val jitter = (seq.incrementAndGet() % 10) * 250L
        delay(baseDelayMs + jitter) // startup delay agar tidak serentak
        while (true) {
            val cfg = settings.snapshot()
            val live = cfg.aiScheduledTasks.firstOrNull { it.id == rs.task.id } ?: return
            if (!live.enabled || !cfg.aiSchedulerEnabled || !cfg.aiEnabled) return
            rs.nextRunMs = clock() + live.intervalMin * 60_000L
            updateTask(rs)
            delay(live.intervalMin * 60_000L)
            rs.running = true
            updateTask(rs)
            try {
                val result = runner(live)
                rs.lastRunMs = clock()
                rs.runCount++
                rs.lastResult = result.take(400)
                LogHub.info("AiScheduler ⏰ '${live.name}': ${result.lineSequence().firstOrNull() ?: "(kosong)"}")
                onTaskResult(live, result)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                rs.lastRunMs = clock()
                rs.failCount++
                rs.lastResult = "ERROR: ${e.message}"
                LogHub.warn("AiScheduler ⏰ '${live.name}' gagal: ${e.message}")
            } finally {
                rs.running = false
                updateTask(rs)
            }
        }
    }

    private fun updateTask(rs: TaskRunState) {
        val cur = _state.value
        val idx = cur.tasks.indexOfFirst { it.task.id == rs.task.id }
        if (idx < 0) return
        val newList = cur.tasks.toMutableList()
        newList[idx] = rs.copy()
        _state.value = cur.copy(tasks = newList)
    }

    /** Jalankan sekali sekarang (tombol "Jalankan" di UI). */
    fun runOnce(taskId: String) {
        scope.launch {
            val cfg = settings.snapshot()
            val t = cfg.aiScheduledTasks.firstOrNull { it.id == taskId } ?: return@launch
            val rs = _state.value.tasks.firstOrNull { it.task.id == taskId }
                ?.copy(running = true) ?: TaskRunState(task = t, running = true)
            updateTask(rs)
            try {
                val result = runner(t)
                rs.lastRunMs = clock(); rs.runCount++
                rs.lastResult = result.take(400)
                LogHub.info("AiScheduler ▶ manual '${t.name}': ${result.lineSequence().firstOrNull() ?: ""}")
                onTaskResult(t, result)
            } catch (e: Exception) {
                rs.failCount++
                rs.lastResult = "ERROR: ${e.message}"
                LogHub.warn("AiScheduler ▶ manual '${t.name}' gagal: ${e.message}")
            } finally {
                rs.running = false
                updateTask(rs)
            }
        }
    }
}
