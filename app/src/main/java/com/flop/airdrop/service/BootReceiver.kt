package com.flop.airdrop.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flop.airdrop.FlopApp
import com.flop.airdrop.engine.LogHub

/**
 * Boot receiver: auto-resume worker setelah reboot / app update bila
 * pengaturan autoStartOnBoot aktif dan status sebelumnya running/paused.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val app = context.applicationContext as? FlopApp ?: return
        // cek async tanpa memblokir receiver
        goAsync().let { pending ->
            Thread {
                try {
                    val cfg = kotlinx.coroutines.runBlocking { app.engine.settings.snapshot() }
                    if (cfg.autoStartOnBoot) {
                        val rs = app.engine.store.loadRunState()
                        if (rs.status == "running" || rs.status == "paused" || cfg.autoResume) {
                            LogHub.info("boot: auto-resume worker (status=${rs.status})")
                            // start() service juga memicu minerWatch.start() di
                            // loop notifikasi; tambahan eksplisit di bawah hanya
                            // untuk kepastian (start idempotent).
                            FlopWorkerService.start(context)
                        }
                    }
                    // AUTORUN (config #2): orkestrator jalan lagi setelah
                    // reboot bila diaktifkan; loop internal menunggu wallet.
                    // (Juga sudah auto-start di FlopApp.onCreate — idempotent.)
                    if (cfg.autorun) {
                        LogHub.info("boot: AUTORUN aktif — start orkestrator")
                        app.autorun.start()
                    }
                    // MINER-WATCH: pemantau miner juga harus hidup setelah
                    // reboot bila setting aktif (sebelumnya hanya bergantung
                    // pada FlopApp.onCreate; start di sini idempotent sehingga
                    // aman dipanggil dobel).
                    if (cfg.minerWatchEnabled || cfg.autoMinerWatch) {
                        LogHub.info("boot: miner-watch aktif — start pemantau")
                        app.engine.minerWatch.start()
                    }
                } finally {
                    pending.finish()
                }
            }.start()
        }
    }
}
