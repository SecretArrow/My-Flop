package com.flop.airdrop.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.LogHub

/**
 * Boot receiver (v1.12.1 rewrite — temuan P0-2 + P1-8 + P2-9):
 *
 * VERSI LAMA (audit 04-android):
 *  - `FlopWorkerService.start(context)` TANPA try/catch — di Android 12+
 *    startForegroundService dari background (MY_PACKAGE_REPLACED bukan
 *    exemption; Android 15 melarang dataSync dari BOOT_COMPLETED) melempar
 *    ForegroundServiceStartNotAllowedException (IllegalStateException) →
 *    crash sesaat setelah boot/update.
 *  - goAsync() + raw Thread + runBlocking { settings.snapshot() } — receiver
 *    hanya diberi ~10 detik; DataStore cold-read di proses baru saat boot
 *    (momen paling sibuk) bisa melebihi itu → ANR broadcast / proses dibunuh
 *    sebelum pending.finish(); tanpa fallback.
 *
 * VERSI BARU:
 *  - onReceive HANYA memfilter action lalu enqueue WorkManager (sub-detik,
 *    tanpa goAsync/Thread/runBlocking). Filter diperluas: QUICKBOOT_POWERON
 *    (AOSP "android.intent.action." + HTC "com.htc.intent.action.") supaya
 *    reboot cepat juga memicu autostart (P2-9; LOCKED_BOOT_COMPLETED
 *    sengaja tidak — hanya berguna dengan directBootAware).
 *  - Seluruh logika lama dipindah ke [BootAutostartWorker] (CoroutineWorker):
 *    snapshot() dipanggil sebagai suspend (non-blocking), start FGS dibungkus
 *    try/catch — WorkManager expedited memberi jendela temporary-allowlist
 *    saat job berjalan sehingga start FGS diizinkan; bila tetap ditolak,
 *    worker mencatatnya dan engines (autorun/minerWatch) tetap dihidupkan.
 *  - Constraint NetworkType.CONNECTED: saat belum ada jaringan setelah boot,
 *    job menunggu (aman untuk FGS start + snapshot).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        // QUICKBOOT: string literal — bukan konstanta publik SDK
        // (android.intent.action.QUICKBOOT_POWERON dipakai AOSP/HTC/Xiaomi).
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) return

        val app = context.applicationContext as? FlopApp ?: return
        // enqueue sub-detik; jangan tahan receiver (tidak ada goAsync).
        try {
            BootAutostartWorker.enqueue(context)
        } catch (e: Exception) {
            // WorkManager belum initialize (seharusnya tidak terjadi —
            // initializer default aktif kembali di manifest) — fallback ke
            // jalur lama inline supaya autostart tidak hilang sama sekali.
            LogHub.warn("boot: WorkManager tidak tersedia (${e.message}) — jalur sinkron")
            BootAutostartWorker.runInline(app)
        }
    }
}
