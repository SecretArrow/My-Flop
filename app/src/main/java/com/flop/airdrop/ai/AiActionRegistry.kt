package com.flop.airdrop.ai

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AgentRunRecord
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.data.WalletIo
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

import kotlinx.serialization.json.jsonObject

/**
 * Registry aksi AI — jembatan antara model AI dan engine FLOP nyata
 * (faucet, agent, minerWatch, wallet, settings). Tiap aksi = satu [ToolSpec]
 * untuk function-calling (OpenRouter) DAN satu baris `[ACTION: nama {json}]`
 * untuk provider teks (OpenCode Serve).
 *
 * Kontrak:
 *  - [describeAll]: daftar ToolSpec lengkap (nama, deskripsi, skema JSON)
 *    untuk disisipkan orchestrator ke system prompt / tools param.
 *  - [execute]: jalankan satu aksi by-name dengan args JSON string longgar;
 *    SEMUA error ditangkap dan dikembalikan sebagai teks "ERROR: ..." —
 *    tidak pernah melempar exception ke model agar loop percakapan aman.
 *
 * Semua aksi bekerja di atas data/engine nyata (store, faucetEngine,
 * agentEngine, minerWatch, settings) tanpa menyentuh UI sama sekali.
 */
class AiActionRegistry(
    private val engine: FlopEngine,
    private val settings: AppSettings,
) {

    private val store: JsonStore get() = engine.store
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ================= Registry inti =================

    /** Daftar lengkap semua aksi yang didukung (untuk tools + system prompt). */
    fun describeAll(): List<ToolSpec> = listOf(
        ToolSpec(
            "get_status",
            "Ringkasan status app real-time: mode akun, wallet aktif, jumlah wallet, total saldo FLOP, status worker faucet, status miner-watch, autorun.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "list_wallets",
            "Daftar semua wallet (id, alamat singkat, status faucet, DID ada/tidak). Arg opsional limit (default 50).",
            """{"type":"object","properties":{"limit":{"type":"integer","description":"maks wallet ditampilkan"}},"required":[]}""",
        ),
        ToolSpec(
            "get_balances",
            "Baca saldo tersimpan (balances.json) semua wallet + total FLOP. Tidak melakukan network call.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "refresh_balances",
            "Cek saldo LIVE via RPC untuk semua wallet eligible (mode akun), simpan ke balances.json. Lambat (network).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "claim_faucet",
            "Klaim faucet FLOP. Manual mode: hanya wallet aktif. Automatic mode: semua wallet eligible (paralel 4). Arg opsional wallet_address untuk satu wallet spesifik.",
            """{"type":"object","properties":{"wallet_address":{"type":"string","description":"alamat wallet SS58 spesifik (opsional)"}},"required":[]}""",
        ),
        ToolSpec(
            "refill_wallets",
            "Refill: klaim faucet ulang semua wallet eligible tanpa cek saldo (serial, jeda antar wallet). Arg opsional address untuk satu wallet.",
            """{"type":"object","properties":{"address":{"type":"string","description":"alamat wallet (opsional)"}},"required":[]}""",
        ),
        ToolSpec(
            "list_miner_offers",
            "Ambil offers miner flopmesh yang aktif saat ini (routable, capacity fits) beserta escrow minimal.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "buy_miner_slot",
            "Beli satu sesi miner untuk satu wallet. Arg offer_id wajib; wallet_address opsional — bila kosong pilih otomatis wallet eligible dengan saldo cukup.",
            """{"type":"object","properties":{"offer_id":{"type":"string","description":"id offer dari list_miner_offers"},"wallet_address":{"type":"string","description":"alamat wallet pembayar (opsional)"}},"required":["offer_id"]}""",
        ),
        ToolSpec(
            "miner_watch_refresh",
            "Paksa satu sapuan miner-watch sekarang (katalog + offers).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "get_miner_watch_status",
            "Status miner-watch terakhir: running, daftar miner + state (KOSONG/BUSY/OFFLINE), freeCount, auto-spend counter.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "set_autorun",
            "Nyalakan/matikan AUTORUN (orkestra otomatis faucet+spend+refill). Arg enabled boolean.",
            """{"type":"object","properties":{"enabled":{"type":"boolean"}},"required":["enabled"]}""",
        ),
        ToolSpec(
            "set_account_mode",
            "Ubah mode multi-akun global. Arg mode: \"automatic\" (semua wallet) atau \"manual\" (hanya wallet terpilih).",
            """{"type":"object","properties":{"mode":{"type":"string","enum":["automatic","manual"]}},"required":["mode"]}""",
        ),
        ToolSpec(
            "set_active_wallet",
            "Pilih wallet aktif untuk Manual Mode. Arg address alamat SS58 wallet.",
            """{"type":"object","properties":{"address":{"type":"string"}},"required":["address"]}""",
        ),
        ToolSpec(
            "get_settings",
            "Baca pengaturan penting saat ini (spend cap, min flop, reserve, autorun, mode akun, miner watch, dll).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "set_spend_settings",
            "Ubah pengaturan spending agent. Semua arg opsional: offer_max_escrow (batas escrow penawaran, default 2.0), min_flop (spend minimum per sesi), auto_spend_flop.",
            """{"type":"object","properties":{"offer_max_escrow":{"type":"number"},"min_flop":{"type":"number"},"auto_spend_flop":{"type":"number"}},"required":[]}""",
        ),
        ToolSpec(
            "get_logs",
            "Baca N entri log terakhir dari LogHub (default 10). Arg last opsional.",
            """{"type":"object","properties":{"last":{"type":"integer","description":"jumlah entri (default 10, maks 100)"}},"required":[]}""",
        ),
        ToolSpec(
            "get_airdrop_readiness",
            "Hitung kesiapan airdrop dari data store: jumlah wallet, total saldo, klaim faucet sukses, spend sukses, hari aktif sejak wallet pertama dibuat.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        // v1.14.3: AI belanja advisor — rekomendasi & pembelian cerdas.
        ToolSpec(
            "get_spend_advice",
            "Minta saran belanja dari AI belanja advisor: analisa offers miner aktif, saldo per wallet, voucher, riwayat ROI sesi sukses, dan miner aktif. Mengembalikan keputusan BUY/SKIP/WAIT + offer terbaik + alasan + estimasi untung (tidak membeli apa pun).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "buy_best_miner",
            "Belanjakan offer miner TERBAIK menurut advisor (ROI tertinggi, lolos cek saldo/duplikat). Bila advisor bilang SKIP/WAIT, TIDAK membeli dan mengembalikan alasannya. Arg opsional wallet_address.",
            """{"type":"object","properties":{"wallet_address":{"type":"string","description":"alamat wallet pembayar (opsional)"}},"required":[]}""",
        ),
        // v1.14.4: kontrol penuh wallet — generate/import/hapus/export/detail.
        ToolSpec(
            "generate_wallets",
            "Buat wallet baru lewat jalur engine yang sama dengan tombol Generate tab Wallets (mode one-seed/master dari settings, DID autogen, backup). Arg count = jumlah wallet baru (default 1, maks 100). Hasil: jumlah dibuat + alamat wallet baru.",
            """{"type":"object","properties":{"count":{"type":"integer","description":"jumlah wallet baru (default 1, maks 100)"}},"required":[]}""",
        ),
        ToolSpec(
            "import_wallet",
            "Import wallet dari teks mnemonic (12/15/18/21/24 kata), format mnemonic,address, atau JSON array wallet. Dedup otomatis terhadap wallet existing; DID autogen sesuai settings. Hasil: jumlah diimpor/dilewati + alamat baru.",
            """{"type":"object","properties":{"mnemonic":{"type":"string","description":"mnemonic / mnemonic,address / JSON wallet"}},"required":["mnemonic"]}""",
        ),
        ToolSpec(
            "delete_wallet",
            "DESTRUKTIF: hapus SATU wallet dari wallets.json (backup dibuat) dan bersihkan balances/vouchers/claim-state alamat itu + refresh set alamat recovery. Mnemonic wallet terhapus hilang kecuali ada export/backup sebelumnya. Arg address wajib.",
            """{"type":"object","properties":{"address":{"type":"string","description":"alamat SS58 wallet yang dihapus"}},"required":["address"]}""",
        ),
        ToolSpec(
            "export_wallets",
            "Render export semua wallet ke teks (TIDAK menulis file — hasil dikembalikan langsung). Arg mode: \"full_encrypted\" (mnemonic terenkripsi enc:v2), \"plaintext\" / \"csv\" / \"with_balance\" / \"miner_spend_flop\" (memuat SEED PHRASE POLOS — sangat rahasia). Hasil: preview 1500 karakter pertama + panjang penuh + jumlah wallet.",
            """{"type":"object","properties":{"mode":{"type":"string","enum":["full_encrypted","plaintext","csv","with_balance","miner_spend_flop"],"description":"default full_encrypted"}},"required":[]}""",
        ),
        ToolSpec(
            "get_wallet_detail",
            "Detail satu wallet: id, address, index, derivation, DID, keberadaan mnemonic, saldo (balances.json), voucher (vouchers.json), status klaim faucet. Arg include_seed=true juga mengembalikan MNEMONIC PLAINTEXT (RAHASIA — jangan dibagikan/tampilkan mentah ke pengguna lain).",
            """{"type":"object","properties":{"address":{"type":"string"},"include_seed":{"type":"boolean","description":"true = sertakan mnemonic plaintext (rahasia)"}},"required":["address"]}""",
        ),
        // v1.14.4: kontrol worker & miner-watch (pola tombol tab Worker).
        ToolSpec(
            "worker_start",
            "Jalankan task worker yang menunggu sampai SELESAI (bisa lama, menit). Arg task: \"claim\" (klaim faucet semua eligible via orchestrator), \"refill\" (klaim ulang), \"balances\" (cek saldo live), \"voucher\" (cek voucher). Ditolak bila ada operasi manual lain berjalan.",
            """{"type":"object","properties":{"task":{"type":"string","enum":["claim","refill","balances","voucher"]}},"required":["task"]}""",
        ),
        ToolSpec(
            "worker_stop",
            "Minta STOP kooperatif operasi worker/manual yang sedang berjalan (pola tombol Stop): berhenti di titik aman berikutnya, hasil parsial tetap tersimpan.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "set_miner_watch",
            "Nyalakan/matikan loop miner-watch (engine.minerWatch.start/stop). Arg running boolean.",
            """{"type":"object","properties":{"running":{"type":"boolean"}},"required":["running"]}""",
        ),
        // v1.14.4: transfer FLOP manual (jalur belanja yang sama dengan UI).
        ToolSpec(
            "transfer_flop",
            "Kirim FLOP antar alamat via jalur tombol Kirim/Transfer FLOP (jurnal recovery + verifikasi on-chain). Ini TRANSFER antar wallet, bukan belanja sesi agent. Arg amount (double FLOP) + to_address wajib; from_address opsional — kosong = wallet aktif (manual mode) atau wallet eligible pertama dengan saldo cukup.",
            """{"type":"object","properties":{"amount":{"type":"number","description":"jumlah FLOP"},"to_address":{"type":"string","description":"alamat tujuan SS58"},"from_address":{"type":"string","description":"alamat sumber (opsional)"}},"required":["amount","to_address"]}""",
        ),
        // v1.17: kirim massal (pane Send) — mode all_to_one / batch_20 / one_to_many.
        ToolSpec(
            "send_flop_batch",
            "Kirim FLOP massal via pane Kirim FLOP. Mode all_to_one (semua wallet eligible → satu alamat, wajib to_address), batch_20 (chunk 20 wallet → daftar penerima round-robin, wajib to_addresses), one_to_many (wallet aktif → setiap penerima, wajib to_addresses). Arg amount wajib kecuali max_saldo=true (kirim saldo maksimal dikurangi fee + reserve). Estimasi fee otomatis via payment_queryInfo.",
            """{"type":"object","properties":{"mode":{"type":"string","enum":["all_to_one","batch_20","one_to_many"],"description":"mode kirim"},"to_address":{"type":"string","description":"alamat tujuan tunggal (mode all_to_one)"},"to_addresses":{"type":"string","description":"daftar penerima — newline atau koma (mode batch_20 / one_to_many)"},"amount":{"type":"number","description":"jumlah FLOP per tx (wajib bila max_saldo false)"},"max_saldo":{"type":"boolean","description":"kirim saldo maksimal (dikurangi fee + reserve)"}},"required":["mode"]}""",
        ),
        // v1.14.4: pengaturan AI & app bisa diubah lewat AI.
        ToolSpec(
            "set_ai_settings",
            "Ubah pengaturan AI. Semua arg opsional: provider (\"opencode\"|\"openrouter\"), model (ditulis ke field provider efektif — pola AiPane), opencode_url, opencode_password, openrouter_key, max_tool_steps (1-30). Password/key tidak di-echo di hasil.",
            """{"type":"object","properties":{"provider":{"type":"string","enum":["opencode","openrouter"]},"model":{"type":"string"},"opencode_url":{"type":"string"},"opencode_password":{"type":"string"},"openrouter_key":{"type":"string"},"max_tool_steps":{"type":"integer"}},"required":[]}""",
        ),
        ToolSpec(
            "set_app_settings",
            "Ubah pengaturan app. Arg opsional: autorun (boolean — flag + start/stop loop eksplisit), miner_watch_enabled, miner_auto_spend, faucet_interval_sec (interval loop faucet, detik). Catatan: voucher_interval_sec & faucet_daily_start_hour/end_hour TIDAK tersedia di app (tidak ada field setara).",
            """{"type":"object","properties":{"autorun":{"type":"boolean"},"miner_watch_enabled":{"type":"boolean"},"miner_auto_spend":{"type":"boolean"},"faucet_interval_sec":{"type":"integer","description":"interval loop faucet (loop_interval_sec), detik"}},"required":[]}""",
        ),
        // v1.14.4: monitoring progress task & status proxy.
        ToolSpec(
            "get_task_progress",
            "Progres task yang berjalan: worker faucet (run_state), operasi manual (busyKind + hasil terakhir), progress orchestrator (kind, done/total, status per wallet).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        ToolSpec(
            "get_proxy_status",
            "Status proxy & jaringan: mode proxy (on/off), toggle per aktivitas (faucet/spend/refill/recovery), IP-guard (IP saat ini, wallet pemakai, blokir terakhir), rotasi mode pesawat (fase, IP terdeteksi, error terakhir).",
            """{"type":"object","properties":{},"required":[]}""",
        ),
        // v1.15: toggle tugas — AI bisa enable/disable tugas seperti di Dashboard.
        ToolSpec(
            "set_task_toggles",
            "Enable/disable tugas (toggle Tugas di Dashboard). ON = dikerjakan di semua jalur (manual, worker, autorun, AI); OFF = dilewati. Arg opsional: faucet, buy_miner, refill, recovery, voucher, balance_check (semua boolean).",
            """{"type":"object","properties":{"faucet":{"type":"boolean"},"buy_miner":{"type":"boolean"},"refill":{"type":"boolean"},"recovery":{"type":"boolean"},"voucher":{"type":"boolean"},"balance_check":{"type":"boolean"}},"required":[]}""",
        ),
        ToolSpec(
            "get_task_toggles",
            "Baca status toggle tugas (faucet, buy_miner, refill, recovery, voucher, balance_check) + tugas yang sedang berjalan.",
            """{"type":"object","properties":{},"required":[]}""",
        ),
    )

    /**
     * Eksekusi satu aksi. Return teks hasil untuk dikonsumsi model AI;
     * selalu "ERROR: ..." (bukan exception) bila aksi tak dikenal / gagal.
     */
    suspend fun execute(name: String, argsJson: String): String {
        LogHub.info("AI aksi $name ${argsJson.take(80)}")
        return try {
            val args = parseArgs(argsJson)
            when (name) {
                "get_status" -> getStatus()
                "list_wallets" -> listWallets(args.int("limit") ?: 50)
                "get_balances" -> getBalances()
                "refresh_balances" -> refreshBalances()
                "claim_faucet" -> claimFaucet(args.str("wallet_address") ?: args.str("address"))
                "refill_wallets" -> refillWallets(args.str("address"))
                "list_miner_offers" -> listMinerOffers()
                "buy_miner_slot" -> buyMinerSlot(
                    args.str("offer_id") ?: return "ERROR: offer_id wajib diisi",
                    args.str("wallet_address") ?: args.str("address"),
                )
                "miner_watch_refresh" -> {
                    engine.minerWatch.refreshOnce()
                    "Sapuan miner-watch selesai. ${minerWatchStatus()}"
                }
                "get_miner_watch_status" -> minerWatchStatus()
                "set_autorun" -> {
                    val enabled = args.bool("enabled")
                        ?: return "ERROR: arg enabled (boolean) wajib diisi"
                    settings.setAutorun(enabled)
                    // v1.13 (audit 02): flag saja tidak membangunkan loop yang
                    // belum jalan (FlopApp hanya start() saat boot dengan flag
                    // ON) — panggil start()/stop() eksplisit seperti Dashboard.
                    try {
                        val ar = com.flop.airdrop.FlopApp.instance.autorun
                        if (enabled) ar.start() else ar.stop()
                    } catch (_: Exception) {
                        // instance belum siap (mis. JVM test) / race boot —
                        // flag tetap tersimpan; loop berikutnya membacanya.
                    }
                    LogHub.ok("AI aksi set_autorun: $enabled")
                    "AUTORUN ${if (enabled) "diaktifkan" else "dinonaktifkan"}."
                }
                "set_account_mode" -> {
                    val mode = args.str("mode")?.lowercase()
                        ?: return "ERROR: arg mode (automatic|manual) wajib diisi"
                    if (mode != "automatic" && mode != "manual") {
                        return "ERROR: mode harus \"automatic\" atau \"manual\""
                    }
                    settings.setAccountMode(mode)
                    LogHub.ok("AI aksi set_account_mode: $mode")
                    "Mode akun diubah ke ${mode.uppercase()}."
                }
                "set_active_wallet" -> {
                    val addr = args.str("address")
                        ?: return "ERROR: arg address wajib diisi"
                    val exists = store.loadWallets().any { it.address == addr }
                    if (!exists) return "ERROR: wallet $addr tidak ditemukan"
                    settings.setActiveWalletAddress(addr)
                    LogHub.ok("AI aksi set_active_wallet: ${addr.take(10)}…")
                    "Wallet aktif (manual mode) di-set ke $addr."
                }
                "get_settings" -> getSettings()
                "set_spend_settings" -> setSpendSettings(args)
                "get_logs" -> getLogs(args.int("last") ?: 10)
                "get_airdrop_readiness" -> airdropReadiness()
                // v1.14.3: aksi AI belanja advisor.
                "get_spend_advice" -> getSpendAdvice()
                "buy_best_miner" -> buyBestMiner(args.str("wallet_address") ?: args.str("address"))
                // v1.14.4: kontrol penuh wallet (generate/import/hapus/export/detail).
                "generate_wallets" -> generateWallets(args.int("count") ?: 1)
                "import_wallet" -> importWallet(
                    args.str("mnemonic") ?: args.str("text") ?: args.str("value"),
                )
                "delete_wallet" -> deleteWallet(args.str("address"))
                "export_wallets" -> exportWallets(args.str("mode"))
                "get_wallet_detail" -> walletDetail(
                    args.str("address") ?: args.str("wallet_address"),
                    args.bool("include_seed") ?: false,
                )
                // v1.14.4: kontrol worker & miner-watch.
                "worker_start" -> workerStart(args.str("task"))
                "worker_stop" -> workerStop()
                "set_miner_watch" -> {
                    val running = args.bool("running")
                        ?: return "ERROR: arg running (boolean) wajib diisi"
                    if (running) engine.minerWatch.start() else engine.minerWatch.stop()
                    LogHub.ok("AI aksi set_miner_watch: $running")
                    val s = engine.minerWatch.status.value
                    "Miner-watch ${if (running) "dimulai" else "dihentikan"} " +
                        "(running=${s.running}, miner KOSONG=${s.freeCount}, total=${s.miners.size})."
                }
                // v1.14.4: transfer FLOP manual.
                "transfer_flop" -> transferFlop(
                    args.double("amount"),
                    args.str("to_address") ?: args.str("dest_address") ?: args.str("to"),
                    args.str("from_address") ?: args.str("address"),
                )
                // v1.17: kirim massal (pane Send).
                "send_flop_batch" -> sendFlopBatch(args)
                // v1.14.4: pengaturan AI & app via AI.
                "set_ai_settings" -> setAiSettings(args)
                "set_app_settings" -> setAppSettings(args)
                // v1.14.4: monitoring progress task & status proxy.
                "get_task_progress" -> taskProgress()
                // v1.15: toggle tugas (Dashboard parity)
                "set_task_toggles" -> setTaskToggles(args)
                "get_task_toggles" -> taskToggles()
                "get_proxy_status" -> proxyStatus()
                else -> "ERROR: aksi \"$name\" tidak dikenal. Aksi tersedia: " +
                    describeAll().joinToString(", ") { it.name }
            }
        } catch (e: Exception) {
            LogHub.fail("AI aksi $name gagal: ${e.message}")
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    // ================= Implementasi aksi =================

    /** get_status: gabungan status app real-time. */
    private suspend fun getStatus(): String {
        val cfg = settings.snapshot()
        val wallets = store.loadWallets()
        val balances = store.loadBalances()
        val totalFlop = balances.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        val rs = store.loadRunState()
        val mw = engine.minerWatch.status.value
        val activeInfo = if (AccountMode.isManual(cfg)) {
            val a = cfg.activeWalletAddress
            if (a.isEmpty()) "belum dipilih" else a
        } else "semua wallet"
        return buildString {
            append("STATUS APP MY FLOP\n")
            append("- mode akun: ${cfg.accountMode.uppercase()} (aktif: $activeInfo)\n")
            append("- jumlah wallet: ${wallets.size}\n")
            append("- total saldo (balances.json): %.4f FLOP (%d wallet tercatat)\n".format(totalFlop, balances.size))
            append("- worker faucet: ${engine.faucet.status.value.name} (run_state: ${rs.status}, cursor ${rs.cursor}/${rs.total}, cycle ${rs.cycle})\n")
            append("- miner watch: running=${mw.running}, miner KOSONG=${mw.freeCount}, total miner=${mw.miners.size}, auto-spend ok=${mw.autoSpendOkCount}\n")
            append("- autorun: ${if (cfg.autorun) "ON (interval ${cfg.autorunIntervalSec}s)" else "OFF"}\n")
            append("- spend agent: batas penawaran %.2f, min %.2f, reserve %.2f FLOP\n".format(cfg.agentOfferMaxEscrow, cfg.agentMinFlop, cfg.agentSpendReserve))
        }
    }

    /** list_wallets: id + alamat singkat + status faucet. */
    private fun listWallets(limit: Int): String {
        val wallets = store.loadWallets()
        if (wallets.isEmpty()) return "Belum ada wallet. Buat wallet lewat menu Wallets dulu."
        val shown = wallets.take(limit.coerceIn(1, 200))
        val sb = StringBuilder("Daftar wallet (${shown.size} dari ${wallets.size}):\n")
        for (w in shown) {
            sb.append(
                "#${w.id} ${short(w.address)} faucet=${w.faucetStatus ?: "-"} did=${if (w.did != null) "ada" else "tidak"}\n",
            )
        }
        return sb.toString().trim()
    }

    /** get_balances: baca balances.json. */
    private fun getBalances(): String {
        val balances = store.loadBalances()
        if (balances.isEmpty()) return "Belum ada data saldo (balances.json kosong). Jalankan refresh_balances."
        var total = 0.0
        val sb = StringBuilder("Saldo tersimpan:\n")
        for ((addr, e) in balances) {
            val flop = e.flop?.toDoubleOrNull()
            if (flop != null) total += flop
            sb.append("- ${short(addr)}: ${e.flop ?: "?"} FLOP${e.error?.let { " (err: ${it.take(40)})" } ?: ""}\n")
        }
        sb.append("TOTAL: %.4f FLOP".format(total))
        return sb.toString()
    }

    /** refresh_balances: cek saldo live semua wallet eligible. */
    private suspend fun refreshBalances(): String {
        val cfg = settings.snapshot()
        val eligible = AccountMode.select(cfg, store)
        if (eligible.isEmpty()) return "ERROR: tidak ada wallet eligible untuk mode ${cfg.accountMode}"
        val result = engine.faucet.checkAllBalances(onProgress = { _, _ -> })
        engine.refreshBalancesAfterJob()
        val total = result.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        return "Saldo live di-refresh untuk ${result.size} wallet. TOTAL: %.4f FLOP.".format(total)
    }

    /**
     * claim_faucet: satu wallet (arg/manual) atau semua wallet eligible
     * (automatic) paralel dengan Semaphore(4). Targets selalu diambil dari
     * list `all` yang sama agar mutasi faucetStatus oleh singleClaim
     * terpersist saat saveWallets(all).
     */
    private suspend fun claimFaucet(targetAddress: String?): String {
        val cfg = settings.snapshot()
        val all = store.loadWallets()

        val eligibleAddr = AccountMode.select(cfg, store).map { it.address }.toSet()
        val targets: List<Wallet> = when {
            targetAddress != null -> {
                val w = all.find { it.address == targetAddress }
                    ?: return "ERROR: wallet $targetAddress tidak ditemukan"
                listOf(w)
            }
            AccountMode.isManual(cfg) -> {
                val active = all.find { it.address == cfg.activeWalletAddress }
                    ?: return "ERROR: manual mode tanpa wallet aktif — pilih lewat set_active_wallet"
                listOf(active)
            }
            else -> all.filter { it.address in eligibleAddr }
        }
        if (targets.isEmpty()) return "ERROR: tidak ada wallet eligible untuk klaim"

        var ok = 0
        var fail = 0
        if (targets.size == 1) {
            if (engine.faucet.singleClaim(targets.first())) ok++ else fail++
        } else {
            coroutineScope {
                val sem = Semaphore(4)
                val jobs = targets.map { w ->
                    async {
                        sem.withPermit {
                            if (engine.faucet.singleClaim(w)) 1 else 0
                        }
                    }
                }
                jobs.forEach { j ->
                    when (j.await()) { 1 -> ok++; else -> fail++ }
                }
            }
        }
        store.saveWallets(all)
        return "Klaim faucet selesai: $ok sukses, $fail gagal dari ${targets.size} wallet."
    }

    /** refill_wallets: refill serial semua wallet eligible (atau satu address). */
    private suspend fun refillWallets(address: String?): String {
        val cfg = settings.snapshot()
        if (address != null) {
            val w = store.loadWallets().find { it.address == address }
                ?: return "ERROR: wallet $address tidak ditemukan"
            val done = engine.faucet.singleClaim(w)
            return if (done) "Refill ${short(address)} sukses." else "Refill ${short(address)} gagal (cek log)."
        }
        // v1.11: lewat orchestrator.refillTask — masuk mutex manual (tidak
        // balapan dengan task manual lain) + mode eksekusi proxy/serial.
        val r = engine.orchestrator.refillTask()
        val total = AccountMode.select(cfg, store).size
        return "Refill selesai: ${r.okCount}/$total wallet sukses."
    }

    /** list_miner_offers: offers usable saat ini. */
    private suspend fun listMinerOffers(): String {
        val cfg = settings.snapshot()
        val offers = engine.agent.fetchOffers(null).filter { engine.agent.offerUsable(it, cfg) }
        if (offers.isEmpty()) return "Tidak ada offer miner usable saat ini."
        val sb = StringBuilder("Offers miner aktif (${offers.size}):\n")
        for (o in offers.sortedBy { it.minEscrow }.take(20)) {
            sb.append(
                "- id=${o.id} miner=${short(o.miner)} minEscrow=%.2f maxDur=${o.maxDurationSec}s exp=${o.expiresAt ?: "-"}\n"
                    .format(o.minEscrow),
            )
        }
        return sb.toString().trim()
    }

    /** buy_miner_slot: beli sesi via PlanItem + runSession. */
    private suspend fun buyMinerSlot(offerId: String, walletAddress: String?): String {
        val cfg = settings.snapshot()
        // v1.15: gate toggle tugas — pesan ramah sebelum jalur runSession
        // (yang juga digate di AgentEngine dengan status "disabled").
        if (!cfg.taskSpendEnabled) {
            return "ERROR: tugas \"Belanja Miner\" OFF (toggle di Dashboard/Worker) — belanja tidak " +
                "dieksekusi. Nyalakan lewat set_task_toggles {\"buy_miner\": true} bila user meminta."
        }
        val offers = engine.agent.fetchOffers(null).filter { engine.agent.offerUsable(it, cfg) }
        val offer = offers.find { it.id == offerId }
            ?: return "ERROR: offer_id \"$offerId\" tidak ditemukan/usable. Jalankan list_miner_offers dulu."

        val eligible = AccountMode.select(cfg, store)
        val wallet: Wallet = if (walletAddress != null) {
            eligible.find { it.address == walletAddress }
                ?: return "ERROR: wallet $walletAddress tidak eligible (mode ${cfg.accountMode})"
        } else {
            // pilih otomatis: wallet eligible pertama dengan saldo live cukup
            var found: Wallet? = null
            for (w in eligible) {
                val bal = engine.agent.liveBalanceFlop(w.address)
                val spend = engine.agent.computeSpend(bal, offer.minEscrow, cfg)
                if (spend != null) { found = w; break }
            }
            found ?: return "ERROR: tidak ada wallet eligible dengan saldo cukup untuk escrow %.2f FLOP".format(offer.minEscrow)
        }

        val balance = engine.agent.liveBalanceFlop(wallet.address)
        val spend = engine.agent.computeSpend(balance, offer.minEscrow, cfg)
            ?: return "ERROR: saldo wallet #${wallet.id} (%.4f) tidak cukup untuk escrow %.2f + reserve %.2f"
                .format(balance, offer.minEscrow, cfg.agentSpendReserve)

        val item = AgentEnginePlan(wallet, balance, spend, offer)
        val res = engine.agent.runSession(item, "AI buy_miner_slot")
        return if (res.ok) {
            "Sesi BERHASIL: miner ${short(offer.miner)}, wallet #${wallet.id}, spend %.4f FLOP, voucher delta %s."
                .format(spend, res.voucherDelta?.let { "%.4f".format(it) } ?: "n/a")
        } else {
            "Sesi GAGAL (${res.status}): ${res.error ?: "tidak ada detail"}. Spend direncanakan %.4f FLOP.".format(spend)
        }
    }

    /** Alias tipis agar PlanItem bisa dibangun tanpa meng-copy data class engine. */
    private fun AgentEnginePlan(
        wallet: Wallet,
        balance: Double,
        spend: Double,
        offer: com.flop.airdrop.engine.AgentEngine.Offer,
    ): com.flop.airdrop.engine.AgentEngine.PlanItem =
        com.flop.airdrop.engine.AgentEngine.PlanItem(wallet, balance, spend, offer, "planned")

    /** get_miner_watch_status. */
    private fun minerWatchStatus(): String {
        val s = engine.minerWatch.status.value
        val sb = buildString {
            append("Miner watch: running=${s.running}, miner KOSONG=${s.freeCount}, total=${s.miners.size}\n")
            append("Auto-spend: ${s.autoSpendOkCount} ok dari ${s.autoSpendCount} percobaan\n")
            if (s.lastAutoSpendInfo != null) append("Terakhir: ${s.lastAutoSpendInfo}\n")
            for (m in s.miners.take(15)) {
                append("- ${short(m.miner)} state=${m.state} offers=${m.offers} minEscrow=${m.minEscrow ?: "-"}\n")
            }
        }
        return sb.trim()
    }

    /** get_settings. */
    private suspend fun getSettings(): String {
        val cfg = settings.snapshot()
        return buildString {
            append("PENGATURAN SAAT INI\n")
            append("- account mode: ${cfg.accountMode} (aktif: ${if (cfg.activeWalletAddress.isEmpty()) "-" else cfg.activeWalletAddress})\n")
            append("- autorun: ${cfg.autorun} (interval ${cfg.autorunIntervalSec}s)\n")
            append("- agent: model=${cfg.agentModel}, batas penawaran=%.2f, min=%.2f, reserve=%.2f, concurrency=${cfg.agentConcurrency}\n".format(cfg.agentOfferMaxEscrow, cfg.agentMinFlop, cfg.agentSpendReserve))
            append("- miner watch: enabled=${cfg.minerWatchEnabled} interval=${cfg.minerWatchIntervalSec}s autoSpend=${cfg.minerAutoSpend} autoSpendFlop=%.2f\n".format(cfg.minerAutoSpendFlop))
            append("- faucet: maxRounds=${cfg.faucetMaxRounds}, delay=${cfg.requestDelaySec}s, retry=${cfg.maxRetryAttempts}, proxy=${cfg.useProxy}\n")
            append("- AI: enabled=${cfg.aiEnabled}, provider=${cfg.aiProvider}\n")
        }
    }

    /** set_spend_settings. */
    private suspend fun setSpendSettings(args: Args): String {
        val offerMax = args.double("offer_max_escrow")
        val minFlop = args.double("min_flop")
        val autoSpend = args.double("auto_spend_flop")
        if (offerMax == null && minFlop == null && autoSpend == null) {
            return "ERROR: tidak ada arg dikenal (offer_max_escrow, min_flop, auto_spend_flop)"
        }
        val sb = StringBuilder("Pengaturan spend diubah:")
        if (offerMax != null) { settings.setAgentOfferMaxEscrow(offerMax); sb.append(" offer_max_escrow=%.2f".format(offerMax)) }
        if (minFlop != null) { settings.setAgentMinFlop(minFlop); sb.append(" min_flop=%.2f".format(minFlop)) }
        if (autoSpend != null) { settings.setMinerAutoSpendFlop(autoSpend); sb.append(" auto_spend_flop=%.2f".format(autoSpend)) }
        LogHub.ok("AI aksi set_spend_settings: ${sb.toString().substringAfter(":")}")
        return sb.toString()
    }

    /** get_logs. */
    private fun getLogs(last: Int): String {
        val n = last.coerceIn(1, 100)
        val logs = LogHub.logs.value.takeLast(n)
        if (logs.isEmpty()) return "Log kosong."
        return logs.joinToString("\n") { it.line }.let { "Log terakhir ($n):\n$it" }
    }

    /** get_airdrop_readiness dari data store. */
    private suspend fun airdropReadiness(): String {
        val wallets = store.loadWallets()
        val balances = store.loadBalances()
        val states = store.loadClaimStates()
        val runs = readAgentRuns()
        val totalFlop = balances.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        val faucetOk = states.values.count { it.success }
        val faucetAttempted = states.values.count { it.attempts > 0 || it.success || it.failed }
        val spendOk = runs.count { it.kind == "session" && (it.status == "verified" || it.status == "ok") }
        val firstCreated = wallets.minByOrNull { it.createdAt }?.createdAt
        val activeDays = firstCreated?.let { c ->
            try {
                val start = java.time.Instant.parse(c)
                val now = java.time.Instant.now()
                java.time.Duration.between(start, now).toDays().coerceAtLeast(0)
            } catch (e: Exception) { null }
        }
        val withDid = wallets.count { it.did != null }
        return buildString {
            append("KESIAPAN AIRDROP\n")
            append("- jumlah wallet: ${wallets.size} ($withDid dengan DID)\n")
            append("- total saldo: %.4f FLOP\n".format(totalFlop))
            append("- klaim faucet sukses: $faucetOk wallet (dicoba: $faucetAttempted)\n")
            append("- spend sesi sukses: $spendOk run\n")
            append("- hari aktif: ${activeDays ?: 0} (sejak ${firstCreated ?: "-"})\n")
            append("- run_state: ${store.loadRunState().status}\n")
        }
    }

    // ================= v1.14.3: AI belanja advisor =================

    /**
     * get_spend_advice: jalankan SpendAdvisor atas data live (offers usable +
     * saldo live per wallet eligible + voucher tersimpan + riwayat voucher
     * dari agent_runs.jsonl) lewat MinerWatchEngine.adviseOnce (data
     * dikumpulkan satu tempat, dipakai drain & UI juga). Tidak membeli.
     * Return teks ringkas berisi seluruh field keputusan untuk model AI.
     */
    private suspend fun getSpendAdvice(): String {
        val adv = try {
            engine.minerWatch.adviseOnce()
        } catch (e: Exception) {
            return "ERROR: advisor gagal — ${e.message ?: e.javaClass.simpleName}"
        }
        return adviceText(adv)
    }

    /**
     * buy_best_miner: minta saran advisor dulu — BUY → belanjakan offer
     * terpilih via jalur belanja yang ada (pola buyMinerSlot: wallet eligible
     * otomatis / arg address, computeSpend minimal, runSession);
     * SKIP/WAIT → TIDAK membeli, alasan dikembalikan ke model.
     */
    private suspend fun buyBestMiner(walletAddress: String?): String {
        val cfg = settings.snapshot()
        val adv = try {
            engine.minerWatch.adviseOnce()
        } catch (e: Exception) {
            return "ERROR: advisor gagal — ${e.message ?: e.javaClass.simpleName}"
        }
        if (adv.decide != "BUY" || adv.offerId == null) {
            return "TIDAK MEMBELI (advisor ${adv.decide}): ${adv.alasan}"
        }
        // Bimbing ke jalur belanja existing (buyMinerSlot sudah menangani
        // pilihan wallet + saldo + PlanItem + runSession) — hasil sesi nyata
        // (voucher delta) dilaporkan ke model, bukan hanya rencana.
        val res = buyMinerSlot(adv.offerId, walletAddress)
        return "Advisor BUY → eksekusi. ${adviceText(adv)}\n$res"
    }

    /** Format teks ringkas satu advice (dipakai get_spend_advice & chat). */
    private fun adviceText(adv: com.flop.airdrop.engine.SpendAdvisor.SpendAdvice): String = buildString {
        append("SARAN BELANJA (advisor)\n")
        append("- keputusan: ${adv.decide}\n")
        if (adv.miner != null) append("- offer terbaik: miner ${short(adv.miner)} id=${adv.offerId} (index ${adv.offerIndex})\n")
        append("- alasan: ${adv.alasan}\n")
        append("- skor: ${adv.skor}/100 • risiko: ${adv.riskLevel}\n")
        append(
            "- estimasi imbal: %s • untung: %s • sisa saldo: %s\n".format(
                adv.estimasiImbal?.let { "%.2f FLOP".format(it) } ?: "n/a",
                adv.estimasiUntung?.let { "%.2f FLOP".format(it) } ?: "n/a",
                adv.sisaSaldo?.let { "%.2f FLOP".format(it) } ?: "n/a",
            )
        )
        append("- total saldo sekarang: %.2f FLOP".format(adv.totalSaldo))
    }.trim()

    /** Baca agent_runs.jsonl defensif (baris-per-baris JSON record). */
    private fun readAgentRuns(): List<AgentRunRecord> {
        val f = store.agentRunsFile
        if (!f.exists()) return emptyList()
        return try {
            f.readLines().mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                try {
                    json.decodeFromString(AgentRunRecord.serializer(), line)
                } catch (e: Exception) { null }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ================= v1.14.4: kontrol penuh wallet =================

    /**
     * generate_wallets: tambah [count] wallet baru lewat jalur engine yang
     * sama dengan tombol Generate tab Wallets (WalletManager.ensureWallets —
     * mode one-seed/master dari settings, DID autogen, UA assignment, backup;
     * alur ui/screens/WalletsScreen.runLegacyGenerate). Baca ulang daftar
     * wallet DI DALAM mutex supaya penjumlahan target akurat saat dua sesi
     * AI generate bersamaan (mutex ManualOps juga mencegah balapan dengan
     * klaim/refill/recovery yang iterasi wallets.json).
     */
    private suspend fun generateWallets(count: Int): String {
        val n = count.coerceIn(1, 100)
        val cfg = settings.snapshot()
        val res = engine.manualOps.runUnderMutex("wallet", null) {
            val before = store.loadWallets()
            val after = engine.walletManager.ensureWallets(
                targetCount = before.size + n,
                oneSeedPerWallet = cfg.oneSeedPerWallet,
                masterMnemonic = cfg.masterMnemonic.ifBlank { null },
                didAutogen = cfg.didAutogen,
                didStorePrivateKey = cfg.didStorePrivateKey,
                backup = cfg.backupOnOverwrite,
            )
            Pair(before.size, after)
        }
        val (beforeCount, after) = res
        val made = (after.size - beforeCount).coerceAtLeast(0)
        // v1.14.4: refresh ringkasan saldo dashboard (pola reload() tab Wallets
        // setelah generate — angka "jumlah wallet" ikut segar).
        try { engine.refreshBalancesAfterJob() } catch (_: Exception) {}
        LogHub.ok("AI aksi generate_wallets: $made wallet baru (total ${after.size})")
        val seedMode = if (cfg.oneSeedPerWallet || cfg.masterMnemonic.isBlank()) {
            "one-seed (mnemonic unik per wallet)"
        } else "master//N (mnemonic master + derivasi)"
        return buildString {
            append("Generate selesai: $made wallet baru dibuat (total ${after.size} wallet).\n")
            append("- mode seed: $seedMode\n")
            append("- DID autogen: ${if (cfg.didAutogen) "ya" else "tidak"}\n")
            if (made > 0) append("- alamat baru:${addressList(after.takeLast(made))}")
            else append("- tidak ada wallet baru (target sudah terpenuhi).")
        }
    }

    /**
     * import_wallet: import wallet dari teks (mnemonic polos per baris /
     * mnemonic,address / JSON) lewat WalletManager.importFromText — jalur
     * yang sama dengan Import teks WalletImportActivity (dedup address +
     * mnemonic terhadap existing, DID autogen, UA assignment, save bila ada
     * yang masuk). Setelah sukses, set alamat own-wallet recovery di-refresh
     * (pola commitImport UI — tanpa itu verifikasi on-chain bisa false-confirm).
     */
    private suspend fun importWallet(text: String?): String {
        if (text.isNullOrBlank()) {
            return "ERROR: arg mnemonic wajib diisi (mnemonic, mnemonic,address, atau JSON wallet)"
        }
        val cfg = settings.snapshot()
        val (imported, skipped, existing) = engine.manualOps.runUnderMutex("wallet", null) {
            val existing = store.loadWallets()
            val counts = engine.walletManager.importFromText(
                text, existing, cfg.didAutogen, cfg.didStorePrivateKey,
            )
            Triple(counts.first, counts.second, existing)
        }
        if (imported > 0) {
            try {
                engine.recovery.ownWalletAddresses = existing.map { it.address }.toSet()
            } catch (_: Exception) {}
        }
        LogHub.ok("AI aksi import_wallet: $imported baru, $skipped dilewati")
        return buildString {
            append("Import selesai: $imported wallet baru, $skipped dilewati (dedup/invalid).\n")
            if (imported > 0) append("- alamat baru:${addressList(existing.takeLast(imported))}")
            append("- set alamat recovery own-wallet: ${if (imported > 0) "di-refresh" else "tidak berubah"}")
        }.trim()
    }

    /**
     * delete_wallet: DESTRUKTIF — hapus satu wallet (filter daftar +
     * saveWallets dengan backup), bersihkan balances/vouchers/claim-state
     * alamat itu, lalu refresh set alamat own-wallet recovery. Tidak ada
     * jalur hapus di UI, jadi pola mutasi mengikuti performOverwriteGenerate
     * (WalletsScreen): backup lalu tulis daftar baru. Dijalankan di bawah
     * mutex manual agar tidak balapan dengan operasi lain yang membaca
     * wallets.json.
     */
    private suspend fun deleteWallet(address: String?): String {
        val addr = address?.trim()?.ifEmpty { null }
            ?: return "ERROR: arg address wajib diisi"
        val removed = engine.manualOps.runUnderMutex("wallet", null) {
            val all = store.loadWallets()
            val target = all.find { it.address == addr }
            if (target != null) {
                val remaining = all.filter { it.address != addr }
                // backup lalu timpa wallets.json tanpa wallet tsb.
                store.saveWallets(remaining, backup = true)
                // bersihkan data turunan wallet tsb (balances/vouchers/claim-state).
                val balances = store.loadBalances()
                if (balances.containsKey(addr)) store.saveBalances(balances - addr)
                val vouchers = store.loadVouchers()
                if (vouchers.containsKey(addr)) store.saveVouchers(vouchers - addr)
                val states = store.loadClaimStates()
                if (states.containsKey(addr)) store.saveClaimStates(states - addr)
                // refresh set alamat own-wallet recovery (false-confirm guard).
                try {
                    engine.recovery.ownWalletAddresses = remaining.map { it.address }.toSet()
                } catch (_: Exception) {}
                target
            } else null
        }
        if (removed == null) return "ERROR: wallet $addr tidak ditemukan"
        LogHub.warn("AI aksi delete_wallet: #${removed.id} $addr DIHAPUS")
        return buildString {
            append("Wallet DIHAPUS: #${removed.id} ${removed.address}\n")
            append("- sisa wallet: ${store.loadWallets().size}\n")
            append("- balances/vouchers/claim-state alamat ini dibersihkan.\n")
            append("- set alamat recovery own-wallet di-refresh.\n")
            append("DESTRUKTIF: mnemonic wallet ini tidak bisa dipulihkan kecuali ada export/backup sebelumnya.")
        }
    }

    /**
     * export_wallets: render export wallet ke teks via WalletIo.export —
     * jalur yang sama dengan WalletExportActivity (mode FULL_ENCRYPTED
     * mengenkripsi mnemonic enc:v2; PLAINTEXT/CSV/WITH_BALANCE/MINER_SPEND_FLOP
     * memuat SEED PHRASE POLOS). Hasil dikembalikan ke model sebagai teks
     * (preview 1500 karakter pertama + panjang penuh + jumlah wallet) — app
     * TIDAK menulis file dari sini. Subset mode WITH_BALANCE/MINER_SPEND_FLOP
     * memakai balances.json + alamat jurnal spend sukses
     * (WalletIo.minerSpentAddresses).
     */
    private suspend fun exportWallets(mode: String?): String {
        val m = (mode ?: "full_encrypted").lowercase().trim()
        val em = when (m) {
            "full_encrypted", "encrypted", "full" -> WalletIo.ExportMode.FULL_ENCRYPTED
            "plaintext", "plain" -> WalletIo.ExportMode.PLAINTEXT
            "csv" -> WalletIo.ExportMode.CSV
            "with_balance", "balance" -> WalletIo.ExportMode.WITH_BALANCE
            "miner_spend_flop", "minerspend" -> WalletIo.ExportMode.MINER_SPEND_FLOP
            else -> return "ERROR: mode \"$m\" tidak dikenal — " +
                "valid: full_encrypted|plaintext|csv|with_balance|miner_spend_flop"
        }
        val wallets = store.loadWallets()
        if (wallets.isEmpty()) return "ERROR: tidak ada wallet untuk diexport"
        val balances = store.loadBalances()
        // alamat yang pernah belanja miner (jurnal spend) untuk mode subset.
        val spentAddresses = try {
            WalletIo.minerSpentAddresses(engine.spendJournal.entries.value)
        } catch (e: Exception) {
            emptySet<String>()
        }
        val subset = WalletIo.filterForMode(wallets, em, balances, spentAddresses)
        if (subset.isEmpty()) {
            return "TIDAK MENGEKSPOR: tidak ada wallet yang cocok untuk mode $m " +
                "(dari ${wallets.size} wallet) — file/konten tidak dibuat."
        }
        val content = WalletIo.export(wallets, em, balances, spentAddresses)
        LogHub.warn("AI aksi export_wallets: mode=$m, ${subset.size} wallet")
        return buildString {
            append("EXPORT WALLET (mode=$m)\n")
            append("- jumlah wallet: ${subset.size} (dari ${wallets.size})\n")
            append("- panjang konten: ${content.length} karakter\n")
            if (em == WalletIo.ExportMode.FULL_ENCRYPTED) {
                append("- mnemonic dienkripsi enc:v2 (keystorePassword ikut tertulis di file).\n")
            } else {
                append("- PERINGATAN: konten memuat SEED PHRASE POLOS — sangat rahasia, " +
                    "jangan dibagikan; khusus migrasi antar device, hapus setelah dipindah.\n")
            }
            append("PREVIEW (1500 karakter pertama):\n${content.take(1500)}")
        }
    }

    /**
     * get_wallet_detail: satu wallet + saldo + voucher + status klaim.
     * include_seed=true mengembalikan mnemonic PLAINTEXT (full akses yang
     * diminta; mnemonic sudah terdekripsi di memori oleh store.loadWallets).
     */
    private suspend fun walletDetail(address: String?, includeSeed: Boolean): String {
        val addr = address?.trim()?.ifEmpty { null }
            ?: return "ERROR: arg address wajib diisi"
        val wallets = store.loadWallets()
        val w = wallets.find { it.address == addr }
            ?: return "ERROR: wallet $addr tidak ditemukan"
        val index = wallets.sortedBy { it.id }.indexOfFirst { it.id == w.id }
        val bal = store.loadBalances()[addr]
        val vch = store.loadVouchers()[addr]
        val st = store.loadClaimStates()[addr]
        return buildString {
            append("DETAIL WALLET #${w.id}\n")
            append("- address: ${w.address}\n")
            append("- index (urut id): $index, derivation: ${w.derivation?.toString() ?: "-"}\n")
            append("- DID: ${w.did ?: "tidak ada"}\n")
            append("- mnemonic: ${if (w.mnemonic != null) "tersimpan (terdekripsi di memori)" else "tidak ada"}\n")
            if (includeSeed) {
                if (w.mnemonic != null) {
                    append("- SEED PLAINTEXT (RAHASIA — jangan dibagikan): ${w.mnemonic}\n")
                } else {
                    append("- SEED: tidak tersedia (wallet tanpa mnemonic)\n")
                }
            }
            append("- saldo (balances.json): ${bal?.flop ?: "?"} FLOP" +
                (bal?.error?.let { " (err: ${it.take(40)})" } ?: "") + "\n")
            append("- voucher (vouchers.json): " +
                (vch?.voucherFlop?.let { "%.4f FLOP".format(it) } ?: "-") +
                (vch?.checkedAt?.let { " (cek ${it.take(19)})" } ?: "") + "\n")
            if (st != null) {
                append("- klaim faucet: success=${st.success}, failed=${st.failed}, " +
                    "attempts=${st.attempts}, tx=${st.txHash ?: "-"}, terakhir=${st.lastAt ?: "-"}\n")
            } else {
                append("- klaim faucet: belum ada state (state.json)\n")
            }
            append("- dibuat: ${w.createdAt}")
        }
    }

    // ================= v1.14.4: kontrol worker & transfer =================

    /**
     * worker_start: jalankan task menunggu-selesai lewat jalur tombol tab
     * Worker (ManualTaskOrchestrator.faucetTask/refillTask — mutex ManualOps;
     * ManualOps.refreshBalances — guarded; cek voucher dibungkus mutex manual
     * yang sama karena FaucetEngine.checkAllVouchers tidak punya guard sendiri).
     * Guard "sudah jalan": operasi manual aktif → tolak seketika (bukan antre),
     * supaya dua sesi AI tidak menumpuk task berat.
     */
    private suspend fun workerStart(task: String?): String {
        val t = (task ?: "").lowercase().trim()
        if (t.isEmpty()) return "ERROR: arg task wajib diisi (claim|refill|balances|voucher)"
        val busy = engine.manualOps.state.value.busyKind
        if (busy != null) {
            return "ERROR: operasi manual \"$busy\" sedang berjalan — tunggu selesai " +
                "(pantau get_task_progress) atau panggil worker_stop"
        }
        val running = engine.orchestrator.progress.value?.running == true
        if (running) {
            return "ERROR: task orchestrator masih berjalan — tunggu selesai " +
                "(pantau get_task_progress) atau panggil worker_stop"
        }
        LogHub.info("AI aksi worker_start: $t")
        return when (t) {
            "claim", "faucet" -> {
                val r = engine.orchestrator.faucetTask()
                "Task claim selesai (${r.mode.name}): ${r.message}"
            }
            "refill" -> {
                val r = engine.orchestrator.refillTask()
                "Task refill selesai (${r.mode.name}): ${r.message}"
            }
            "balances", "saldo" -> {
                val r = engine.manualOps.refreshBalances()
                if (r.ok) "Cek saldo selesai: ${r.message}" else "ERROR: ${r.message}"
            }
            "voucher" -> {
                val v = engine.manualOps.runUnderMutex("voucher", null) {
                    engine.faucet.checkAllVouchers(onProgress = { _, _ -> })
                }
                "Cek voucher selesai: ${v.size} wallet, total %.4f FLOP.".format(v.values.sum())
            }
            else -> "ERROR: task \"$t\" tidak dikenal — valid: claim|refill|balances|voucher"
        }
    }

    /**
     * worker_stop: pola tombol Stop TaskManualCard — minta stop kooperatif ke
     * ManualOps DAN orchestrator; berhenti di titik aman berikutnya.
     */
    private fun workerStop(): String {
        val busy = engine.manualOps.state.value.busyKind
        val p = engine.orchestrator.progress.value
        engine.manualOps.requestStop()
        engine.orchestrator.requestStop()
        LogHub.warn("AI aksi worker_stop: stop diminta (busy=${busy ?: "tidak ada"})")
        return buildString {
            append("Stop diminta ke worker & orchestrator — operasi berhenti di titik " +
                "aman berikutnya (hasil parsial tetap tersimpan).\n")
            append("- operasi manual berjalan: ${busy ?: "tidak ada"}\n")
            if (p != null && p.running) {
                append("- task orchestrator: ${p.kind.name} ${p.done}/${p.total}")
            }
        }.trim()
    }

    /**
     * transfer_flop: kirim FLOP lewat ManualOps.spendFlop — jalur tombol
     * "Kirim / Transfer FLOP" (mutex manual + jurnal RecoveryEngine + verifikasi
     * on-chain; alur ui/screens/TransferScreen). from kosong → wallet aktif
     * (manual mode) / wallet eligible pertama dengan saldo cukup (automatic).
     */
    private suspend fun transferFlop(amount: Double?, toAddress: String?, fromAddress: String?): String {
        val amt = amount ?: return "ERROR: arg amount (double FLOP) wajib diisi"
        val to = toAddress?.trim()?.ifEmpty { null }
            ?: return "ERROR: arg to_address wajib diisi"
        if (amt <= 0.0) return "ERROR: amount harus > 0 (dapat: $amt)"
        val r = engine.manualOps.spendFlop(
            address = fromAddress?.trim()?.ifEmpty { null },
            destAddress = to,
            amountFlop = amt,
        )
        return if (r.ok) {
            LogHub.ok("AI aksi transfer_flop: %.6f FLOP → %s…".format(amt, to.take(8)))
            buildString {
                append(r.message)
                r.txHash?.let { append("\n- txHash: $it") }
            }
        } else {
            "ERROR: ${r.message}"
        }
    }

    /**
     * v1.17: send_flop_batch — kirim massal via [com.flop.airdrop.engine.SendEngine]
     * (pane Kirim FLOP). Mode "all_to_one" (to_address) / "batch_20" & "one_to_many"
     * (to_addresses — newline/koma). Validasi minimal di sini; validasi level-spec
     * (wallet kosong, arg wajib) tetap di SendEngine.validateSpec.
     */
    private suspend fun sendFlopBatch(args: Args): String {
        val modeStr = args.str("mode")?.lowercase()?.trim()
            ?: return "ERROR: arg mode (all_to_one|batch_20|one_to_many) wajib diisi"
        val mode = when (modeStr) {
            "all_to_one" -> com.flop.airdrop.engine.SendEngine.SendMode.ALL_TO_ONE
            "batch_20" -> com.flop.airdrop.engine.SendEngine.SendMode.BATCH_20_TO_LIST
            "one_to_many" -> com.flop.airdrop.engine.SendEngine.SendMode.ONE_TO_MANY
            else -> return "ERROR: mode harus \"all_to_one\", \"batch_20\" atau \"one_to_many\" (dapat: $modeStr)"
        }
        val toAddress = args.str("to_address")?.trim()?.ifEmpty { null }
        val recipients = args.str("to_addresses")
            ?.split("\n", ",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val amount = args.double("amount")
        val maxSaldo = args.bool("max_saldo") ?: false

        // Validasi minimal: dest/recipients sesuai mode; amount>0 atau max_saldo.
        when (mode) {
            com.flop.airdrop.engine.SendEngine.SendMode.ALL_TO_ONE -> {
                if (toAddress == null) return "ERROR: arg to_address wajib untuk mode all_to_one"
            }
            com.flop.airdrop.engine.SendEngine.SendMode.BATCH_20_TO_LIST,
            com.flop.airdrop.engine.SendEngine.SendMode.ONE_TO_MANY -> {
                if (recipients.isEmpty()) {
                    return "ERROR: arg to_addresses (daftar alamat, newline/koma) wajib untuk mode $modeStr"
                }
            }
        }
        if (!maxSaldo && (amount == null || amount <= 0.0)) {
            return "ERROR: arg amount (number > 0) wajib kecuali max_saldo=true"
        }

        val cfg = settings.snapshot()
        val spec = com.flop.airdrop.engine.SendEngine.SendSpec(
            mode = mode,
            destAddress = toAddress,
            recipients = recipients,
            amountFlop = amount,
            maxSaldo = maxSaldo,
        )
        val summary = engine.sendEngine.runSend(spec, AccountMode.select(cfg, store))
        LogHub.ok(
            "AI aksi send_flop_batch ($modeStr): ${summary.okCount}/${summary.okCount + summary.failCount} " +
                "sukses, total %.6f FLOP".format(summary.totalSentFlop),
        )
        return if (summary.error != null) {
            "ERROR: ${summary.error}"
        } else {
            buildString {
                append(
                    "send_flop_batch ($modeStr): ${summary.okCount}/${summary.okCount + summary.failCount} " +
                        "sukses (${summary.skipCount} dilewati), total %.6f FLOP".format(summary.totalSentFlop),
                )
                summary.feeEstimateFlop?.let {
                    append("\n- fee estimasi: %.6f FLOP/tx".format(it))
                }
                summary.firstTxHash?.let { append("\n- txHash pertama: $it") }
                if (summary.stopped) append("\n- dihentikan (hasil parsial)")
            }
        }
    }

    // ================= v1.14.4: pengaturan AI & app via AI =================

    /**
     * set_ai_settings: tulis konfigurasi provider AI (pola setter AiPane).
     * Password/key diset tapi TIDAK di-echo di teks hasil. Arg model ditulis
     * ke field model provider EFEKTIF (arg provider, atau provider aktif saat
     * ini) — persis logika AiPane "setAiOpenCodeModel / setAiOpenRouterModel".
     */
    private suspend fun setAiSettings(args: Args): String {
        val provider = args.str("provider")?.lowercase()?.trim()
        val model = args.str("model")?.trim()
        val ocUrl = args.str("opencode_url")?.trim()
        val ocPassword = args.str("opencode_password")
        val orKey = args.str("openrouter_key")?.trim()
        val maxSteps = args.int("max_tool_steps")
        if (provider == null && model == null && ocUrl == null &&
            ocPassword == null && orKey == null && maxSteps == null) {
            return "ERROR: tidak ada arg dikenal (provider, model, opencode_url, " +
                "opencode_password, openrouter_key, max_tool_steps)"
        }
        if (provider != null && provider != "opencode" && provider != "openrouter") {
            return "ERROR: provider harus \"opencode\" atau \"openrouter\""
        }
        val effModelProvider = provider ?: settings.snapshot().aiProvider
        val sb = StringBuilder("Pengaturan AI diubah:")
        if (provider != null) { settings.setAiProvider(provider); sb.append(" provider=$provider") }
        if (model != null) {
            if (effModelProvider == "opencode") {
                settings.setAiOpenCodeModel(model); sb.append(" model_opencode=$model")
            } else {
                settings.setAiOpenRouterModel(model); sb.append(" model_openrouter=$model")
            }
        }
        if (ocUrl != null) { settings.setAiOpenCodeUrl(ocUrl); sb.append(" opencode_url=$ocUrl") }
        if (ocPassword != null) { settings.setAiOpenCodePassword(ocPassword); sb.append(" opencode_password=diset") }
        if (orKey != null) { settings.setAiOpenRouterKey(orKey); sb.append(" openrouter_key=diset") }
        if (maxSteps != null) {
            val v = maxSteps.coerceIn(1, 30)
            settings.setAiMaxToolSteps(v); sb.append(" max_tool_steps=$v")
        }
        LogHub.ok("AI aksi set_ai_settings: ${sb.toString().substringAfter(":")}")
        return sb.toString()
    }

    /**
     * set_app_settings: tulis pengaturan app via setter DataStore yang ADA
     * di AppSettings (verifikasi: autorun, miner_watch_enabled, miner_auto_spend,
     * faucet_interval_sec → setLoopIntervalSec "loop_interval_sec" — interval
     * loop faucet). voucher_interval_sec & faucet_daily_start_hour/end_hour
     * TIDAK ada field/setter-nya — ditolak dengan daftar arg valid.
     */
    private suspend fun setAppSettings(args: Args): String {
        val autorun = args.bool("autorun")
        val minerWatchEnabled = args.bool("miner_watch_enabled")
        val minerAutoSpend = args.bool("miner_auto_spend")
        val faucetInterval = args.int("faucet_interval_sec")
        if (autorun == null && minerWatchEnabled == null && minerAutoSpend == null && faucetInterval == null) {
            return "ERROR: tidak ada arg dikenal (autorun, miner_watch_enabled, " +
                "miner_auto_spend, faucet_interval_sec) — voucher_interval_sec & " +
                "faucet_daily_start_hour/end_hour tidak tersedia di app"
        }
        val sb = StringBuilder("Pengaturan app diubah:")
        if (minerWatchEnabled != null) {
            settings.setMinerWatchEnabled(minerWatchEnabled)
            sb.append(" miner_watch_enabled=$minerWatchEnabled")
        }
        if (minerAutoSpend != null) {
            settings.setMinerAutoSpend(minerAutoSpend)
            sb.append(" miner_auto_spend=$minerAutoSpend")
        }
        if (faucetInterval != null) {
            val v = faucetInterval.coerceAtLeast(1)
            settings.setLoopIntervalSec(v)
            sb.append(" faucet_interval_sec=$v")
        }
        if (autorun != null) {
            settings.setAutorun(autorun)
            sb.append(" autorun=$autorun")
            // pola set_autorun: flag saja tidak membangunkan loop yang belum
            // jalan — panggil start()/stop() eksplisit (best-effort).
            try {
                val ar = com.flop.airdrop.FlopApp.instance.autorun
                if (autorun) ar.start() else ar.stop()
            } catch (_: Exception) {
                // instance belum siap (mis. JVM test) / race boot — flag tetap
                // tersimpan; loop berikutnya membacanya.
            }
        }
        LogHub.ok("AI aksi set_app_settings: ${sb.toString().substringAfter(":")}")
        return sb.toString()
    }

    // ================= v1.14.4: monitoring progress & proxy =================

    /**
     * get_task_progress: progres task manual + worker faucet. Sumber: state
     * ManualOps (busyKind + hasil terakhir), progress orchestrator (TaskFlow),
     * run_state.json. Sifatnya murni baca — aman dipanggil paralel.
     */
    // v1.15: suspend — perlu settings.snapshot() untuk baris toggle tugas.
    private suspend fun taskProgress(): String {
        val p = engine.orchestrator.progress.value
        val m = engine.manualOps.state.value
        val rs = store.loadRunState()
        val fs = engine.faucet.status.value
        val cfg = settings.snapshot()
        return buildString {
            append("PROGRES TASK\n")
            append("- worker faucet: ${fs.name} (run_state: ${rs.status}, " +
                "cursor ${rs.cursor}/${rs.total}, cycle ${rs.cycle})\n")
            append("- operasi manual: ${m.busyKind ?: "idle"}" +
                (m.busyAddress?.let { " (${short(it)})" } ?: "") + "\n")
            // v1.15: toggle tugas (status enable/disable per tugas).
            append("- toggle tugas: faucet=${if (cfg.taskFaucetEnabled) "ON" else "OFF"}, " +
                "buy=${if (cfg.taskSpendEnabled) "ON" else "OFF"}, " +
                "refill=${if (cfg.taskRefillEnabled) "ON" else "OFF"}, " +
                "recovery=${if (cfg.taskRecoveryEnabled) "ON" else "OFF"}, " +
                "voucher=${if (cfg.taskVoucherEnabled) "ON" else "OFF"}, " +
                "saldo=${if (cfg.taskBalanceCheckEnabled) "ON" else "OFF"}\n")
            m.last?.let {
                append("- hasil terakhir: [${it.kind}] ${if (it.ok) "OK" else "GAGAL"} ${it.message}\n")
            }
            if (p == null) {
                append("- task orchestrator: idle (belum ada task sejak start app)\n")
            } else {
                append("- task: ${p.kind.name}, running=${p.running}, mode=${p.mode?.name ?: "-"}\n")
                append("- progres: ${p.done}/${p.total} (index ${p.currentIndex})\n")
                if (p.statusLine.isNotBlank()) append("- status: ${p.statusLine}\n")
                if (p.stopRequested) append("- STOP diminta\n")
                if (p.quotaExhausted) append("- kuota rotasi habis\n")
                p.warning?.let { append("- peringatan: $it\n") }
                if (p.perWallet.isNotEmpty()) {
                    append("- per wallet (${p.perWallet.size}):\n")
                    for (wp in p.perWallet.take(10)) {
                        append("  #${wp.walletId} ${short(wp.address)} ${wp.status.name}" +
                            (wp.message?.let { " ($it)" } ?: "") + "\n")
                    }
                    if (p.perWallet.size > 10) append("  …+${p.perWallet.size - 10} lainnya\n")
                }
            }
        }.trim()
    }

    // ================= v1.15: toggle tugas (parity Dashboard) =================

    /**
     * set_task_toggles: enable/disable tugas dari AI — setter yang sama dengan
     * Dashboard/Worker. OFF = tugas dilewati di SEMUA jalur eksekusi (manual,
     * worker, autorun, AI). Setidaknya satu arg boolean harus ada.
     */
    private suspend fun setTaskToggles(args: Args): String {
        val updates = mutableListOf<String>()
        args.bool("faucet")?.let {
            settings.setTaskFaucetEnabled(it)
            updates.add("faucet=${if (it) "ON" else "OFF"}")
        }
        args.bool("buy_miner")?.let {
            settings.setTaskSpendEnabled(it)
            updates.add("belanja=${if (it) "ON" else "OFF"}")
        }
        args.bool("refill")?.let {
            settings.setTaskRefillEnabled(it)
            updates.add("refill=${if (it) "ON" else "OFF"}")
        }
        args.bool("recovery")?.let {
            settings.setTaskRecoveryEnabled(it)
            updates.add("recovery=${if (it) "ON" else "OFF"}")
        }
        args.bool("voucher")?.let {
            settings.setTaskVoucherEnabled(it)
            updates.add("voucher=${if (it) "ON" else "OFF"}")
        }
        args.bool("balance_check")?.let {
            settings.setTaskBalanceCheckEnabled(it)
            updates.add("saldo=${if (it) "ON" else "OFF"}")
        }
        if (updates.isEmpty()) {
            return "ERROR: tidak ada arg yang dikenal — gunakan faucet/buy_miner/refill/" +
                "recovery/voucher/balance_check (boolean)"
        }
        LogHub.ok("AI aksi set_task_toggles: ${updates.joinToString()}")
        return "Toggle tugas diubah: ${updates.joinToString()}.\n${taskToggles()}"
    }

    /** get_task_toggles: status semua toggle + tugas yang sedang berjalan. */
    private suspend fun taskToggles(): String {
        val cfg = settings.snapshot()
        val m = engine.manualOps.state.value
        return buildString {
            append("TOGGLE TUGAS\n")
            append("- faucet: ${if (cfg.taskFaucetEnabled) "ON" else "OFF"}\n")
            append("- belanja miner: ${if (cfg.taskSpendEnabled) "ON" else "OFF"}\n")
            append("- refill: ${if (cfg.taskRefillEnabled) "ON" else "OFF"}\n")
            append("- recovery: ${if (cfg.taskRecoveryEnabled) "ON" else "OFF"}\n")
            append("- cek voucher: ${if (cfg.taskVoucherEnabled) "ON" else "OFF"}\n")
            append("- cek saldo: ${if (cfg.taskBalanceCheckEnabled) "ON" else "OFF"}\n")
            append("- sedang berjalan: ${m.busyKind ?: "tidak ada"}\n")
        }.trim()
    }

    /**
     * get_proxy_status: mode proxy + toggle per aktivitas + IP-guard +
     * rotasi pesawat — semua dari StateFlow/snapshot yang bersih (tidak ada
     * probing network baru).
     */
    // v1.14.4 (fix CI): suspend — settings.snapshot() hanya boleh dipanggil
    // dari coroutine; pemanggilnya di execute() memang suspend semua.
    private suspend fun proxyStatus(): String {
        val cfg = settings.snapshot()
        val guard = engine.ipGuard.state.value
        val rot = engine.airplane.state.value
        return buildString {
            append("STATUS PROXY & JARINGAN\n")
            append("- mode: ${if (cfg.useProxy) "PROXY AKTIF" else "direct (tanpa proxy)"}\n")
            append("- per aktivitas: faucet=${if (cfg.proxyFaucetEnabled) "ON (${cfg.proxyFaucetMode})" else "OFF"}, " +
                "spend=${if (cfg.proxySpendEnabled) "ON (${cfg.proxySpendMode})" else "OFF"}, " +
                "refill=${if (cfg.proxyRefillEnabled) "ON (${cfg.proxyRefillMode})" else "OFF"}, " +
                "recovery=${if (cfg.proxyRecoveryEnabled) "ON (${cfg.proxyRecoveryMode})" else "OFF"}\n")
            append("- ip-guard: enabled=${guard.enabled}, IP saat ini=${guard.currentIp ?: "-"}, " +
                "wallet=${guard.currentWallet?.let { short(it) } ?: "-"}, task=${guard.currentTask ?: "-"}\n")
            guard.lastBlockedReason?.let { append("- ip-guard blokir terakhir: $it\n") }
            append("- rotasi pesawat: enabled=${rot.enabled}, metode=${rot.methodLabel}, " +
                "fase=${rot.phase.name}, rotating=${rot.rotating}\n")
            rot.ipNow?.let { append("- IP terdeteksi rotator: $it\n") }
            rot.lastError?.let { append("- error rotator terakhir: $it") }
        }.trim()
    }

    /** Format daftar alamat (maks 10, sisanya "…+N"). */
    private fun addressList(list: List<Wallet>): String {
        if (list.isEmpty()) return "-"
        val sb = StringBuilder()
        for (w in list.take(10)) sb.append("\n- ${w.address}")
        if (list.size > 10) sb.append("\n- …+${list.size - 10} lainnya")
        return sb.toString()
    }

    // ================= Helper arg parse longgar =================

    /** Wrapper JsonObject longgar: angka/boolean/string dibaca toleran. */
    internal class Args(private val obj: JsonObject?) {
        fun str(vararg keys: String): String? {
            if (obj == null) return null
            for (k in keys) {
                val el = obj[k] ?: continue
                val p = el as? JsonPrimitive ?: continue // nested object/array diabaikan
                val s = p.content.trim()
                if (s.isNotEmpty() && s != "null") return s
            }
            return null
        }
        fun int(key: String): Int? = str(key)?.toDoubleOrNull()?.toInt()
        fun double(key: String): Double? = str(key)?.toDoubleOrNull()
        fun bool(key: String): Boolean? {
            val s = str(key)?.lowercase() ?: return null
            return when (s) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        }
    }

    private fun parseArgs(argsJson: String): Args = try {
        val trimmed = argsJson.trim()
        Args(
            when {
                trimmed.isEmpty() -> null
                trimmed.startsWith("{") -> json.parseToJsonElement(trimmed).jsonObject
                else -> json.parseToJsonElement("""{"value":${JsonPrimitive(trimmed)}}""").jsonObject
            },
        )
    } catch (e: Exception) {
        LogHub.warn("AI: parse args '$argsJson' gagal (${e.message}) — pakai args kosong")
        Args(null)
    }

    private fun short(a: String): String =
        if (a.length > 14) "${a.take(8)}…${a.takeLast(4)}" else a
}
