package com.flop.airdrop.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.flop.airdrop.crypto.SecretCipher
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.put

private val Context.dataStore by preferencesDataStore(name = "flop_settings")

/**
 * Pengaturan app (padanan .env main.js). Disimpan di DataStore;
 * nilai default mengikuti .env asli.
 * v1.4: + flag rpc/ai url user-set, auto-gateway, auto-recovery loop,
 * participant tracking (enabled / daily target / min balance) + setter
 * setAgentRepeatSec (kunci sudah ada sejak v1.3.0).
 */
class AppSettings(private val context: Context) {

    // ============ v1.13 (audit 05 P0-1): secret at-rest ============
    // master_mnemonic / ai_opencode_password / ai_openrouter_key disimpan
    // sebagai ciphertext enc:v2 dengan kunci SecretBox (hex-64 per-install,
    // filesDir/.secretbox_key — pola yang sama dengan file proxy berkredensial).
    // snapshotFlow mendekripsi transparan — signature Snapshot TIDAK berubah,
    // engine/UI tetap menerima plaintext (kontrak master//N tak tersentuh).
    // String kosong tetap kosong (tidak dienkripsi) supaya "belum diatur"
    // tetap terlihat kosong di file.
    private val secretBoxKeyRef = AtomicReference<String?>(null)
    private fun secretKey(): String =
        secretBoxKeyRef.get() ?: SecretBox(File(context.filesDir, ".")).key().also { secretBoxKeyRef.set(it) }

    private fun seal(v: String): String =
        if (v.isEmpty()) "" else SecretCipher.encrypt(v, secretKey())

    private fun unseal(v: String?): String =
        when {
            v == null || v.isEmpty() -> ""
            v.startsWith(SECRET_PREFIX) ->
                try { SecretCipher.decrypt(v, secretKey()) } catch (e: Exception) {
                    // Kunci berubah (reinstall data tersisa) — jangan crash app:
                    // anggap kosong, user men-set ulang.
                    ""
                }
            else -> v // nilai plaintext lama (pra-v1.13) — dibaca apa adanya,
            // dimigrasi oleh ensureSecretsSealed di snapshot berikutnya.
        }

    companion object {
        /** Prefix ciphertext SecretCipher di DataStore. */
        const val SECRET_PREFIX = "enc:v2:"

        /** Flag DataStore: migrasi plaintext→enc:v2 sudah pernah dijalankan. */
        private val SECRETS_SEALED_FLAG = booleanPreferencesKey("secrets_sealed_v113")

        /** Guard migrasi one-shot dalam hidup proses (AtomicBoolean, tanpa call-site baru). */
        private val secretsSealed = AtomicBoolean(false)
    }

    private object Keys {
        val walletCount = intPreferencesKey("wallet_count")
        val batchSize = intPreferencesKey("batch_size")
        val concurrency = intPreferencesKey("concurrency")
        val requestDelaySec = doublePreferencesKey("request_delay_sec")
        val requestTimeoutSec = doublePreferencesKey("request_timeout_sec")
        val faucetMaxRounds = intPreferencesKey("faucet_max_rounds")
        val loop = booleanPreferencesKey("loop")
        val loopIntervalSec = intPreferencesKey("loop_interval_sec")
        val autoRetryUntilSuccess = booleanPreferencesKey("auto_retry_until_success")
        val maxRetryAttempts = intPreferencesKey("max_retry_attempts")
        val autoRetryDelaySec = intPreferencesKey("auto_retry_delay_sec")
        val useProxy = booleanPreferencesKey("use_proxy")
        val proxyRetryAttempts = intPreferencesKey("proxy_retry_attempts")
        // ===== v1.10: proxy per-aktivitas (toggle + mode assignment) =====
        val proxyFaucetEnabled = booleanPreferencesKey("proxy_faucet_enabled")
        val proxySpendEnabled = booleanPreferencesKey("proxy_spend_enabled")
        val proxyRecoveryEnabled = booleanPreferencesKey("proxy_recovery_enabled")
        val proxyRefillEnabled = booleanPreferencesKey("proxy_refill_enabled")
        val proxyFaucetMode = stringPreferencesKey("proxy_faucet_mode")
        val proxySpendMode = stringPreferencesKey("proxy_spend_mode")
        val proxyRecoveryMode = stringPreferencesKey("proxy_recovery_mode")
        val proxyRefillMode = stringPreferencesKey("proxy_refill_mode")
        val retryBackoffSec = doublePreferencesKey("retry_backoff_sec")
        val faucetCacheSec = intPreferencesKey("faucet_cache_sec")
        val walletSaveEvery = intPreferencesKey("wallet_save_every")
        val balanceBatchSize = intPreferencesKey("balance_batch_size")
        val balanceConcurrency = intPreferencesKey("balance_concurrency")
        val balanceRetryAttempts = intPreferencesKey("balance_retry_attempts")
        val voucherConcurrency = intPreferencesKey("voucher_concurrency")
        val voucherRetryAttempts = intPreferencesKey("voucher_retry_attempts")
        val voucherMinIntervalSec = doublePreferencesKey("voucher_min_interval_sec")
        val autoResume = booleanPreferencesKey("auto_resume")
        val runPausePollSec = intPreferencesKey("run_pause_poll_sec")
        val didAutogen = booleanPreferencesKey("did_autogen")
        val didStorePrivateKey = booleanPreferencesKey("did_store_private_key")
        val backupOnOverwrite = booleanPreferencesKey("backup_on_overwrite")
        val agentModel = stringPreferencesKey("agent_model")
        val agentOfferMaxEscrow = doublePreferencesKey("agent_offer_max_escrow")
        val agentMinFlop = doublePreferencesKey("agent_min_flop")
        // ===== v1.19: optimasi voucher (G_n) =====
        /** Mode prompt sesi: "unique" (forge panjang-unik) | "legacy" (Hello agent). */
        val agentPromptMode = stringPreferencesKey("agent_prompt_mode")
        /** Maks completion token per sesi (default 8192 — sebelumnya 256 bawaan SDK). */
        val agentMaxTokens = intPreferencesKey("agent_max_tokens")
        /** Target escrow per sesi: pas min offer legal (0.45+) — bukan drain. */
        val agentEscrowTarget = doublePreferencesKey("agent_escrow_target")
        val agentSpendReserve = doublePreferencesKey("agent_spend_reserve")
        /** v1.17.3: batas minimum saldo per wallet yang TIDAK BOLEH dipakai
         *  ( belanja/transfer/agent tidak boleh turunkan saldo di bawah ini ). */
        val minimumSaldoWallet = doublePreferencesKey("minimum_saldo_wallet")
        val agentRepeatSec = intPreferencesKey("agent_repeat_sec")
        val agentConcurrency = intPreferencesKey("agent_concurrency")
        val agentVerifyTries = intPreferencesKey("agent_verify_tries")
        val agentVerifyDelaySec = intPreferencesKey("agent_verify_delay_sec")
        val agentRefillBeforeSession = booleanPreferencesKey("agent_refill_before_session")
        val agentFaucetMinIntervalSec = intPreferencesKey("agent_faucet_min_interval_sec")
        val agentFaucetRetries = intPreferencesKey("agent_faucet_retries")
        // ===== v1.20: preset 4-turn (offer-4turn-parallel PROVEN) =====
        /** Sesi mode "gateway" (lama, flopmesh /api/session) | "fourturn" (direct offer). */
        val agentSessionMode = stringPreferencesKey("agent_session_mode")
        /** Turn per sesi direct (default 4 — sweet spot PROVEN; 3 paling cepat settle). */
        val agentTurns = intPreferencesKey("agent_turns")
        /** Escrow sesi direct dalam FLOP (default 0.5 — resep PROVEN). */
        val agentDirectEscrow = doublePreferencesKey("agent_direct_escrow")
        /** maxDuration channel blok (default 1200 bitscale / ≥1200 flopmesh). */
        val agentDirectDuration = intPreferencesKey("agent_direct_duration")
        /** Fee multiplier ceiling (default 120x — mult pasar ~94x). */
        val agentFeeCeiling = intPreferencesKey("agent_fee_ceiling")
        /** Prompt mode "preset40k" (generator 40.367 token preset) | "unique" (forge lama). */
        val agentPromptPreset = stringPreferencesKey("agent_prompt_preset")
        /** v1.11: refill 2 klaim bertingkat (klaim kedua hanya bila pertama OK). */
        val refillDoubleClaim = booleanPreferencesKey("refill_double_claim")
        val minerWatchEnabled = booleanPreferencesKey("miner_watch_enabled")
        val minerWatchIntervalSec = intPreferencesKey("miner_watch_interval_sec")
        val minerAutoSpend = booleanPreferencesKey("miner_auto_spend")
        val minerAutoSpendFlop = doublePreferencesKey("miner_auto_spend_flop")
        val minerNotifyOnFree = booleanPreferencesKey("miner_notify_on_free")
        val accountMode = stringPreferencesKey("account_mode")
        val activeWalletAddress = stringPreferencesKey("active_wallet_address")
        // v1.5: wallet terpilih (mode "selected") — daftar address yang di-cek
        // user di Dashboard; hanya wallet ini yang diproses seluruh engine.
        val selectedWalletAddresses = stringSetPreferencesKey("selected_wallet_addresses")
        val autoMinerWatch = booleanPreferencesKey("auto_miner_watch")
        val autorun = booleanPreferencesKey("autorun")
        val autorunIntervalSec = intPreferencesKey("autorun_interval_sec")
        // v1.5.2: centang tugas yang dikerjakan worker/autorun (checkbox di tab Worker).
        val taskFaucetEnabled = booleanPreferencesKey("task_faucet_enabled")
        val taskSpendEnabled = booleanPreferencesKey("task_spend_enabled")
        val taskRefillEnabled = booleanPreferencesKey("task_refill_enabled")
        val taskRecoveryEnabled = booleanPreferencesKey("task_recovery_enabled")
        val taskVoucherEnabled = booleanPreferencesKey("task_voucher_enabled")
        val taskBalanceCheckEnabled = booleanPreferencesKey("task_balance_check_enabled")
        val aiEnabled = booleanPreferencesKey("ai_enabled")
        val aiProvider = stringPreferencesKey("ai_provider")
        val aiOpenCodeUrl = stringPreferencesKey("ai_opencode_url")
        val aiOpenCodePassword = stringPreferencesKey("ai_opencode_password")
        val aiOpenCodeModel = stringPreferencesKey("ai_opencode_model")
        val aiOpenRouterKey = stringPreferencesKey("ai_openrouter_key")
        val aiOpenRouterModel = stringPreferencesKey("ai_openrouter_model")
        val aiMaxToolSteps = intPreferencesKey("ai_max_tool_steps")
        // ===== v1.18: multi-key OpenRouter + model policy + scheduler + watchdog =====
        /** JSON array of {label, key} — SEALED (enc:v2) sebagai satu string. */
        val aiOpenRouterKeys = stringPreferencesKey("ai_openrouter_keys")
        /** "manual" | "always_free" | "favorites" — cara memilih model chat. */
        val aiModelPolicy = stringPreferencesKey("ai_model_policy")
        /** JSON array of model id favorit (urutan = prioritas fallback). */
        val aiFavoriteModels = stringPreferencesKey("ai_favorite_models")
        /** Auto-switch ke key lain saat 401/402/429/kuota habis. */
        val aiKeyAutoSwitch = booleanPreferencesKey("ai_key_auto_switch")
        /** Asisten realtime: proses tugas terjadwal tanpa dibuka user. */
        val aiSchedulerEnabled = booleanPreferencesKey("ai_scheduler_enabled")
        /** JSON daftar tugas terjadwal [{id,name,prompt,intervalMin,enabled}]. */
        val aiScheduledTasks = stringPreferencesKey("ai_scheduled_tasks")
        /** Watchdog: pantau npm SDK/CLI baru + runtime chain + lapor ke AI. */
        val aiWatchdogEnabled = booleanPreferencesKey("ai_watchdog_enabled")
        /** Interval watchdog (menit). */
        val aiWatchdogIntervalMin = intPreferencesKey("ai_watchdog_interval_min")
        val notificationsEnabled = booleanPreferencesKey("notifications_enabled")
        val notifyBatchSummary = booleanPreferencesKey("notify_batch_summary")
        val notifyCritical = booleanPreferencesKey("notify_critical")
        val autoStartOnBoot = booleanPreferencesKey("auto_start_on_boot")
        val masterMnemonic = stringPreferencesKey("master_mnemonic")
        val oneSeedPerWallet = booleanPreferencesKey("one_seed_per_wallet")
        val genesisHash = stringPreferencesKey("genesis_hash")
        val rpcUrl = stringPreferencesKey("rpc_url")
        val faucetUrl = stringPreferencesKey("faucet_url")
        // IP-Guard: 1 IP = 1 wallet (hindari IP sama untuk wallet berbeda)
        val ipGuardEnabled = booleanPreferencesKey("ip_guard_enabled")
        // Airplane rotator: on/off + metode + kalibrasi
        val airplaneEnabled = booleanPreferencesKey("airplane_enabled")
        val airplaneMethod = stringPreferencesKey("airplane_method")
        val airplaneTileX = doublePreferencesKey("airplane_tile_x")
        val airplaneTileY = doublePreferencesKey("airplane_tile_y")
        val airplaneMaxRotationsPerHour = intPreferencesKey("airplane_max_rotations_per_hour")
        /** IP-guard hanya diberlakukan saat rotasi pesawat aktif (permintaan user). */
        val airplaneOnlyForGuard = booleanPreferencesKey("airplane_only_for_guard")
        // ===== v1.9: kontrol otomasi Mode Pesawat (retry/timeout/recovery) =====
        val airplaneRetryMax = intPreferencesKey("airplane_retry_max")
        val airplaneOpTimeoutSec = intPreferencesKey("airplane_op_timeout_sec")
        val airplaneAutoRecover = booleanPreferencesKey("airplane_auto_recover")
        val airplaneSettleOnSec = intPreferencesKey("airplane_settle_on_sec")
        val airplaneSettleOffSec = intPreferencesKey("airplane_settle_off_sec")
        val airplaneManualTimeoutSec = intPreferencesKey("airplane_manual_timeout_sec")
        // ===== Tambahan v1.4 (Settings per-item / 15 pane) =====
        /** Flag "URL RPC pernah diedit user" — mencegah update otomatis menimpa. */
        val rpcUrlUserSet = booleanPreferencesKey("rpc_url_user_set")
        /** Flag "URL AI provider pernah diedit user" — mencegah update otomatis menimpa. */
        val aiUrlUserSet = booleanPreferencesKey("ai_url_user_set")
        /** Auto-gateway: pilih RPC kandidat otomatis bila utama gagal. */
        val autoGatewayEnabled = booleanPreferencesKey("auto_gateway_enabled")
        /** Auto-recovery: loop pemulihan realtime setelah kegagalan belanja/refill. */
        val autoRecoveryLoopEnabled = booleanPreferencesKey("auto_recovery_loop_enabled")
        /** Watchdog v1.4.1: restart faucet otomatis bila worker macet >15 menit. */
        val watchdogAutoRestartEnabled = booleanPreferencesKey("watchdog_auto_restart_enabled")
        /** Pelacakan partisipan airdrop (klaim harian & saldo minimum). */
        val participantTrackingEnabled = booleanPreferencesKey("participant_tracking_enabled")
        val participantDailyTargetFlop = doublePreferencesKey("participant_daily_target_flop")
        val minParticipantBalanceFlop = doublePreferencesKey("min_participant_balance_flop")
        // ===== v1.8: Tampilan (tema & density) =====
        /** Tema: "dark" | "light" | "system" (default ikut sistem). */
        val themePref = stringPreferencesKey("theme_pref")
        /** Density UI: "minimal" | "standard" | "detail" (default standard). */
        val uiDensity = stringPreferencesKey("ui_density")
        // ===== v1.8: SDK-compat (mirror @flop-labs/sdk) =====
        /** Versi @flop-labs/sdk yang profil chain app saat ini mirror-kan. */
        val sdkVersion = stringPreferencesKey("sdk_version")
    }

    /** Semua nilai sebagai snapshot immutable. */
    data class Snapshot(
        val walletCount: Int = 10,
        val batchSize: Int = 100,
        val concurrency: Int = 5,
        val requestDelaySec: Double = 0.3,
        val requestTimeoutSec: Double = 60.0,
        val faucetMaxRounds: Int = 2,
        val loop: Boolean = true,
        val loopIntervalSec: Int = 300,
        val autoRetryUntilSuccess: Boolean = false,
        val maxRetryAttempts: Int = 5,
        val autoRetryDelaySec: Int = 30,
        val useProxy: Boolean = true,
        val proxyRetryAttempts: Int = 2,
        /** v1.10: toggle proxy per-aktivitas. Faucet/Refill default ON (perilaku
         *  lama), Spend/Recovery default OFF (jalur tx belum pernah proxied —
         *  user memilih sendiri; jangan mengubah perilaku upgrade secara diam). */
        val proxyFaucetEnabled: Boolean = true,
        val proxySpendEnabled: Boolean = false,
        val proxyRecoveryEnabled: Boolean = false,
        val proxyRefillEnabled: Boolean = true,
        /** v1.10: mode assignment per-aktivitas: "wallet_index" | "sequential". */
        val proxyFaucetMode: String = "wallet_index",
        val proxySpendMode: String = "wallet_index",
        val proxyRecoveryMode: String = "wallet_index",
        val proxyRefillMode: String = "wallet_index",
        val retryBackoffSec: Double = 1.0,
        val faucetCacheSec: Int = 60,
        val walletSaveEvery: Int = 50,
        val balanceBatchSize: Int = 50,
        val balanceConcurrency: Int = 50,
        val balanceRetryAttempts: Int = 2,
        val voucherConcurrency: Int = 2,
        val voucherRetryAttempts: Int = 6,
        val voucherMinIntervalSec: Double = 0.5,
        val autoResume: Boolean = true,
        val runPausePollSec: Int = 2,
        val didAutogen: Boolean = true,
        val didStorePrivateKey: Boolean = true,
        val backupOnOverwrite: Boolean = true,
        val agentModel: String = "qwen/qwen3-14b",
        /** v1.12: batas ESCROW PENAWARAN — hanya penawaran <= nilai ini yang
         *  dibeli (dulu agent_max_flop_cap 9.9 dipakai ganda: filter penawaran
         *  DAN target drain per wallet). Default 2.0 FLOP: penawaran live
         *  termurah 0.49-0.89, aturan server refill butuh spend >= 0.425 —
         *  2.0 menutup kebutuhan tanpa membeli penawaran mahal. */
        val agentOfferMaxEscrow: Double = 2.0,
        /** v1.5: default diturunkan 4.5 → 0.5 — wallet low-balance tetap bisa
         *  belanja bila ada miner/offer yang cocok (mis. escrow 0.5 FLOP). */
        val agentMinFlop: Double = 0.5,
        // ===== v1.19: optimasi voucher (G_n) =====
        /** "unique" = forge prompt panjang-unik (default) | "legacy" = Hello agent. */
        val agentPromptMode: String = "unique",
        /** Maks completion token per sesi. 8192 = contoh resmi flopmesh;
         *  sebelumnya SDK default 256 → G_n (dan voucher) mini. */
        val agentMaxTokens: Int = 8192,
        /** Target escrow per sesi (FLOP). Voucher = min(paid, G_n×2e-8) —
         *  escrow besar TIDAK menambah voucher; 0.45 = ambang sesi standar
         *  flopmesh & ≥ refill 0.425. Sisa saldo utk sesi berikutnya. */
        val agentEscrowTarget: Double = 0.45,
        val agentSpendReserve: Double = 0.1,
        /** v1.17.3: saldo minimum per wallet yang tidak boleh dipakai (dipakai
         *  oleh jalur spend manual, agent, miner-watch: wallet di bawah nilai
         *  ini tidak dipilih sebagai sumber dana). Default 2 FLOP — faucet
         *  per klaim 0.425–0.85, jadi 2 FLOP aman utk 2–4 klaim cadangan. */
        val minimumSaldoWallet: Double = 2.0,
        val agentRepeatSec: Int = 86400,
        val agentConcurrency: Int = 2,
        val agentVerifyTries: Int = 6,
        val agentVerifyDelaySec: Int = 10,
        val agentRefillBeforeSession: Boolean = true,
        val agentFaucetMinIntervalSec: Int = 12,
        val agentFaucetRetries: Int = 10,
        // ===== v1.20: preset 4-turn (offer-4turn-parallel PROVEN) =====
        /** Mode sesi belanja: "gateway" (flopmesh /api/session lama) |
         *  "fourturn" (direct signed-offer ke endpoint miner, voucher 0.15/sesi).
         *  Default "fourturn" sejak v1.20. */
        val agentSessionMode: String = "fourturn",
        /** Turn per sesi direct (4 = sweet spot PROVEN: 7.503.124 G_n, voucher
         *  0.1501; 3 paling cepat settle 391 blok). */
        val agentTurns: Int = 4,
        /** Escrow sesi direct FLOP (0.5 resep PROVEN; minerPaid 0.425 = syarat
         *  refill faucet ≥ 0.425). */
        val agentDirectEscrow: Double = 0.5,
        /** maxDuration channel dalam blok (1200 bitscale; offer flopmesh 1200-3600). */
        val agentDirectDuration: Int = 1200,
        /** Ceiling fee multiplier (pasar ~90-100x; 120 memberi ruang). */
        val agentFeeCeiling: Int = 120,
        /** Generator prompt sesi direct: "preset40k" (40.367 token — G_n
         *  1.875.781/turn PROVEN) | "unique" (forge lama, lebih pendek). */
        val agentPromptPreset: String = "preset40k",
        /** v1.11: refill 2 klaim bertingkat (mirror refill.js) — klaim kedua
         *  wallet sama tanpa rotasi, hanya bila klaim pertama sukses.
         *  Default false: perilaku lama (1 klaim per wallet) tidak berubah. */
        val refillDoubleClaim: Boolean = false,
        val minerWatchEnabled: Boolean = true,
        val minerWatchIntervalSec: Int = 15,
        val minerAutoSpend: Boolean = true,
        val minerAutoSpendFlop: Double = 0.5,
        val minerNotifyOnFree: Boolean = true,
        /** Mode multi-account: "automatic" (semua wallet), "manual" (satu wallet
         *  terpilih), atau "selected" (v1.5 — hanya wallet yang di-cek user). */
        val accountMode: String = "automatic",
        /** Wallet aktif untuk Manual Mode (address; kosong = belum dipilih). */
        val activeWalletAddress: String = "",
        /** v1.5: daftar wallet terpilih untuk mode "selected" (address). */
        val selectedWalletAddresses: Set<String> = emptySet(),
        /** FLOP_AUTO_MINER_WATCH: monitoring & spending miner otomatis saat app hidup. */
        val autoMinerWatch: Boolean = true,
        /** CONFIG #2 di Settings: AUTORUN — orkestra otomatis faucet + spend + refill
         *  untuk seluruh kemungkinan, langsung setelah ada wallet; log lengkap. */
        val autorun: Boolean = true,
        val autorunIntervalSec: Int = 60,
        /** v1.5.2: centang tugas yang dikerjakan — checkbox di tab Worker. */
        val taskFaucetEnabled: Boolean = true,
        val taskSpendEnabled: Boolean = true,
        val taskRefillEnabled: Boolean = true,
        val taskRecoveryEnabled: Boolean = true,
        val taskVoucherEnabled: Boolean = true,
        val taskBalanceCheckEnabled: Boolean = true,
        /** AI: provider aktif — "opencode" (OpenCode Serve, pilihan teratas) atau
         *  "openrouter"; hanya dipakai bila aiEnabled. */
        val aiEnabled: Boolean = false,
        val aiProvider: String = "opencode",
        val aiOpenCodeUrl: String = "",
        val aiOpenCodePassword: String = "",
        val aiOpenCodeModel: String = "",
        val aiOpenRouterKey: String = "",
        val aiOpenRouterModel: String = "",
        val aiMaxToolSteps: Int = 12,
        // ===== v1.18: multi-key + model policy + scheduler + watchdog =====
        /** Daftar key OpenRouter (label+key); key tunggal lama tetap dipakai
         *  bila daftar kosong (kompatibilitas mundur). */
        val aiOpenRouterKeys: List<OpenRouterKeyEntry> = emptyList(),
        /** "manual" | "always_free" | "favorites". */
        val aiModelPolicy: String = "manual",
        /** Model favorit (urutan = prioritas fallback saat chat). */
        val aiFavoriteModels: List<String> = emptyList(),
        /** Rotasi otomatis key saat 401/402/429/kuota-habis. */
        val aiKeyAutoSwitch: Boolean = true,
        /** Asisten realtime — jalankan tugas terjadwal paralel. */
        val aiSchedulerEnabled: Boolean = false,
        val aiScheduledTasks: List<AiScheduledTask> = emptyList(),
        /** Watchdog SDK/CLI/runtime Flop Labs. */
        val aiWatchdogEnabled: Boolean = false,
        val aiWatchdogIntervalMin: Int = 360,
        val notificationsEnabled: Boolean = true,
        val notifyBatchSummary: Boolean = true,
        val notifyCritical: Boolean = true,
        val autoStartOnBoot: Boolean = false,
        val masterMnemonic: String = "",
        val oneSeedPerWallet: Boolean = true,
        val genesisHash: String = "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
        val rpcUrl: String = "https://testnet.flop.network",
        val faucetUrl: String = "https://faucet.flop.network",
        /** IP-Guard: 1 IP = 1 wallet — wallet lain di IP sama di-SKIP + peringatan. */
        val ipGuardEnabled: Boolean = false,
        /** Rotasi IP via on/off Mode Pesawat (dipicu tugas wallet lain). */
        val airplaneEnabled: Boolean = false,
        /** Metode toggle: "adb_root" | "accessibility" | "manual" | "auto".
         *  v1.16.1: default "auto" (root bila tersedia → a11y → manual) —
         *  default lama "manual" membuat mode pesawat ON di ponsel root
         *  tidak pernah memakai su (tidak ada pergerakan sama sekali). */
        val airplaneMethod: String = "auto",
        /** Kalibrasi posisi ikon pesawat di quick settings (untuk a11y gesture). */
        val airplaneTileX: Double = 100.0,
        val airplaneTileY: Double = 140.0,
        /** Batas rotasi pesawat per jam (anti abuse; 0 = tanpa batas).
         *  v1.17: default 6→30 — rotasi per wallet semua task (manual+autorun)
         *  butuh ~2 rotasi per faucet/refill cycle; 6/jam kehabisan cepat. */
        val airplaneMaxRotationsPerHour: Int = 30,
        /** "Hindari IP sama utk wallet berbeda" hanya berlaku saat mode pesawat aktif. */
        val airplaneOnlyForGuard: Boolean = true,
        /** v1.9: retry maksimum per perintah toggle (root/a11y/manual); 0 = tanpa retry. */
        val airplaneRetryMax: Int = 2,
        /** v1.9: timeout total satu operasi pesawat (detik), termasuk menunggu lease network. */
        val airplaneOpTimeoutSec: Int = 90,
        /** v1.9: bila operasi gagal di tengah, pastikan pesawat kembali OFF (restore). */
        val airplaneAutoRecover: Boolean = true,
        /** v1.9: durasi tahan pesawat ON (detik) sebelum dimatikan lagi. */
        val airplaneSettleOnSec: Int = 6,
        /** v1.9: durasi tunggu koneksi kembali setelah OFF (detik). */
        val airplaneSettleOffSec: Int = 12,
        /** v1.9: timeout menunggu user men-toggle manual (detik). */
        val airplaneManualTimeoutSec: Int = 180,
        // ===== Tambahan v1.4 (Settings per-item / 15 pane) =====
        /** URL RPC pernah diedit user — update otomatis tidak menimpa. */
        val rpcUrlUserSet: Boolean = false,
        /** URL AI provider pernah diedit user — update otomatis tidak menimpa. */
        val aiUrlUserSet: Boolean = false,
        /** Auto-gateway: health-check kandidat RPC & fallback otomatis. */
        val autoGatewayEnabled: Boolean = true,
        /** Loop auto-recovery realtime (pemulihan belanja/refill gagal). */
        val autoRecoveryLoopEnabled: Boolean = true,
        /** Watchdog v1.4.1: restart faucet otomatis saat macet >15 menit
         *  (maks 3× beruntun lalu give-up + notifikasi kritis). */
        val watchdogAutoRestartEnabled: Boolean = true,
        /** Pelacakan partisipan airdrop on/off. */
        val participantTrackingEnabled: Boolean = true,
        /** Target klaim harian per partisipan (FLOP). */
        val participantDailyTargetFlop: Double = 10.0,
        /** Saldo minimum agar wallet dihitung partisipan (FLOP). */
        val minParticipantBalanceFlop: Double = 0.05,
        // ===== v1.8: Tampilan (tema & density) =====
        /** Tema: dark/light/system — default ikut sistem (perilaku lama). */
        val themePref: String = "system",
        /** Density UI: minimal/standard/detail — default standard (tampilan lama). */
        val uiDensity: String = "standard",
        /** Versi @flop-labs/sdk yang profil chain app mirror-kan (info). */
        val sdkVersion: String = "",
    )

    val snapshotFlow: Flow<Snapshot> = context.dataStore.data.map { p ->
        Snapshot(
            walletCount = p[Keys.walletCount] ?: 10,
            batchSize = p[Keys.batchSize] ?: 100,
            concurrency = p[Keys.concurrency] ?: 5,
            requestDelaySec = p[Keys.requestDelaySec] ?: 0.3,
            requestTimeoutSec = p[Keys.requestTimeoutSec] ?: 60.0,
            faucetMaxRounds = p[Keys.faucetMaxRounds] ?: 2,
            loop = p[Keys.loop] ?: true,
            loopIntervalSec = p[Keys.loopIntervalSec] ?: 300,
            autoRetryUntilSuccess = p[Keys.autoRetryUntilSuccess] ?: false,
            maxRetryAttempts = p[Keys.maxRetryAttempts] ?: 5,
            autoRetryDelaySec = p[Keys.autoRetryDelaySec] ?: 30,
            useProxy = p[Keys.useProxy] ?: true,
            proxyRetryAttempts = p[Keys.proxyRetryAttempts] ?: 2,
            proxyFaucetEnabled = p[Keys.proxyFaucetEnabled] ?: true,
            proxySpendEnabled = p[Keys.proxySpendEnabled] ?: false,
            proxyRecoveryEnabled = p[Keys.proxyRecoveryEnabled] ?: false,
            proxyRefillEnabled = p[Keys.proxyRefillEnabled] ?: true,
            proxyFaucetMode = p[Keys.proxyFaucetMode] ?: "wallet_index",
            proxySpendMode = p[Keys.proxySpendMode] ?: "wallet_index",
            proxyRecoveryMode = p[Keys.proxyRecoveryMode] ?: "wallet_index",
            proxyRefillMode = p[Keys.proxyRefillMode] ?: "wallet_index",
            retryBackoffSec = p[Keys.retryBackoffSec] ?: 1.0,
            faucetCacheSec = p[Keys.faucetCacheSec] ?: 60,
            walletSaveEvery = p[Keys.walletSaveEvery] ?: 50,
            balanceBatchSize = p[Keys.balanceBatchSize] ?: 50,
            balanceConcurrency = p[Keys.balanceConcurrency] ?: 50,
            balanceRetryAttempts = p[Keys.balanceRetryAttempts] ?: 2,
            voucherConcurrency = p[Keys.voucherConcurrency] ?: 2,
            voucherRetryAttempts = p[Keys.voucherRetryAttempts] ?: 6,
            voucherMinIntervalSec = p[Keys.voucherMinIntervalSec] ?: 0.5,
            autoResume = p[Keys.autoResume] ?: true,
            runPausePollSec = p[Keys.runPausePollSec] ?: 2,
            didAutogen = p[Keys.didAutogen] ?: true,
            didStorePrivateKey = p[Keys.didStorePrivateKey] ?: true,
            backupOnOverwrite = p[Keys.backupOnOverwrite] ?: true,
            agentModel = p[Keys.agentModel] ?: "qwen/qwen3-14b",
            agentOfferMaxEscrow = p[Keys.agentOfferMaxEscrow] ?: 2.0,
            agentMinFlop = p[Keys.agentMinFlop] ?: 0.5,
            agentPromptMode = p[Keys.agentPromptMode] ?: "unique",
            agentMaxTokens = p[Keys.agentMaxTokens] ?: 8192,
            agentEscrowTarget = p[Keys.agentEscrowTarget] ?: 0.45,
            agentSpendReserve = p[Keys.agentSpendReserve] ?: 0.1,
            minimumSaldoWallet = p[Keys.minimumSaldoWallet] ?: 2.0,
            agentRepeatSec = p[Keys.agentRepeatSec] ?: 86400,
            agentConcurrency = p[Keys.agentConcurrency] ?: 2,
            agentVerifyTries = p[Keys.agentVerifyTries] ?: 6,
            agentVerifyDelaySec = p[Keys.agentVerifyDelaySec] ?: 10,
            agentRefillBeforeSession = p[Keys.agentRefillBeforeSession] ?: true,
            agentFaucetMinIntervalSec = p[Keys.agentFaucetMinIntervalSec] ?: 12,
            agentFaucetRetries = p[Keys.agentFaucetRetries] ?: 10,
            // v1.20: preset 4-turn
            agentSessionMode = p[Keys.agentSessionMode] ?: "fourturn",
            agentTurns = p[Keys.agentTurns] ?: 4,
            agentDirectEscrow = p[Keys.agentDirectEscrow] ?: 0.5,
            agentDirectDuration = p[Keys.agentDirectDuration] ?: 1200,
            agentFeeCeiling = p[Keys.agentFeeCeiling] ?: 120,
            agentPromptPreset = p[Keys.agentPromptPreset] ?: "preset40k",
            refillDoubleClaim = p[Keys.refillDoubleClaim] ?: false,
            minerWatchEnabled = p[Keys.minerWatchEnabled] ?: true,
            minerWatchIntervalSec = p[Keys.minerWatchIntervalSec] ?: 15,
            minerAutoSpend = p[Keys.minerAutoSpend] ?: true,
            minerAutoSpendFlop = p[Keys.minerAutoSpendFlop] ?: 0.5,
            minerNotifyOnFree = p[Keys.minerNotifyOnFree] ?: true,
            accountMode = p[Keys.accountMode] ?: "automatic",
            activeWalletAddress = p[Keys.activeWalletAddress] ?: "",
            selectedWalletAddresses = p[Keys.selectedWalletAddresses] ?: emptySet(),
            autoMinerWatch = p[Keys.autoMinerWatch] ?: true,
            autorun = p[Keys.autorun] ?: true,
            autorunIntervalSec = p[Keys.autorunIntervalSec] ?: 60,
            taskFaucetEnabled = p[Keys.taskFaucetEnabled] ?: true,
            taskSpendEnabled = p[Keys.taskSpendEnabled] ?: true,
            taskRefillEnabled = p[Keys.taskRefillEnabled] ?: true,
            taskRecoveryEnabled = p[Keys.taskRecoveryEnabled] ?: true,
            taskVoucherEnabled = p[Keys.taskVoucherEnabled] ?: true,
            taskBalanceCheckEnabled = p[Keys.taskBalanceCheckEnabled] ?: true,
            aiEnabled = p[Keys.aiEnabled] ?: false,
            aiProvider = p[Keys.aiProvider] ?: "opencode",
            aiOpenCodeUrl = p[Keys.aiOpenCodeUrl] ?: "",
            aiOpenCodePassword = unseal(p[Keys.aiOpenCodePassword]),
            aiOpenCodeModel = p[Keys.aiOpenCodeModel] ?: "",
            aiOpenRouterKey = unseal(p[Keys.aiOpenRouterKey]),
            aiOpenRouterModel = p[Keys.aiOpenRouterModel] ?: "",
            aiMaxToolSteps = p[Keys.aiMaxToolSteps] ?: 12,
            aiOpenRouterKeys = parseOpenRouterKeys(unseal(p[Keys.aiOpenRouterKeys])),
            aiModelPolicy = p[Keys.aiModelPolicy] ?: "manual",
            aiFavoriteModels = parseStringArray(p[Keys.aiFavoriteModels]),
            aiKeyAutoSwitch = p[Keys.aiKeyAutoSwitch] ?: true,
            aiSchedulerEnabled = p[Keys.aiSchedulerEnabled] ?: false,
            aiScheduledTasks = parseScheduledTasks(p[Keys.aiScheduledTasks]),
            aiWatchdogEnabled = p[Keys.aiWatchdogEnabled] ?: false,
            aiWatchdogIntervalMin = p[Keys.aiWatchdogIntervalMin] ?: 360,
            notificationsEnabled = p[Keys.notificationsEnabled] ?: true,
            notifyBatchSummary = p[Keys.notifyBatchSummary] ?: true,
            notifyCritical = p[Keys.notifyCritical] ?: true,
            autoStartOnBoot = p[Keys.autoStartOnBoot] ?: false,
            masterMnemonic = unseal(p[Keys.masterMnemonic]),
            oneSeedPerWallet = p[Keys.oneSeedPerWallet] ?: true,
            genesisHash = p[Keys.genesisHash]
                ?: "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
            rpcUrl = p[Keys.rpcUrl] ?: "https://testnet.flop.network",
            faucetUrl = p[Keys.faucetUrl] ?: "https://faucet.flop.network",
            ipGuardEnabled = p[Keys.ipGuardEnabled] ?: false,
            airplaneEnabled = p[Keys.airplaneEnabled] ?: false,
            airplaneMethod = p[Keys.airplaneMethod] ?: "auto",
            airplaneTileX = p[Keys.airplaneTileX] ?: 100.0,
            airplaneTileY = p[Keys.airplaneTileY] ?: 140.0,
            airplaneMaxRotationsPerHour = p[Keys.airplaneMaxRotationsPerHour] ?: 30, // v1.17: 6→30
            airplaneOnlyForGuard = p[Keys.airplaneOnlyForGuard] ?: true,
            airplaneRetryMax = p[Keys.airplaneRetryMax] ?: 2,
            airplaneOpTimeoutSec = p[Keys.airplaneOpTimeoutSec] ?: 90,
            airplaneAutoRecover = p[Keys.airplaneAutoRecover] ?: true,
            airplaneSettleOnSec = p[Keys.airplaneSettleOnSec] ?: 6,
            airplaneSettleOffSec = p[Keys.airplaneSettleOffSec] ?: 12,
            airplaneManualTimeoutSec = p[Keys.airplaneManualTimeoutSec] ?: 180,
            rpcUrlUserSet = p[Keys.rpcUrlUserSet] ?: false,
            aiUrlUserSet = p[Keys.aiUrlUserSet] ?: false,
            autoGatewayEnabled = p[Keys.autoGatewayEnabled] ?: true,
            autoRecoveryLoopEnabled = p[Keys.autoRecoveryLoopEnabled] ?: true,
            watchdogAutoRestartEnabled = p[Keys.watchdogAutoRestartEnabled] ?: true,
            participantTrackingEnabled = p[Keys.participantTrackingEnabled] ?: true,
            participantDailyTargetFlop = p[Keys.participantDailyTargetFlop] ?: 10.0,
            minParticipantBalanceFlop = p[Keys.minParticipantBalanceFlop] ?: 0.05,
            themePref = p[Keys.themePref] ?: "system",
            uiDensity = p[Keys.uiDensity] ?: "standard",
            sdkVersion = p[Keys.sdkVersion] ?: com.flop.airdrop.network.FlopChainProfiles.PINNED_SDK_VERSION,
        )
    }

    suspend fun snapshot(): Snapshot {
        ensureSecretsSealed() // v1.13: one-shot migrasi plaintext → enc:v2
        return snapshotFlow.first()
    }

    /**
     * Migrasi one-shot (v1.13, audit 05 P0-1): baca mentah DataStore; bila ada
     * secret yang masih plaintext (pra-v1.13), enkripsi tulis balik, lalu
     * setel flag `secrets_sealed_v113` supaya tidak berulang. AtomicBoolean
     * guard mencegah double-run dalam satu proses; snapshot() adalah satu-
     * satunya pintu (semua engine & UI lewat sini — tanpa call-site baru).
     */
    private suspend fun ensureSecretsSealed() {
        if (secretsSealed.get()) return
        if (!secretsSealed.compareAndSet(false, true)) return
        try {
            val raw = context.dataStore.data.first()
            if (raw[SECRETS_SEALED_FLAG] == true) return
            val plainSecrets = listOf(
                Keys.masterMnemonic to raw[Keys.masterMnemonic],
                Keys.aiOpenCodePassword to raw[Keys.aiOpenCodePassword],
                Keys.aiOpenRouterKey to raw[Keys.aiOpenRouterKey],
            ).filter { it.second != null && it.second!!.isNotEmpty() &&
                !it.second!!.startsWith(SECRET_PREFIX) }
            if (plainSecrets.isNotEmpty()) {
                context.dataStore.edit { p ->
                    plainSecrets.forEach { (k, v) -> p[k] = seal(v!!) }
                }
            }
            context.dataStore.edit { it[SECRETS_SEALED_FLAG] = true }
        } catch (e: Exception) {
            // Migrasi best-effort: kegagalan baca/tulis DataStore tidak boleh
            // mematikan snapshot() — nilai plaintext lama tetap terbaca via
            // jalur fallback `else -> v` di unseal(). Reset guard supaya
            // dicoba lagi di snapshot berikutnya.
            secretsSealed.set(false)
        }
    }

    suspend fun <T> set(key: androidx.datastore.preferences.core.Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }

    suspend fun setWalletCount(v: Int) = set(Keys.walletCount, v)
    suspend fun setBatchSize(v: Int) = set(Keys.batchSize, v)
    suspend fun setConcurrency(v: Int) = set(Keys.concurrency, v)
    suspend fun setRequestDelaySec(v: Double) = set(Keys.requestDelaySec, v)
    suspend fun setUseProxy(v: Boolean) = set(Keys.useProxy, v)
    suspend fun setProxyFaucetEnabled(v: Boolean) = set(Keys.proxyFaucetEnabled, v)
    suspend fun setProxySpendEnabled(v: Boolean) = set(Keys.proxySpendEnabled, v)
    suspend fun setProxyRecoveryEnabled(v: Boolean) = set(Keys.proxyRecoveryEnabled, v)
    suspend fun setProxyRefillEnabled(v: Boolean) = set(Keys.proxyRefillEnabled, v)
    suspend fun setProxyFaucetMode(v: String) = set(Keys.proxyFaucetMode, v)
    suspend fun setProxySpendMode(v: String) = set(Keys.proxySpendMode, v)
    suspend fun setProxyRecoveryMode(v: String) = set(Keys.proxyRecoveryMode, v)
    suspend fun setProxyRefillMode(v: String) = set(Keys.proxyRefillMode, v)
    suspend fun setProxyRetryAttempts(v: Int) = set(Keys.proxyRetryAttempts, v)
    suspend fun setLoop(v: Boolean) = set(Keys.loop, v)
    suspend fun setLoopIntervalSec(v: Int) = set(Keys.loopIntervalSec, v)
    suspend fun setFaucetMaxRounds(v: Int) = set(Keys.faucetMaxRounds, v)
    suspend fun setAutoRetryUntilSuccess(v: Boolean) = set(Keys.autoRetryUntilSuccess, v)
    suspend fun setNotificationsEnabled(v: Boolean) = set(Keys.notificationsEnabled, v)
    suspend fun setNotifyBatchSummary(v: Boolean) = set(Keys.notifyBatchSummary, v)
    suspend fun setNotifyCritical(v: Boolean) = set(Keys.notifyCritical, v)
    suspend fun setAutoStartOnBoot(v: Boolean) = set(Keys.autoStartOnBoot, v)
    suspend fun setMasterMnemonic(v: String) = set(Keys.masterMnemonic, seal(v))
    suspend fun setOneSeedPerWallet(v: Boolean) = set(Keys.oneSeedPerWallet, v)
    suspend fun setAgentOfferMaxEscrow(v: Double) = set(Keys.agentOfferMaxEscrow, v)
    suspend fun setAgentMinFlop(v: Double) = set(Keys.agentMinFlop, v)
    // ===== v1.19: optimasi voucher (G_n) =====
    suspend fun setAgentPromptMode(v: String) = set(Keys.agentPromptMode, v)
    suspend fun setAgentMaxTokens(v: Int) = set(Keys.agentMaxTokens, v)
    suspend fun setAgentEscrowTarget(v: Double) = set(Keys.agentEscrowTarget, v)
    suspend fun setMinimumSaldoWallet(v: Double) = set(Keys.minimumSaldoWallet, v)
    suspend fun setRequestTimeoutSec(v: Double) = set(Keys.requestTimeoutSec, v)
    suspend fun setMinerWatchEnabled(v: Boolean) = set(Keys.minerWatchEnabled, v)
    suspend fun setMinerWatchIntervalSec(v: Int) = set(Keys.minerWatchIntervalSec, v)
    suspend fun setMinerAutoSpend(v: Boolean) = set(Keys.minerAutoSpend, v)
    suspend fun setMinerAutoSpendFlop(v: Double) = set(Keys.minerAutoSpendFlop, v)
    suspend fun setMinerNotifyOnFree(v: Boolean) = set(Keys.minerNotifyOnFree, v)
    suspend fun setAccountMode(v: String) = set(Keys.accountMode, v)
    suspend fun setActiveWalletAddress(v: String) = set(Keys.activeWalletAddress, v)
    /** v1.5: simpan daftar wallet terpilih (mode "selected"). */
    suspend fun setSelectedWalletAddresses(v: Set<String>) = set(Keys.selectedWalletAddresses, v)
    suspend fun setAutoMinerWatch(v: Boolean) = set(Keys.autoMinerWatch, v)
    suspend fun setAutorun(v: Boolean) = set(Keys.autorun, v)
    /** v1.5.2: centang tugas yang dikerjakan (checkbox di tab Worker). */
    suspend fun setTaskFaucetEnabled(v: Boolean) = set(Keys.taskFaucetEnabled, v)
    suspend fun setTaskSpendEnabled(v: Boolean) = set(Keys.taskSpendEnabled, v)
    suspend fun setTaskRefillEnabled(v: Boolean) = set(Keys.taskRefillEnabled, v)
    suspend fun setTaskRecoveryEnabled(v: Boolean) = set(Keys.taskRecoveryEnabled, v)
    suspend fun setTaskVoucherEnabled(v: Boolean) = set(Keys.taskVoucherEnabled, v)
    suspend fun setTaskBalanceCheckEnabled(v: Boolean) = set(Keys.taskBalanceCheckEnabled, v)
    suspend fun setAutorunIntervalSec(v: Int) = set(Keys.autorunIntervalSec, v)
    suspend fun setAiEnabled(v: Boolean) = set(Keys.aiEnabled, v)
    suspend fun setAiProvider(v: String) = set(Keys.aiProvider, v)
    suspend fun setAiOpenCodeUrl(v: String) = set(Keys.aiOpenCodeUrl, v)
    suspend fun setAiOpenCodePassword(v: String) = set(Keys.aiOpenCodePassword, seal(v))
    suspend fun setAiOpenCodeModel(v: String) = set(Keys.aiOpenCodeModel, v)
    suspend fun setAiOpenRouterKey(v: String) = set(Keys.aiOpenRouterKey, seal(v))
    suspend fun setAiOpenRouterModel(v: String) = set(Keys.aiOpenRouterModel, v)
    suspend fun setAiMaxToolSteps(v: Int) = set(Keys.aiMaxToolSteps, v)
    // ===== v1.18 setter =====
    suspend fun setAiOpenRouterKeys(v: List<OpenRouterKeyEntry>) =
        set(Keys.aiOpenRouterKeys, seal(encodeOpenRouterKeys(v)))
    suspend fun setAiModelPolicy(v: String) = set(Keys.aiModelPolicy, v)
    suspend fun setAiFavoriteModels(v: List<String>) =
        set(Keys.aiFavoriteModels, encodeStringArray(v))
    suspend fun setAiKeyAutoSwitch(v: Boolean) = set(Keys.aiKeyAutoSwitch, v)
    suspend fun setAiSchedulerEnabled(v: Boolean) = set(Keys.aiSchedulerEnabled, v)
    suspend fun setAiScheduledTasks(v: List<AiScheduledTask>) =
        set(Keys.aiScheduledTasks, encodeScheduledTasks(v))
    suspend fun setAiWatchdogEnabled(v: Boolean) = set(Keys.aiWatchdogEnabled, v)
    suspend fun setAiWatchdogIntervalMin(v: Int) = set(Keys.aiWatchdogIntervalMin, v)
    suspend fun setIpGuardEnabled(v: Boolean) = set(Keys.ipGuardEnabled, v)
    suspend fun setAirplaneEnabled(v: Boolean) = set(Keys.airplaneEnabled, v)
    suspend fun setAirplaneMethod(v: String) = set(Keys.airplaneMethod, v)
    suspend fun setAirplaneTileX(v: Double) = set(Keys.airplaneTileX, v)
    suspend fun setAirplaneTileY(v: Double) = set(Keys.airplaneTileY, v)
    suspend fun setAirplaneMaxRotationsPerHour(v: Int) = set(Keys.airplaneMaxRotationsPerHour, v)
    suspend fun setAirplaneOnlyForGuard(v: Boolean) = set(Keys.airplaneOnlyForGuard, v)
    suspend fun setAirplaneRetryMax(v: Int) = set(Keys.airplaneRetryMax, v)
    suspend fun setAirplaneOpTimeoutSec(v: Int) = set(Keys.airplaneOpTimeoutSec, v)
    suspend fun setAirplaneAutoRecover(v: Boolean) = set(Keys.airplaneAutoRecover, v)
    suspend fun setAirplaneSettleOnSec(v: Int) = set(Keys.airplaneSettleOnSec, v)
    suspend fun setAirplaneSettleOffSec(v: Int) = set(Keys.airplaneSettleOffSec, v)
    suspend fun setAirplaneManualTimeoutSec(v: Int) = set(Keys.airplaneManualTimeoutSec, v)

    // ===== Setter tambahan v1.4 (Settings per-item / 15 pane) =====
    /** Toggle auto-generate DID saat wallet dibuat (kunci did_autogen v1.3.0). */
    suspend fun setDidAutogen(v: Boolean) = set(Keys.didAutogen, v)
    /** Auto-resume worker setelah crash/interrupt (kunci auto_resume v1.3.0). */
    suspend fun setAutoResume(v: Boolean) = set(Keys.autoResume, v)
    /** Concurrency sesi agent (kunci agent_concurrency v1.3.0). */
    suspend fun setAgentConcurrency(v: Int) = set(Keys.agentConcurrency, v)
    /** Interval repetisi sesi agent (detik) — kunci agent_repeat_sec sudah ada
     *  di v1.3.0 tanpa setter; kini diekspos untuk AgentPane. */
    suspend fun setAgentRepeatSec(v: Int) = set(Keys.agentRepeatSec, v)
    // v1.7.1: setter untuk kunci agent v1.3.0 yang sebelumnya tidak diekspos
    // (AgentPane kini editable — engine sudah membaca nilainya).
    /** Verify tries sesi agent (polling voucher). */
    suspend fun setAgentVerifyTries(v: Int) = set(Keys.agentVerifyTries, v)
    /** Delay antar polling verifikasi voucher (detik). */
    suspend fun setAgentVerifyDelaySec(v: Int) = set(Keys.agentVerifyDelaySec, v)
    /** Refill otomatis setelah starter spend (starter sweep AgentEngine). */
    suspend fun setAgentRefillBeforeSession(v: Boolean) = set(Keys.agentRefillBeforeSession, v)
    /** Jeda minimum antar klaim faucet refill (detik). */
    suspend fun setAgentFaucetMinIntervalSec(v: Int) = set(Keys.agentFaucetMinIntervalSec, v)
    /** Retry klaim faucet refill. */
    suspend fun setAgentFaucetRetries(v: Int) = set(Keys.agentFaucetRetries, v)

    // v1.20: setter preset 4-turn
    suspend fun setAgentSessionMode(v: String) = set(Keys.agentSessionMode, v)
    suspend fun setAgentTurns(v: Int) = set(Keys.agentTurns, v.coerceIn(1, 6))
    suspend fun setAgentDirectEscrow(v: Double) = set(Keys.agentDirectEscrow, v.coerceIn(0.1, 2.0))
    suspend fun setAgentDirectDuration(v: Int) = set(Keys.agentDirectDuration, v.coerceIn(600, 3600))
    suspend fun setAgentFeeCeiling(v: Int) = set(Keys.agentFeeCeiling, v.coerceIn(10, 1000))
    suspend fun setAgentPromptPreset(v: String) = set(Keys.agentPromptPreset, v)
    /** v1.11: refill 2 klaim bertingkat (klaim kedua hanya bila pertama OK). */
    suspend fun setRefillDoubleClaim(v: Boolean) = set(Keys.refillDoubleClaim, v)
    /** Flag URL RPC diedit user — AutoGateway tidak boleh menimpa. */
    suspend fun setRpcUrlUserSet(v: Boolean) = set(Keys.rpcUrlUserSet, v)
    /** URL RPC aktif — dipakai AutoGateway (switchRpc/ensureDefaults). */
    suspend fun setRpcUrl(v: String) = set(Keys.rpcUrl, v)
    /** URL faucet aktif (klaim starter/refill). */
    suspend fun setFaucetUrl(v: String) = set(Keys.faucetUrl, v)
    /** Flag URL AI provider diedit user. */
    suspend fun setAiUrlUserSet(v: Boolean) = set(Keys.aiUrlUserSet, v)
    /** Master toggle Auto-Gateway (health-check & fallback RPC). */
    suspend fun setAutoGatewayEnabled(v: Boolean) = set(Keys.autoGatewayEnabled, v)
    /** Master toggle loop auto-recovery realtime. */
    suspend fun setAutoRecoveryLoopEnabled(v: Boolean) = set(Keys.autoRecoveryLoopEnabled, v)
    /** Watchdog v1.4.1: toggle restart faucet otomatis saat macet. */
    suspend fun setWatchdogAutoRestartEnabled(v: Boolean) = set(Keys.watchdogAutoRestartEnabled, v)
    /** Pelacakan partisipan airdrop on/off. */
    suspend fun setParticipantTrackingEnabled(v: Boolean) = set(Keys.participantTrackingEnabled, v)
    /** Target klaim harian per partisipan (FLOP). */
    suspend fun setParticipantDailyTargetFlop(v: Double) = set(Keys.participantDailyTargetFlop, v)
    /** Saldo minimum partisipan (FLOP). */
    suspend fun setMinParticipantBalanceFlop(v: Double) = set(Keys.minParticipantBalanceFlop, v)

    // ===== v1.8: Tampilan (tema & density) =====
    /** Tema pilihan user: "dark" | "light" | "system". */
    suspend fun setThemePref(v: String) = set(Keys.themePref, v)
    /** Density UI: "minimal" | "standard" | "detail". */
    suspend fun setUiDensity(v: String) = set(Keys.uiDensity, v)
    /** Versi @flop-labs/sdk yang profil chain app mirror-kan. */
    suspend fun setSdkVersion(v: String) = set(Keys.sdkVersion, v)

    // ================================================================
    // v1.18: tipe & codec multi-key OpenRouter / tugas AI terjadwal
    // ================================================================

    /** Satu key OpenRouter milik pengguna (label bebas untuk ditampilkan). */
    data class OpenRouterKeyEntry(
        val label: String,
        val key: String,
    )

    /** Satu tugas terjadwal untuk asisten realtime. */
    data class AiScheduledTask(
        val id: String,
        val name: String,
        val prompt: String,
        /** Interval eksekusi dalam menit (>= 1). */
        val intervalMin: Int,
        val enabled: Boolean = true,
    )

    private val codecJson = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true; isLenient = true
    }

    private fun encodeOpenRouterKeys(v: List<OpenRouterKeyEntry>): String =
        kotlinx.serialization.json.JsonArray(
            v.map { e ->
                kotlinx.serialization.json.buildJsonObject {
                    put("label", e.label)
                    put("key", e.key)
                }
            }
        ).toString()

    private fun parseOpenRouterKeys(raw: String?): List<OpenRouterKeyEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = codecJson.parseToJsonElement(raw)
            (arr as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val k = (o["key"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
                OpenRouterKeyEntry(
                    label = (o["label"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "Key",
                    key = k,
                )
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun encodeStringArray(v: List<String>): String =
        kotlinx.serialization.json.JsonArray(v.map { kotlinx.serialization.json.JsonPrimitive(it) }).toString()

    private fun parseStringArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = codecJson.parseToJsonElement(raw)
            (arr as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { c -> c.isNotBlank() }
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun encodeScheduledTasks(v: List<AiScheduledTask>): String =
        kotlinx.serialization.json.JsonArray(
            v.map { t ->
                kotlinx.serialization.json.buildJsonObject {
                    put("id", t.id)
                    put("name", t.name)
                    put("prompt", t.prompt)
                    put("intervalMin", t.intervalMin)
                    put("enabled", t.enabled)
                }
            }
        ).toString()

    private fun parseScheduledTasks(raw: String?): List<AiScheduledTask> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = codecJson.parseToJsonElement(raw)
            (arr as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val id = (o["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
                val prompt = (o["prompt"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
                AiScheduledTask(
                    id = id,
                    name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: id,
                    prompt = prompt,
                    intervalMin = (o["intervalMin"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()?.coerceAtLeast(1) ?: 60,
                    enabled = (o["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBoolean() ?: true,
                )
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}
