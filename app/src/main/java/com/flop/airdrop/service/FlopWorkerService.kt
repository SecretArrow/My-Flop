package com.flop.airdrop.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.engine.WatchdogState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service — menjaga SEMUA engine tetap hidup di latar belakang
 * (dataSync): faucet worker, autorun, miner-watch, dan manual ops.
 *
 * Kontrol: start/pause/resume/stop via Intent action. Notifikasi:
 *  - progress foreground (throttle 2s) dengan subtitle ringkasan engine lain
 *    (autorun + miner-watch) supaya status bar mencerminkan SEMUA engine;
 *  - status/critical per event faucet (ringkas per batch) & transisi miner kosong;
 *  - hasil operasi manual (faucet/belanja/refill/refresh saldo) via collector
 *    state ManualOps — hanya event BARU yang dinotifikasi (map kind→atMs).
 *
 * Loop notifikasi hanya berhenti bila faucet berhenti DAN manual ops tidak
 * sibuk DAN tidak ada engine lain aktif (atau pengguna menekan Stop); selama
 * masih ada engine aktif, service tetap foreground dengan teks
 * "Standby — engine latar belakang aktif".
 */
class FlopWorkerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var notifUpdater: Job? = null
    private var lastNotifMs = 0L

    /** WakeLock partial (v1.4 hardening): CPU tetap hidup selama service aktif. */
    private var wakeLock: PowerManager.WakeLock? = null

    /** True setelah pengguna menekan Stop — boleh keluar walau engine lain aktif. */
    @Volatile private var userStopRequested = false

    /**
     * v1.4.1: state watchdog auto-restart (logika murni, diuji unit test).
     * Restart perlu dananya tidak lebih dari sekali per episode macet; counter
     * tidak direset oleh restart itu sendiri (anti loop restart tanpa henti).
     */
    private val watchdog = WatchdogState()

    /** Counter ID notifikasi manual (ID_MANUAL + 0..49, tidak menimpa ID lain). */
    private val manualNotifCounter = AtomicInteger(0)

    /**
     * Waktu (System.currentTimeMillis) onStartCommand terakhir dipanggil —
     * grace anti-race stopSelf: bila PAUSE/RESUME baru saja diterima tepat
     * saat semua engine idle, jangan bunuh diri service (temuan P1-4).
     */
    @Volatile private var lastCommandAtMs = 0L

    companion object {
        const val ACTION_START = "com.flop.airdrop.action.START"
        const val ACTION_PAUSE = "com.flop.airdrop.action.PAUSE"
        const val ACTION_RESUME = "com.flop.airdrop.action.RESUME"
        const val ACTION_STOP = "com.flop.airdrop.action.STOP"

        fun start(context: Context) {
            val i = Intent(context, FlopWorkerService::class.java).setAction(ACTION_START)
            // minSdk 26: startForegroundService selalu tersedia — guard >=26
            // redundan tapi dipertahankan (gaya sekitar).
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            val i = Intent(context, FlopWorkerService::class.java).setAction(ACTION_STOP)
            // Temuan P1-3: startService dari background saat service sudah mati
            // melempar IllegalStateException (Android 8+). Dari notifikasi tap
            // aman, tapi dari call-site non-UI tidak — guard try/catch: bila
            // app background & service mati, tidak ada yang perlu distop.
            try {
                context.startService(i)
            } catch (_: IllegalStateException) {
            }
        }

        /**
         * Temuan P0-1: tipe FGS runtime (specialUse, Android 14+) — selaras
         * dengan manifest. Fallback 26-33: 0 → startForeground dua-arg
         * (type specialUse baru ada di API 34; platform 26-33 tetap valid).
         */
        fun fgsRuntimeType(): Int =
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else 0
    }

    /**
     * Versi startForeground sadar-versi (dipakai promoteForeground dan
     * loop notifikasi): dengan type di 34+, tanpa type di 26-33.
     * Idempotent — aman dipanggil berulang. METHOD INSTANCE: butuh akses
     * startForeground Service; helper di companion tidak melihat instance.
     */
    private fun startFgsTyped(id: Int, n: android.app.Notification) {
        // Lint NewApi: 3-arg startForeground butuh API 29 — guard eksplisit
        // Build.VERSION (bukan t != 0) supaya lint memverifikasinya; type
        // specialUse sendiri hanya API 34+.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(id, n)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as FlopApp
        lastCommandAtMs = System.currentTimeMillis() // grace anti-race stopSelf (P1-4)
        when (intent?.action) {
            ACTION_START -> {
                userStopRequested = false
                watchdog.markProgress(System.currentTimeMillis()) // episode baru dari user
                promoteForeground()
                app.engine.faucet.start()
                startNotificationLoop()
            }
            ACTION_PAUSE -> {
                // P1-4: pastikan foreground konsisten walau service dibangunkan
                // ulang oleh tap notifikasi (jalur startService biasa) —
                // idempotent + murah; mencegah gap status-bar saat race.
                promoteForeground()
                app.engine.faucet.pause()
                startNotificationLoop() // pastikan loop hidup (service baru dibuat ulang)
            }
            ACTION_RESUME -> {
                userStopRequested = false
                watchdog.markProgress(System.currentTimeMillis()) // episode baru dari user
                promoteForeground()
                app.engine.faucet.resume()
                startNotificationLoop()
            }
            ACTION_STOP -> {
                // Stop = hentikan faucet worker. Service TIDAK langsung mati:
                // loop tetap hidup sampai faucet berhenti & manual ops selesai
                // (hasil opsi manual yang sedang jalan tetap dinotifikasi),
                // lalu merapikan foreground + stopSelf sendiri.
                userStopRequested = true
                app.engine.faucet.stop()
                startNotificationLoop()
            }
            else -> {
                // start tanpa action (restart START_STICKY): pastikan foreground
                // + worker jalan; userStopRequested direset (restart sistem).
                userStopRequested = false
                promoteForeground()
                if (app.engine.faucet.status.value == FaucetEngine.Status.IDLE) {
                    app.engine.faucet.start()
                }
                startNotificationLoop()
            }
        }
        return START_STICKY
    }

    /** startForeground dengan tipe specialUse (wajib segera setelah startForegroundService). */
    private fun promoteForeground() {
        acquireWakeLock()
        val n = Notifications.progressNotification(
            this, "FLOP Airdrop", "Menyiapkan worker…", 0, 0,
            FaucetEngine.Status.RUNNING
        )
        startFgsTyped(Notifications.ID_PROGRESS, n)
    }

    /**
     * Temuan P0-1: Android 15 memanggil onTimeout(startId, fgsType) saat kuota
     * tipe FGS habis (dataSync/mediaProcessing: 6 jam/24 jam). Dengan type
     * specialUse seharusnya tidak pernah terpanggil (tidak ada kuota), TAPI
     * implementasi wajib tetap ada: bila suatu saat tipe dikembalikan/diubah,
     * tidak-stop-dalam-beberapa-detik = RemoteServiceException
     * ("A foreground service of type X did not stop within its timeout") →
     * crash. Kontrak: simpan state, stopForeground, stopSelf — segera.
     * (developer.android.com/develop/background-work/services/fgs/timeout)
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        LogHub.warn("FGS timeout (type=$fgsType startId=$startId) — stop service dengan aman")
        try {
            // checkpoint faucet (NonCancellable di engine) supaya cursor tidak hilang.
            (application as? FlopApp)?.engine?.faucet?.stop()
        } catch (e: Exception) {
            LogHub.fail("FGS timeout: gagal stop faucet — ${e.message}")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** WakeLock partial — dipegang selama faucet aktif; dilepas saat standby. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flop:worker").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogHub.warn("wake-lock gagal: ${e.message}")
        }
    }

    /**
     * Temuan P2-12: wake lock konstan selama service hidup = drain baterai
     * pada standby berhari-hari. Dipanggil loop utama saat semua engine idle:
     * doze boleh menidurkan CPU — autorun/miner-watch dijadwalkan ulang oleh
     * loop (interval standby 30s) saat CPU bangun di maintenance window.
     */
    private fun releaseWakeLockQuietly() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
    }

    /** Loop pembaruan notifikasi progress (throttle 2 detik) + consumer event. */
    private fun startNotificationLoop() {
        if (notifUpdater?.isActive == true) return
        val app = application as FlopApp
        // Pemantau miner ikut hidup selama service: loop internal mengecek
        // settings.minerWatchEnabled tiap iterasi, jadi toggle UI langsung efektif.
        app.engine.minerWatch.start()
        notifUpdater = scope.launch {
            val engine = app.engine

            // (a) Collector hasil operasi manual → notifikasi per hasil baru.
            launch { collectManualResults() }

            // (a1) v1.5.2: collector log REALTIME — event penting (klaim OK,
            //      spend sukses, worker error) langsung jadi notifikasi
            //      walau app di background / layar mati. Filter + anti-spam:
            //      hanya tag OK/FAIL dengan teks ASET kunci; dedup 5 detik.
            launch { collectRealtimeLogs() }

            // (a2) v1.4: collector jurnal recovery — entri BARU berstatus
            //      failed/needs_review → notifikasi "perlu perhatian" (sekali
            //      per id; ID range ID_MANUAL+50..+99 tidak menimpa ID lain).
            launch { collectRecoveryJournal() }

            // (a3) v1.4: loop auto-recovery — tiap 5 menit, bila setting
            //      aktif, faucet tidak sedang RUNNING, dan recovery tidak
            //      sibuk: ulangi entri jurnal yang perlu tindak lanjut.
            //      v1.5.2: juga menghormati centang tugas "Recovery" —
            //      tugas itu dilepas centangnya = loop tidak menjalankan ulang.
            launch {
                while (isActive) {
                    delay(5 * 60_000L)
                    try {
                        val cfg = engine.settings.snapshot()
                        val faucetBusy = engine.faucet.status.value == FaucetEngine.Status.RUNNING
                        val recoveryBusy = engine.recovery.state.value.busy
                        if (cfg.autoRecoveryLoopEnabled && cfg.taskRecoveryEnabled &&
                            !faucetBusy && !recoveryBusy
                        ) {
                            // v1.11: lewat manualOps.runRecovery() supaya masuk
                            // mutex manual — tidak menyusup di sela task manual.
                            engine.manualOps.runRecovery()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogHub.fail("auto-recovery loop: ${e.message}")
                    }
                }
            }

            // (b) Notifikasi transisi miner KOSONG (bila minerNotifyOnFree aktif).
            launch {
                var prevFree = -1
                engine.minerWatch.status.collect { ws ->
                    val cfg = engine.settings.snapshot()
                    if (cfg.minerNotifyOnFree && cfg.notificationsEnabled &&
                        ws.freeCount > 0 && ws.freeCount != prevFree
                    ) {
                        prevFree = ws.freeCount
                        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(
                            Notifications.ID_STATUS + 10,
                            Notifications.statusNotification(
                                this@FlopWorkerService,
                                "Miner kosong terdeteksi",
                                "${ws.freeCount} miner siap dipakai — auto-spend: ${if (cfg.minerAutoSpend) "aktif" else "nonaktif"}"
                            )
                        )
                    }
                }
            }

            // (c) Event faucet: batch selesai → status (bila notifyBatchSummary
            //     aktif); kritis → critical (bila notifyCritical aktif). Keduanya
            //     tunduk master toggle notificationsEnabled (v1.7.1 — sebelumnya
            //     setting tersimpan tapi tidak pernah dibaca service).
            launch {
                for (ev in engine.faucet.events) {
                    // v1.7.1: baca setting aman — kegagalan baca DataStore tidak
                    // boleh mematikan collector event (fallback: kirim notifikasi).
                    val cfg = runCatching { engine.settings.snapshot() }.getOrNull()
                    when (ev) {
                        is FaucetEngine.Event.BatchDone -> {
                            if (cfg != null && (!cfg.notificationsEnabled || !cfg.notifyBatchSummary)) continue
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            val s = ev.summary
                            nm.notify(
                                Notifications.ID_STATUS,
                                Notifications.statusNotification(
                                    this@FlopWorkerService,
                                    "Batch ${s.batch} selesai",
                                    "ok=${s.ok} busy=${s.busy} cooldown=${s.cooldown} " +
                                        "pending=${s.pending} net=${s.net} fail=${s.fail} (%.0fs)".format(s.seconds)
                                )
                            )
                        }
                        is FaucetEngine.Event.Critical -> {
                            if (cfg != null && (!cfg.notificationsEnabled || !cfg.notifyCritical)) continue
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(
                                Notifications.ID_CRITICAL,
                                Notifications.criticalNotification(
                                    this@FlopWorkerService, "Worker bermasalah", ev.message
                                )
                            )
                        }
                        else -> {}
                    }
                }
            }

            // (d) Loop utama: perbarui notifikasi foreground — teks faucet +
            //     subtitle ringkasan engine lain; keluar hanya bila semua
            //     engine tidak aktif (atau pengguna menekan Stop).
            var cachedCfg: AppSettings.Snapshot? = null
            var cachedCfgAt = 0L
            var lastTitle = ""
            var lastText = ""
            var lastSub: String? = null
            var lastProc = -1
            var lastTotal = -1
            var lastStatus: FaucetEngine.Status? = null
            // v1.4.1 watchdog auto-restart: kemajuan NYATA = progress faucet
            // (processed/total/cycle) berubah — state dipegang WatchdogState
            // (logika murni, diuji WatchdogStateTest) dan hanya melihat
            // faucet; manual op / jurnal tidak relevan untuk macet-nya worker.
            // Grace period 10s: faucet.start() bersifat async (status masih
            // IDLE sesaat) — jangan keluar loop sebelum startup selesai.
            val loopStartedAt = System.currentTimeMillis()
            while (isActive) {
                val st = engine.faucet.status.value
                val manual = engine.manualOps.state.value
                val manualBusy = manual.busyKind != null
                val faucetActive = st == FaucetEngine.Status.RUNNING ||
                    st == FaucetEngine.Status.PAUSED ||
                    st == FaucetEngine.Status.STOPPING

                // snapshot setting di-cache 10 detik (hemat baca DataStore).
                val now = System.currentTimeMillis()
                if (cachedCfg == null || now - cachedCfgAt > 10_000L) {
                    cachedCfg = try {
                        engine.settings.snapshot()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null // setting tak terbaca: anggap engine lain nonaktif
                    }
                    cachedCfgAt = now
                }
                val cfg = cachedCfg

                // Kondisi keluar loop: faucet berhenti, manual ops tidak sibuk,
                // dan tidak ada engine lain aktif (autorun/miner-watch) —
                // kecuali pengguna menekan Stop (tetap menunggu manual selesai).
            // Grace period 10s hanya untuk startup (faucet.start() async);
            // Stop dari pengguna boleh keluar segera. Watchdog restart
            // (v1.4.1) menahan keluar: status faucet sementara STOPPING/
            // STOPPED saat auto-restart, jangan stopSelf di tengah proses.
            // v1.12.1 (P1-4): tambahan grace 5s sejak onStartCommand terakhir —
            // PAUSE/RESUME yang datang tepat saat engine idle tidak lagi membuat
            // service bunuh diri (pause menguap).
            if (!faucetActive && !manualBusy &&
                (userStopRequested || now - loopStartedAt > 10_000L) &&
                now - lastCommandAtMs > 5_000L &&
                !watchdog.isRestarting
            ) {
                    val mw = engine.minerWatch.status.value
                    val autorunOn = cfg?.autorun == true && app.autorun.status.value.running
                    val othersActive = autorunOn || mw.running
                    if (!othersActive || userStopRequested) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        break
                    }
                }

                // Subtitle ringkasan engine lain (mencerminkan SEMUA engine).
                val subParts = ArrayList<String>(2)
                if (cfg?.autorun == true && app.autorun.status.value.running) {
                    val ar = app.autorun.status.value
                    subParts += when {
                        ar.waitingForWallet -> "autorun menunggu wallet"
                        ar.cycle > 0 -> "autorun siklus ${ar.cycle}"
                        else -> "autorun aktif"
                    }
                }
                val ws = engine.minerWatch.status.value
                if (ws.running) {
                    subParts += "miner ${ws.freeCount} kosong"
                }
                val sub = subParts.joinToString(" • ").ifBlank { null }

                val p = engine.faucet.progress.value
                val proc = p?.processed ?: 0
                val total = p?.total ?: 0
                val title = "FLOP Airdrop Worker"
                val text = when {
                    !faucetActive && manualBusy ->
                        "Standby — operasi manual berjalan (${manual.busyKind})"
                    !faucetActive ->
                        "Standby — engine latar belakang aktif"
                    st == FaucetEngine.Status.PAUSED ->
                        "Dijeda — tap Resume di notifikasi"
                    else ->
                        "Proses $proc/$total wallet (cycle ${p?.cycle ?: 1})"
                }

                // Posting hanya bila ada perubahan (hindari spam di mode standby).
                val changed = title != lastTitle || text != lastText || sub != lastSub ||
                    proc != lastProc || total != lastTotal || st != lastStatus

                // v1.4.1 watchdog auto-restart: kemajuan NYATA faucet =
                // processed/total/cycle berubah. Bila macet >15 menit padahal
                // status RUNNING → notify; bila masih macet dan setting aktif →
                // restart faucet otomatis (checkpoint per wallet tetap aman);
                // maks 3 restart beruntun lalu give-up + notifikasi kritis.
                if (changed && (proc != lastProc || total != lastTotal)) {
                    watchdog.markProgress(now)
                }
                val wd = watchdog.evaluate(now, st == FaucetEngine.Status.RUNNING,
                    cfg?.watchdogAutoRestartEnabled ?: true)
                when (wd) {
                    WatchdogState.Action.NOTIFY -> {
                        LogHub.warn("watchdog: tanpa kemajuan ${watchdog.stuckMillis(now) / 60000} menit — status $st")
                        try {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(
                                Notifications.ID_STATUS + 11,
                                Notifications.statusNotification(
                                    this@FlopWorkerService,
                                    "Worker tampak macet",
                                    "Tidak ada kemajuan >15 menit — cek tab Logs untuk detail.",
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                    WatchdogState.Action.RESTART -> {
                        val n = watchdog.restartCount
                        LogHub.warn("watchdog: auto-restart faucet (percobaan $n/3) — worker macet ${watchdog.stuckMillis(now) / 60000} menit")
                        try {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(
                                Notifications.ID_STATUS + 11,
                                Notifications.statusNotification(
                                    this@FlopWorkerService,
                                    "Worker macet — restart otomatis",
                                    "Percobaan $n/3: menghidupkan ulang faucet (checkpoint aman).",
                                )
                            )
                        } catch (_: Exception) {
                        }
                        // Restart di korutin terpisah (non-blocking): stop → tunggu
                        // STOPPED (checkpoint tersimpan di NonCancellable) → start.
                        scope.launch {
                            try {
                                val f = engine.faucet
                                f.stop()
                                var waitedMs = 0L
                                while (f.status.value != FaucetEngine.Status.STOPPED &&
                                    waitedMs < 30_000L
                                ) {
                                    delay(500)
                                    waitedMs += 500
                                }
                                if (f.status.value == FaucetEngine.Status.STOPPED) {
                                    f.start()
                                    LogHub.info("watchdog: faucet di-restart otomatis (percobaan $n/3)")
                                } else {
                                    LogHub.fail("watchdog: faucet tidak berhenti setelah 30s — restart dibatalkan")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                LogHub.fail("watchdog restart: ${e.message}")
                            } finally {
                                watchdog.noteRestarted(System.currentTimeMillis())
                            }
                        }
                    }
                    WatchdogState.Action.GAVE_UP -> {
                        LogHub.fail("watchdog: 3× restart tanpa kemajuan — berhenti merestart, butuh cek manual")
                        try {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(
                                Notifications.ID_CRITICAL,
                                Notifications.criticalNotification(
                                    this@FlopWorkerService,
                                    "Worker macet — restart otomatis diberhentikan",
                                    "3 percobaan restart gagal memulihkan kemajuan. " +
                                        "Buka app untuk cek Logs/jaringan, lalu jalankan Start ulang.",
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                    WatchdogState.Action.NONE -> {}
                }
                if (now - lastNotifMs > 2000 && changed) {
                    lastNotifMs = now
                    lastTitle = title; lastText = text; lastSub = sub
                    lastProc = proc; lastTotal = total; lastStatus = st
                    val n = Notifications.progressNotification(
                        this@FlopWorkerService, title, text, proc, total, st, sub
                    )
                    startFgsTyped(Notifications.ID_PROGRESS, n)
                }

                // v1.12.1 (P2-11/12): loop 2 detik selamanya + wake lock konstan
                // = drain baterai pada standby berhari-hari. Interval adaptif:
                // cepat saat RUNNING (respon notifikasi), lambat saat standby.
                // runPausePollSec (AppSettings, milik R3 — hanya getter): frekuensi
                // polling saat dijeda; sebelumnya dead (tidak pernah dibaca service).
                // Wake lock hanya dipegang saat faucet benar-benar aktif; saat
                // standby dilepas supaya doze bisa menidurkan CPU.
                val pausePollMs = (cachedCfg?.runPausePollSec ?: 2).coerceAtLeast(1) * 1000L
                val activeInterval = if (st == FaucetEngine.Status.PAUSED) pausePollMs else 2_000L
                if (faucetActive || manualBusy) acquireWakeLock()
                else releaseWakeLockQuietly()
                delay(if (faucetActive || manualBusy) activeInterval else 30_000L)
            }
        }
    }

    /**
     * v1.5.2: collector log REALTIME — LogHub diberi SharedFlow; entri baru
     * yang cocok filter penting (klaim OK / spend OK / klaim gagal / worker
     * error / auto-restart) langsung diposting sebagai notifikasi, sehingga
     * proses background terlihat berjalan terus walau layar mati.
     *
     * Anti-spam: satu notifikasi per (kategori) per 5 detik; kategori diambil
     * dari kata kunci pesan. Tidak menimpa ID lain (range ID_MANUAL+60..+69).
     */
    private suspend fun collectRealtimeLogs() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val lastByCat = HashMap<String, Long>()
        LogHub.events.collect { e ->
            // v1.7.1: master toggle notifikasi dihormati — matikan = tidak ada
            // notifikasi realtime sama sekali.
            if (!(application as FlopApp).engine.settings.snapshot().notificationsEnabled) {
                return@collect
            }
            val cat = when {
                e.message.contains("klaim OK") -> "claim_ok"
                e.message.contains("sesi OK") || e.message.contains("auto-drain OK") -> "spend_ok"
                e.message.contains("klaim gagal") -> "claim_fail"
                e.message.contains("worker error") || e.message.contains("worker crash") -> "worker_error"
                e.message.contains("auto-restart") -> "restart"
                e.message.contains("refill") && e.tag == LogHub.Tag.OK -> "refill_ok"
                e.message.contains("transfer OK") -> "transfer_ok"
                else -> return@collect
            }
            val now = System.currentTimeMillis()
            if (now - (lastByCat[cat] ?: 0L) < 5_000L) return@collect
            lastByCat[cat] = now
            val title = when (cat) {
                "claim_ok" -> "Klaim faucet berhasil"
                "spend_ok" -> "Belanja FLOP sukses"
                "claim_fail" -> "Klaim gagal"
                "worker_error" -> "Worker error — otomatis lanjut"
                "restart" -> "Worker auto-restart"
                "refill_ok" -> "Refill berhasil"
                else -> "Transfer FLOP sukses"
            }
            val id = Notifications.ID_MANUAL + 60 + (cat.hashCode().mod(10))
            // v1.17.2: notifikasi rutin realtime kini SILENT (channel LOW) —
            // keluhan "menabrak notification bar": deretan notifikasi bersuara
            // tiap beberapa detik saat worker aktif terasa mengganggu.
            nm.notify(id, Notifications.silentStatusNotification(this@FlopWorkerService, title, e.message))
        }
    }

    /**
     * Collector state ManualOps: tiap OpResult BARU (atMs lebih besar dari
     * terakhir yang sudah dinotifikasi per kind) → notifikasi hasil
     * (channel STATUS bila sukses, CRITICAL bila gagal). History yang sudah
     * ada saat collector mulai ditandai "sudah dilihat" supaya restart
     * service tidak menampilkan ulang hasil lama (anti spam).
     */
    private suspend fun collectManualResults() {
        val app = application as FlopApp
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val lastSeen = HashMap<String, Long>()
        var initialized = false
        app.engine.manualOps.state.collect { st ->
            if (!initialized) {
                // baseline: anggap semua history saat ini sudah dinotifikasi
                st.history.forEach { lastSeen[it.kind] = maxOf(lastSeen[it.kind] ?: 0L, it.atMs) }
                initialized = true
                return@collect
            }
            // v1.7.1: hasil sukses butuh notificationsEnabled+notifyBatchSummary;
            // hasil gagal butuh notificationsEnabled+notifyCritical (selaras
            // dengan makna channel STATUS/CRITICAL di NotificationsPane).
            val cfg = app.engine.settings.snapshot()
            for (r in st.history) {
                if (r.atMs > (lastSeen[r.kind] ?: 0L)) {
                    if (!cfg.notificationsEnabled) continue
                    if (r.ok && !cfg.notifyBatchSummary) continue
                    if (!r.ok && !cfg.notifyCritical) continue
                    lastSeen[r.kind] = r.atMs
                    nm.notify(
                        Notifications.ID_MANUAL + manualNotifCounter.getAndIncrement() % 50,
                        Notifications.manualResultNotification(
                            this, r.kind, r.ok, r.message, r.txHash
                        )
                    )
                }
            }
        }
    }

    /**
     * v1.4: collector jurnal recovery — entri BARU berstatus failed /
     * needs_review → notifikasi "kirim/transfer perlu perhatian" (sekali per id,
     * anti-spam; contentIntent membuka app seperti notifikasi manual lain).
     */
    private suspend fun collectRecoveryJournal() {
        val app = application as FlopApp
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val seen = HashSet<Long>()
        var initialized = false
        app.engine.spendJournal.entries.collect { list ->
            if (!initialized) {
                // baseline: jurnal yang sudah ada saat collector mulai tidak
                // dinotifikasi ulang (restart service tidak spam hasil lama).
                seen += list.map { it.id }
                initialized = true
                return@collect
            }
            // v1.7.1: notifikasi jurnal tunduk master toggle + channel ringkasan.
            // v1.12.1 (P2-16-notif-ID): rentang dipecah — jurnal +50..+59,
            // realtime log +60..+69 (dulu jurnal +50..+99 menimpa realtime).
            val cfg = app.engine.settings.snapshot()
            if (!cfg.notificationsEnabled || !cfg.notifyBatchSummary) return@collect
            for (e in list) {
                if (e.id in seen) continue
                if (e.status == SpendJournal.STATUS_FAILED || e.status == SpendJournal.STATUS_NEEDS_REVIEW) {
                    seen += e.id
                    nm.notify(
                        Notifications.ID_MANUAL + 50 + (e.id % 10).toInt(),
                        Notifications.statusNotification(
                            this,
                            // v1.17.5: isi jurnal = transfer (kirim FLOP ke dest) —
                            // judul tidak boleh memakai kata "Belanja".
                            "Kirim / Transfer perlu perhatian",
                            "#${e.id} ${"%.4f".format(e.amountFlop)} FLOP → ${e.dest.take(8)}… " +
                                "(${e.status}) — ketuk untuk buka app",
                        )
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        val app = application as? FlopApp
        app?.engine?.faucet?.stop()
        // minerWatch / autorun / manualOps TIDAK di-stop: engine berjalan di
        // scope app (FlopEngine/FlopApp) dan tetap hidup selama proses app.
        notifUpdater?.cancel()
        // v1.4: lepas wake-lock (guard isHeld — service bisa di-destroy
        // sebelum promoteForeground sempat jalan). v1.12.1: wake lock juga
        // dilepas adaptif saat standby oleh loop utama (P2-12).
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // v1.4 hardening: task dihapus dari recents → pastikan worker tetap
        // hidup sebagai foreground service (START_STICKY; service ini tidak
        // berhenti saat task dihapus, dan sistem akan merestart bila dibunuh).
        LogHub.info("task dihapus — worker tetap berjalan di foreground service")
        super.onTaskRemoved(rootIntent)
    }
}
