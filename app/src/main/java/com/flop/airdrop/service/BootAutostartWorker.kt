package com.flop.airdrop.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.launch

/**
 * v1.12.1 (temuan P0-2 + P1-8): seluruh logika autostart boot dipindah dari
 * BootReceiver (goAsync+Thread+runBlocking, rawan ANR 10 detik) ke sini.
 *
 * Mekanisme: WorkManager expedited. Sistem menjadwalkan job dengan
 * temporary-allowlist saat job dieksekusi, sehingga startForegroundService
 * dari dalam worker diizinkan walau app di background (bandingkan: dari
 * BroadcastReceiver langsung, Android 12+ menolak MY_PACKAGE_REPLACED dan
 * Android 15 melarang tipe tertentu dari BOOT_COMPLETED — kini specialUse,
 * tidak termasuk daftar tipe yang diblokir).
 *
 * CoroutineWorker: body sudah suspend — settings.snapshot() dipanggil
 * non-blocking (bukan runBlocking). Bila start FGS tetap ditolak (kasus
 * ekstrem OEM), worker tidak crash: engines tetap dihidupkan dan start
 * berikutnya dari UI akan membangunkan FGS.
 */
class BootAutostartWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? FlopApp ?: return Result.failure()
        return runAutostart(app)
    }

    companion object {
        private const val UNIQUE_NAME = "boot_flop_autostart"

        /** Enqueue expedited dari BootReceiver (sub-detik). */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.KEEP, // boot ganda / BOOT+QUICKBOOT: jangan dobel
                OneTimeWorkRequestBuilder<BootAutostartWorker>()
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
            )
        }

        /**
         * Fallback bila WorkManager tidak tersedia (defensive, seharusnya
         * tidak pernah — initializer default aktif kembali di manifest).
         * Jalankan logika di scope engine (bukan main, bukan goAsync).
         */
        fun runInline(app: FlopApp) {
            app.engine.scope.launch { runAutostart(app) }
        }

        private suspend fun runAutostart(app: FlopApp): Result {
            // snapshot() suspend — tidak memblokir dispatcher (beda dengan
            // runBlocking versi lama di thread receiver).
            val cfg = app.engine.settings.snapshot()
            if (cfg.autoStartOnBoot) {
                val rs = app.engine.store.loadRunState()
                if (rs.status == "running" || rs.status == "paused" || cfg.autoResume) {
                    LogHub.info("boot: auto-resume worker (status=${rs.status})")
                    // start() service juga memicu minerWatch.start() di loop
                    // notifikasi; start di bawah hanya untuk kepastian
                    // (semua start idempotent).
                    try {
                        FlopWorkerService.start(app)
                    } catch (e: IllegalStateException) {
                        // ForegroundServiceStartNotAllowedException adalah
                        // subclass IllegalStateException — ditangkap tanpa
                        // crash; engines tetap hidup di bawah.
                        LogHub.warn("boot: startForegroundService ditolak (${e.message})")
                    }
                }
            }
            // AUTORUN (config #2): orkestrator jalan lagi setelah reboot bila
            // diaktifkan; loop internal menunggu wallet. (Idempotent —
            // FlopApp.onCreate juga memanggil start; guard engine internal.)
            if (cfg.autorun) {
                LogHub.info("boot: AUTORUN aktif — start orkestrator")
                app.autorun.start()
            }
            // MINER-WATCH: pemantau miner juga harus hidup setelah reboot bila
            // setting aktif (start idempotent — aman dipanggil dobel).
            if (cfg.minerWatchEnabled || cfg.autoMinerWatch) {
                LogHub.info("boot: miner-watch aktif — start pemantau")
                app.engine.minerWatch.start()
            }
            // Tidak perlu retry: semua engine start idempotent, dan start FGS
            // yang ditolak akan dibangunkan lagi dari UI/berikutnya.
            return Result.success()
        }
    }
}
