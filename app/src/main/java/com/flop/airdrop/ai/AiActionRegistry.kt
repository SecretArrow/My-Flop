package com.flop.airdrop.ai

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AgentRunRecord
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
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
