package com.flop.airdrop.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service — menjaga worker hidup di latar belakang (dataSync).
 * Kontrol: start/pause/resume/stop via Intent action; notifikasi progress
 * diperbarui tiap event engine (throttle 2s), notifikasi status/critical
 * via NotificationManager. Boot receiver auto-resume bila setting aktif.
 */
class FlopWorkerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var notifUpdater: Job? = null
    private var lastNotifMs = 0L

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
                promoteForeground()
                app.engine.faucet.start()
                startNotificationLoop()
            }
            ACTION_PAUSE -> app.engine.faucet.pause()
            ACTION_RESUME -> {
                promoteForeground()
                app.engine.faucet.resume()
            }
            ACTION_STOP -> {
                app.engine.faucet.stop()
                scope.launch {
                    delay(1500) // beri waktu checkpoint
                    stopSelf()
                }
            }
            else -> {
                // start tanpa action: pastikan foreground + worker jalan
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

    /** Loop pembaruan notifikasi progress (throttle 2 detik) + consumer event. */
    private fun startNotificationLoop() {
        if (notifUpdater?.isActive == true) return
        val app = application as FlopApp
        // Pemantau miner ikut hidup selama service: loop internal mengecek
        // settings.minerWatchEnabled tiap iterasi, jadi toggle UI langsung efektif.
        app.engine.minerWatch.start()
        notifUpdater = scope.launch {
            val engine = app.engine
            // Notifikasi transisi miner KOSONG (bila minerNotifyOnFree aktif).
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
            launch {
                for (ev in engine.faucet.events) {
                    when (ev) {
                        is FaucetEngine.Event.BatchDone -> {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            if (engine.settings.snapshot().let { true }) {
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
            while (isActive) {
                val st = engine.faucet.status.value
                if (st == FaucetEngine.Status.STOPPED || st == FaucetEngine.Status.IDLE) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastNotifMs > 2000) {
                    lastNotifMs = now
                    val p = engine.faucet.progress.value
                    val n = Notifications.progressNotification(
                        this@FlopWorkerService,
                        "FLOP Airdrop Worker",
                        when (st) {
                            FaucetEngine.Status.PAUSED -> "Dijeda — tap Resume di notifikasi"
                            else -> "Proses ${p?.processed ?: 0}/${p?.total ?: 0} wallet (cycle ${p?.cycle ?: 1})"
                        },
                        p?.processed ?: 0, p?.total ?: 0, st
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

    override fun onDestroy() {
        val app = application as? FlopApp
        app?.engine?.faucet?.stop()
        // minerWatch TIDAK di-stop: pemantau miner kontinu tetap hidup
        // selama proses app (scope internal sendiri; cek setting tiap loop).
        notifUpdater?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Worker tetap jalan sebagai foreground service; hanya log.
        LogHub.info("task dihapus — worker tetap berjalan di foreground service")
        super.onTaskRemoved(rootIntent)
    }
}
