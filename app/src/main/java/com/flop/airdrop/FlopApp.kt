package com.flop.airdrop

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.engine.AutorunEngine
import com.flop.airdrop.engine.FlopEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class FlopApp : Application() {

    lateinit var settings: AppSettings
        private set
    lateinit var store: JsonStore
        private set
    lateinit var engine: FlopEngine
        private set

    /** AUTORUN (config #2): dibangun SETELAH semua engine lain (butuh
     *  faucet/agent/minerWatch dari FlopEngine). v1.6.0: kirim juga
     *  engine recovery supaya fase recovery state-driven jalan tiap siklus.
     *  v1.11: kirim manualOps — autorun SKIP siklusnya bila ada operasi
     *  manual/task-manual yang sedang berjalan (busyKind != null). */
    val autorun: AutorunEngine by lazy {
        AutorunEngine(
            app = this,
            settings = engine.settings,
            store = engine.store,
            walletManager = engine.walletManager,
            network = engine.network,
            faucetEngine = engine.faucet,
            agent = engine.agent,
            minerWatch = engine.minerWatch,
            scope = engine.scope,
            ipGuard = engine.ipGuard,
            airplane = engine.airplane,
            recovery = engine.recovery,
            manualOps = engine.manualOps,
        ).also { engine.orchestrator.autorun = it }
    }

    /** CHAT AI (v1.12): hoisted ke app-level — instance sebelumnya dibuat
     *  ulang lewat remember { AiOrchestrator(...) } di AiChatScreen sehingga
     *  riwayat percakapan hilang setiap pindah tab (popUpTo dispose composable).
     *  Lazy: tidak dibangun bila user tidak pernah membuka tab AI. */
    val aiOrchestrator: com.flop.airdrop.ai.AiOrchestrator by lazy {
        val e = engine
        com.flop.airdrop.ai.AiOrchestrator(
            settings = e.settings,
            engine = e,
            registry = com.flop.airdrop.ai.AiActionRegistry(e, e.settings),
            scope = e.scope,
            keyRing = aiKeyRing,
            modelPolicy = aiModelPolicy,
            watchdogReport = { flopWatchdog.state.value.lastReport },
        )
    }

    /**
     * v1.14.4 (MULTI-TASKING AI): manajer sesi chat paralel — tiap sesi
     * memegang AiOrchestrator sendiri dengan scope coroutine sendiri, jadi
     * beberapa permintaan AI bisa berjalan BERSAMAAN (sesi A tidak memblokir
     * sesi B). Lazy: dibangun saat tab AI pertama dibuka; sesi default
     * ("Sesi 1") dibuat otomatis di init manager.
     */
    val aiSessions: com.flop.airdrop.ai.AiSessionManager by lazy {
        val e = engine
        // v1.14.4 (fix CI): factory WAJIB named argument — trailing lambda
        // akan terikat ke parameter TERAKHIR constructor (clock), bukan ke
        // orchestratorFactory, sehingga inferensi type gagal total.
        com.flop.airdrop.ai.AiSessionManager(scope = e.scope, orchestratorFactory = { _, sessionScope ->
            com.flop.airdrop.ai.AiOrchestrator(
                settings = e.settings,
                engine = e,
                registry = com.flop.airdrop.ai.AiActionRegistry(e, e.settings),
                scope = sessionScope,
                keyRing = aiKeyRing,
                modelPolicy = aiModelPolicy,
                watchdogReport = { flopWatchdog.state.value.lastReport },
            )
        })
    }

    // ===== v1.18: MULTI-KEY OPENROUTER + MODEL POLICY =====

    /** Ring multi-key OpenRouter — satu instance app-level (state rotasi). */
    val aiKeyRing: com.flop.airdrop.ai.OpenRouterKeyRing by lazy {
        com.flop.airdrop.ai.OpenRouterKeyRing(settings = engine.settings)
    }

    /** Policy model (manual/always_free/favorites) + fallback berantai. */
    val aiModelPolicy: com.flop.airdrop.ai.AiModelPolicy by lazy {
        com.flop.airdrop.ai.AiModelPolicy()
    }

    /**
     * AiScheduler (v1.18, ASISTEN REALTIME): tugas AI terjadwal berjalan
     * paralel tanpa menunggu user membuka tab AI. Runner: kirim prompt ke
     * sesi AI khusus bertitik "⏰ <nama>" lalu tunggu hasil ringkas.
     */
    val aiScheduler: com.flop.airdrop.ai.AiScheduler by lazy {
        val e = engine
        com.flop.airdrop.ai.AiScheduler(
            settings = e.settings,
            scope = e.scope,
            runner = { task ->
                runScheduledTask(task)
            },
            onTaskResult = { task, result ->
                // Notifikasi ringkas (channel status) supaya user tahu
                // asisten bekerja di latar belakang.
                try {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager
                    nm.notify(
                        4101,
                        com.flop.airdrop.service.Notifications.statusNotification(
                            this,
                            "⏰ ${task.name}",
                            result.lineSequence().firstOrNull()?.take(120) ?: "selesai",
                        ),
                    )
                } catch (err: Exception) {
                    com.flop.airdrop.engine.LogHub.warn("AiScheduler notif gagal: ${err.message}")
                }
            },
        )
    }

    /**
     * FlopWatchdog (v1.18): pantau SDK/CLI/runtime Flop Labs. Temuan →
     * notifikasi kritis + (bila AI aktif) dikirim ke sesi AI khusus agar
     * asisten menganalisa dampaknya secara mandiri (improvisasi).
     */
    val flopWatchdog: com.flop.airdrop.ai.FlopWatchdog by lazy {
        val e = engine
        com.flop.airdrop.ai.FlopWatchdog(
            settings = e.settings,
            scope = e.scope,
            onAlert = { report ->
                try {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager
                    nm.notify(
                        4102,
                        com.flop.airdrop.service.Notifications.criticalNotification(
                            this,
                            "FLOP ekosistem berubah",
                            report.lineSequence().firstOrNull()?.take(140) ?: "cek detail di app",
                        ),
                    )
                } catch (err: Exception) {
                    com.flop.airdrop.engine.LogHub.warn("Watchdog notif gagal: ${err.message}")
                }
                // Delegasikan analisa ke AI bila aktif (asisten realtime).
                val cfg = e.settings.snapshot()
                if (cfg.aiEnabled) {
                    runScheduledTask(
                        com.flop.airdrop.data.AppSettings.AiScheduledTask(
                            id = "watchdog-${System.currentTimeMillis()}",
                            name = "🔔 Watchdog analisa",
                            prompt = "FlopWatchdog mendeteksi perubahan ekosistem FLOP berikut:\n$report\n\n" +
                                "Analisa dampaknya bagi operasi app (klaim/belanja/transfer), cek status app via tool, " +
                                "dan sarankan tindakan konkret. JANGAN melakukan aksi berisiko (transfer besar, delete wallet) " +
                                "tanpa instruksi eksplisit user.",
                            intervalMin = 60,
                        ),
                    )
                }
            },
        )
    }

    /**
     * Eksekusi satu "tugas AI" (scheduler/watchdog): buat sesi khusus di
     * aiSessions, kirim prompt, tunggu selesai (poll busy max 10 menit),
     * kembalikan pesan terakhir asisten.
     */
    private suspend fun runScheduledTask(
        task: com.flop.airdrop.data.AppSettings.AiScheduledTask,
    ): String {
        val meta = aiSessions.createSession(title = "⏰ ${task.name}")
        val session = aiSessions.orchestrator(meta.id) ?: return "ERROR: sesi tak bisa dibuat"
        session.send(task.prompt)
        // tunggu selesai (busy=false) — maks 10 menit utk tool-loop panjang
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        while (System.currentTimeMillis() < deadline) {
            delay(3_000)
            val st = session.state.value
            if (!st.busy) {
                val lastAssistant = st.messages.lastOrNull { it.role == "assistant" }
                return lastAssistant?.text ?: "(asisten tidak menjawab)"
            }
            if (st.error != null) return "ERROR: ${st.error}"
        }
        session.cancelCurrent()
        return "TIMEOUT: tugas melebihi 10 menit — dibatalkan"
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = AppSettings(this)
        store = JsonStore(this)
        engine = FlopEngine(this, settings, store)
        createNotificationChannels()
        // Automatic Miner Monitoring & Spending: pemantau hidup sejak app
        // start (default aktif); loop internal mengecek minerWatchEnabled
        // tiap iterasi sehingga toggle di Settings langsung berefek.
        engine.scope.launch {
            val cfg = settings.snapshot()
            if (cfg.autoMinerWatch || cfg.minerWatchEnabled) {
                engine.minerWatch.start()
            }
            // AUTORUN (config #2): orkestrator faucet + spend + refill
            // langsung jalan setelah ada wallet bila diaktifkan. Loop
            // internal cek cfg.autorun tiap iterasi; minerWatch.start()
            // di atas tetap terpisah — autorun hanya memanggil
            // refreshOnce, jadi tidak dobel loop.
            if (cfg.autorun) {
                autorun.start()
            }

            // ===== v1.4.0 startup =====
            // RECOVERY: muat jurnal belanja lalu ulangi entri yang gagal /
            // belum tuntas (batas 5 — sisanya diulang loop service tiap 5 menit).
            // v1.11: lewat manualOps.runRecovery() supaya masuk mutex manual
            // (tidak menyusup di sela task manual yang sedang berjalan).
            try {
                engine.spendJournal.load()
                engine.manualOps.runRecovery()
            } catch (e: Exception) {
                com.flop.airdrop.engine.LogHub.fail("startup recovery: ${e.message}")
            }
            // AUTO-GATEWAY: pastikan RPC/AI terisi endpoint sehat, lalu
            // health-check berkala (60s; cek auto_gateway_enabled per iterasi).
            try {
                engine.autoGateway.ensureDefaults()
                engine.autoGateway.start()
            } catch (e: Exception) {
                com.flop.airdrop.engine.LogHub.fail("startup auto-gateway: ${e.message}")
            }
            // PARTICIPANT: pelacakan aktivitas wallet (loop 90s; cek
            // participant_tracking_enabled per iterasi).
            try {
                engine.participants.start()
            } catch (e: Exception) {
                com.flop.airdrop.engine.LogHub.fail("startup participant: ${e.message}")
            }

            // ===== v1.18: asisten realtime =====
            // Scheduler tugas AI + watchdog ekosistem Flop Labs — loop
            // internal membaca settings tiap iterasi; start() di sini aman
            // meski user belum mengaktifkan apa pun.
            try {
                aiScheduler.start()
                flopWatchdog.start()
            } catch (e: Exception) {
                com.flop.airdrop.engine.LogHub.fail("startup ai realtime: ${e.message}")
            }
        }
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channels = listOf(
            NotificationChannel(
                CHANNEL_PROGRESS,
                getString(R.string.channel_progress),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_progress_desc)
                setShowBadge(false)
            },
            NotificationChannel(
                CHANNEL_STATUS,
                getString(R.string.channel_status),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.channel_status_desc)
            },
            NotificationChannel(
                CHANNEL_CRITICAL,
                getString(R.string.channel_critical),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.channel_critical_desc)
            },
        )
        nm.createNotificationChannels(channels)
    }

    companion object {
        lateinit var instance: FlopApp
            private set

        const val CHANNEL_PROGRESS = "flop_progress"
        const val CHANNEL_STATUS = "flop_status"
        const val CHANNEL_CRITICAL = "flop_critical"
    }
}
