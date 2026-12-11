package com.flop.airdrop.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.flop.airdrop.FlopApp
import com.flop.airdrop.R
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.ui.MainActivity

/**
 * Builder notifikasi — 3 channel (progress/status/critical), progress determinate,
 * action Stop/Pause/Resume, PendingIntent ke MainActivity (spec 07 §6).
 */
object Notifications {
    const val ID_PROGRESS = 1001
    const val ID_STATUS = 1002
    const val ID_CRITICAL = 1003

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

    /** Notifikasi foreground progress (determinate, silent, dengan action). */
    fun progressNotification(
        context: Context,
        title: String,
        text: String,
        processed: Int,
        total: Int,
        status: FaucetEngine.Status,
    ): Notification {
        val b = NotificationCompat.Builder(context, FlopApp.CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setWhen(System.currentTimeMillis())
            .setContentIntent(contentIntent(context))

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
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()

    /** Notifikasi kritis (crash, worker berhenti, error beruntun). */
    fun criticalNotification(context: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(context, FlopApp.CHANNEL_CRITICAL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(context))
            .build()
}
