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

    /** Timestamp kemajuan terakhir (faucet progress / manual op / recovery). */
    @Volatile private var lastProgressMs = 0L

    /** True setelah pengguna menekan Stop — boleh keluar walau engine lain aktif. */
    @Volatile private var userStopRequested = false

    /** Counter ID notifikasi manual (ID_MANUAL + 0..49, tidak menimpa ID lain). */
    private val manualNotifCounter = AtomicInteger(0)

    companion object {
        const val ACTION_START = "com.flop.airdrop.action.START"
        const val ACTION_PAUSE = "com.flop.airdrop.action.PAUSE"
        const val ACTION_RESUME = "com.flop.airdrop.action.RESUME"
        const val ACTION_STOP = "com.flop.airdrop.action.STOP"

        fun start(context: Context) {
            val i = Intent(context, FlopWorkerService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, FlopWorkerService::class.java).setAction(ACTION_STOP)
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as FlopApp
        when (intent?.action) {
            ACTION_START -> {
                userStopRequested = false
                promoteForeground()
                app.engine.faucet.start()
                startNotificationLoop()
            }
            ACTION_PAUSE -> {
                app.engine.faucet.pause()
                startNotificationLoop() // pastikan loop hidup (service baru dibuat ulang)
            }
            ACTION_RESUME -> {
                userStopRequested = false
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

    /** startForeground dengan tipe dataSync (wajib segera setelah startForegroundService). */
    private fun promoteForeground() {
        acquireWakeLock()
        val n = Notifications.progressNotification(
            this, "FLOP Airdrop", "Menyiapkan worker…", 0, 0,
            FaucetEngine.Status.RUNNING
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(Notifications.ID_PROGRESS, n)
        }
    }

    /** WakeLock partial tanpa timer — dilepas di onDestroy. */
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

            // (a2) v1.4: collector jurnal recovery — entri BARU berstatus
            //      failed/needs_review → notifikasi "perlu perhatian" (sekali
            //      per id; ID range ID_MANUAL+50..+99 tidak menimpa ID lain).
            launch { collectRecoveryJournal() }

            // (a3) v1.4: loop auto-recovery — tiap 5 menit, bila setting
            //      aktif, faucet tidak sedang RUNNING, dan recovery tidak
            //      sibuk: ulangi entri jurnal yang perlu tindak lanjut.
            launch {
                while (isActive) {
                    delay(5 * 60_000L)
                    try {
                        val cfg = engine.settings.snapshot()
                        val faucetBusy = engine.faucet.status.value == FaucetEngine.Status.RUNNING
                        val recoveryBusy = engine.recovery.state.value.busy
                        if (cfg.autoRecoveryLoopEnabled && !faucetBusy && !recoveryBusy) {
                            val n = engine.recovery.retryAllPending(5)
                            if (n > 0) lastProgressMs = System.currentTimeMillis()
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
                    if (cfg.minerNotifyOnFree && ws.freeCount > 0 && ws.freeCount != prevFree) {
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

            // (c) Event faucet: batch selesai → status; kritis → critical.
            launch {
                for (ev in engine.faucet.events) {
                    when (ev) {
                        is FaucetEngine.Event.BatchDone -> {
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
            // v1.4 watchdog: kemajuan = progress faucet berubah / manual op
            // baru / entri jurnal baru. Bila >15 menit tanpa kemajuan padahal
            // faucet harusnya aktif → log + notif ringan (sekali per episode).
            if (lastProgressMs == 0L) lastProgressMs = System.currentTimeMillis()
            var watchdogFired = false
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
                // Stop dari pengguna boleh keluar segera.
                if (!faucetActive && !manualBusy &&
                    (userStopRequested || now - loopStartedAt > 10_000L)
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
                if (changed) {
                    lastProgressMs = System.currentTimeMillis()
                    watchdogFired = false
                }
                if (!watchdogFired && now - lastProgressMs > 15 * 60_000L &&
                    st == FaucetEngine.Status.RUNNING
                ) {
                    watchdogFired = true
                    LogHub.warn("watchdog: tanpa kemajuan ${(now - lastProgressMs) / 60000} menit — status $st")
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
                if (now - lastNotifMs > 2000 && changed) {
                    lastNotifMs = now
                    lastTitle = title; lastText = text; lastSub = sub
                    lastProc = proc; lastTotal = total; lastStatus = st
                    val n = Notifications.progressNotification(
                        this@FlopWorkerService, title, text, proc, total, st, sub
                    )
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(
                            Notifications.ID_PROGRESS, n,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        )
                    } else {
                        startForeground(Notifications.ID_PROGRESS, n)
                    }
                }
                delay(2000)
            }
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
            for (r in st.history) {
                if (r.atMs > (lastSeen[r.kind] ?: 0L)) {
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
     * needs_review → notifikasi "belanja perlu perhatian" (sekali per id,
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
            for (e in list) {
                if (e.id in seen) continue
                if (e.status == SpendJournal.STATUS_FAILED || e.status == SpendJournal.STATUS_NEEDS_REVIEW) {
                    seen += e.id
                    lastProgressMs = System.currentTimeMillis()
                    nm.notify(
                        Notifications.ID_MANUAL + 50 + (e.id % 50).toInt(),
                        Notifications.statusNotification(
                            this,
                            "Belanja perlu perhatian",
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
        // sebelum promoteForeground sempat jalan).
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
