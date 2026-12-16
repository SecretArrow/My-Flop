package com.flop.airdrop.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.flop.airdrop.FlopApp
import com.flop.airdrop.R
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.ui.MainActivity

/**
 * Builder notifikasi — 3 channel (progress/status/critical), progress determinate,
 * action Stop/Pause/Resume, PendingIntent ke MainActivity (spec 07 §6).
 *
 * Tambahan: [manualResultNotification] untuk hasil operasi manual (faucet /
 * belanja / refill / refresh saldo) — channel STATUS bila sukses, CRITICAL
 * bila gagal; [ensurePermission] untuk runtime permission Android 13+.
 */
object Notifications {
    const val ID_PROGRESS = 1001
    const val ID_STATUS = 1002
    const val ID_CRITICAL = 1003

    /** Basis ID notifikasi hasil operasi manual — service menambah counter 0..49. */
    const val ID_MANUAL = 1100

    /** Request code runtime permission POST_NOTIFICATIONS (dipakai [ensurePermission]). */
    private const val REQ_POST_NOTIFICATIONS = 4001

    /**
     * Pastikan permission notifikasi diberikan (runtime, Android 13+).
     * Panggil dari Activity (mis. onCreate) — aman dipanggil berkali-kali:
     * no-op bila sudah granted atau SDK < 33.
     */
    fun ensurePermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(
            activity, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQ_POST_NOTIFICATIONS,
        )
    }

    fun contentIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun actionIntent(context: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            context, code,
            Intent(context, FlopWorkerService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * Notifikasi foreground progress (determinate, silent, dengan action).
     * [subText] opsional: subtitle ringkasan engine latar belakang (autorun,
     * miner-watch) supaya status bar mencerminkan SEMUA engine, bukan faucet saja.
     */
    fun progressNotification(
        context: Context,
        title: String,
        text: String,
        processed: Int,
        total: Int,
        status: FaucetEngine.Status,
        subText: String? = null,
    ): Notification {
        val b = NotificationCompat.Builder(context, FlopApp.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_flop)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setWhen(System.currentTimeMillis())
            .setContentIntent(contentIntent(context))

        subText?.takeIf { it.isNotBlank() }?.let { b.setSubText(it) }

        if (total > 0) {
            b.setProgress(total, processed, false)
        } else {
            b.setProgress(0, 0, true)
        }

        when (status) {
            FaucetEngine.Status.RUNNING ->
                b.addAction(
                    0, context.getString(R.string.notif_action_pause),
                    actionIntent(context, FlopWorkerService.ACTION_PAUSE, 11)
                )
            FaucetEngine.Status.PAUSED ->
                b.addAction(
                    0, context.getString(R.string.notif_action_resume),
                    actionIntent(context, FlopWorkerService.ACTION_RESUME, 12)
                )
            else -> {}
        }
        b.addAction(
            0, context.getString(R.string.notif_action_stop),
            actionIntent(context, FlopWorkerService.ACTION_STOP, 10)
        )
        return b.build()
    }

    /** Notifikasi hasil (batch summary / wallet done) — channel status. */
    fun statusNotification(context: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(context, FlopApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_flop)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

    /**
     * v1.17.2: notifikasi RUTIN realtime (klaim OK / spend OK / refill /
     * transfer dari collector log worker) — channel PROGRESS yang silent
     * (IMPORTANCE_LOW, tanpa bunyi/heads-up). Sebelumnya memakai CHANNEL_STATUS
     * (DEFAULT, bersuara) sehingga saat faucet aktif deretan notifikasi
     * berbunyi tiap beberapa detik terasa "mengganggu notification bar"
     * (keluhan pengguna). Operasi manual (tombol user) tetap CHANNEL_STATUS.
     */
    fun silentStatusNotification(context: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(context, FlopApp.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_flop)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

    /** Notifikasi kritis (crash, worker berhenti, error beruntun). */
    fun criticalNotification(context: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(context, FlopApp.CHANNEL_CRITICAL)
            .setSmallIcon(R.drawable.ic_stat_flop_err)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

    /** Judul notifikasi per jenis operasi manual (kind ManualOps.OpResult).
     *  v1.17.5: kind "spend" = kirim/transfer FLOP antar wallet — BUKAN
     *  belanja (belanja = membeli sesi agent dari miner). */
    private fun manualTitle(kind: String): String = when (kind) {
        "faucet" -> "Faucet"
        "spend" -> "Kirim / Transfer FLOP"
        "refill" -> "Refill"
        "balances" -> "Refresh Saldo"
        else -> kind.replaceFirstChar { it.uppercase() }
    }

    /** Tx hash pendek biar muat di notifikasi: awal…akhir (panjang penuh bila sudah pendek). */
    private fun shortTx(txHash: String?): String? =
        txHash?.takeIf { it.isNotBlank() }?.let {
            if (it.length > 14) "${it.take(6)}…${it.takeLast(4)}" else it
        }

    /**
     * Notifikasi hasil SATU operasi manual (faucet/spend/refill/balances):
     * channel STATUS bila sukses, channel CRITICAL bila gagal.
     * Text = message + tx hash pendek bila ada.
     */
    fun manualResultNotification(
        context: Context,
        kind: String,
        ok: Boolean,
        message: String,
        txHash: String?,
    ): Notification {
        val title = manualTitle(kind)
        val tx = shortTx(txHash)
        val text = if (tx != null) "$message (tx $tx)" else message
        return if (ok) statusNotification(context, title, text)
        else criticalNotification(context, title, text)
    }

    /** Alias transfer/spend — notifikasi sukses/gagal belanja atau transfer FLOP. */
    fun transferNotification(
        context: Context,
        ok: Boolean,
        message: String,
        txHash: String?,
    ): Notification = manualResultNotification(context, "spend", ok, message, txHash)
}
