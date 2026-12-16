package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Miner watch engine — pemantau real-time katalog miner flopmesh
 * (padanan miner-watch pada tool Node).
 *
 * Loop internal menyapu /api/miners dan /api/session-offers setiap
 * minerWatchIntervalSec. State tiap miner diturunkan dari sinyal eksplisit
 * katalog (available -> KOSONG, busy -> BUSY, offline -> OFFLINE); bila
 * tidak ada sinyal, fallback: miner dengan >= 1 offer usable dianggap
 * KOSONG, selain itu BUSY. Transisi ke KOSONG dicatat via LogHub.info dan —
 * bila setting minerAutoSpend aktif — memicu [drainFreeMiners]: loop
 * pembelian KONTINU yang memakai SELURUH saldo semua wallet eligible
 * (sesuai AccountMode) untuk membeli sesi di miner KOSONG sampai saldo
 * habis atau tidak ada lagi offer. Rate-limit per-miner 60s + global 30s
 * tetap berlaku (di-tunggu via delay, bukan di-skip) dan guard maksimal
 * 50 sesi per drain.
 *
 * Status dipublikasikan lewat [status] (StateFlow); service/UI membacanya
 * untuk render dan notifikasi (engine ini TIDAK memanggil Notification API).
 * Bila minerWatchEnabled dimatikan, loop tetap hidup tapi idle (cek setting
 * tiap 5s) agar perubahan setting berefek tanpa restart.
 */
class MinerWatchEngine(
    private val app: android.content.Context,
    private val settings: AppSettings,
    private val store: JsonStore,
    private val network: FlopNetwork,
    private val agent: AgentEngine,
    /** v1.9: lease koordinasi network — dipakai fetchMinerCatalog (null=test). */
    private val lease: NetworkLease? = null,
) {
    /** v1.11.1 (audit 02 P0): gate ManualOps — drain TIDAK boleh balapan
     *  dengan task manual buy/refill yang membeli sesi dari wallet yang sama.
     *  Late-inject dari FlopEngine (mirror pola orchestrator.autorun). */
    @Volatile var manualOps: ManualOps? = null

    // v1.9: catalog fetch + agent calls dikoordinasikan lewat lease yang sama
    // dengan engine lain (AgentEngine sudah lease-aware di method-nya).
    enum class MinerState { KOSONG, BUSY, OFFLINE, UNKNOWN }

    data class MinerInfo(
        val id: String,
        val miner: String,
        val state: MinerState,
        val offers: Int,
        val minEscrow: Double?,
        val checkedAt: Long,
        val lastError: String? = null,
    )

    data class WatchStatus(
        val running: Boolean,
        val miners: List<MinerInfo>,
        val freeCount: Int,
        val lastSweepAt: Long,
        val autoSpendCount: Long,
        val autoSpendOkCount: Long,
        val lastAutoSpendAt: Long?,
        val lastAutoSpendInfo: String?,
        val lastDrainInfo: String? = null,
        /**
         * v1.14.3: hasil advisory SpendAdvisor terakhir (BUY/SKIP/WAIT +
         * alasan) — dipublikasikan ke UI Miners (baris "Advisor") & log.
         * Null = advisor belum pernah dijalankan (AI off / belum sweep).
         */
        val lastAdvice: SpendAdvisor.SpendAdvice? = null,
    )

    // ================= Status =================

    private val _status = MutableStateFlow(
        WatchStatus(
            running = false,
            miners = emptyList(),
            freeCount = 0,
            lastSweepAt = 0,
            autoSpendCount = 0,
            autoSpendOkCount = 0,
            lastAutoSpendAt = null,
            lastAutoSpendInfo = null,
            lastDrainInfo = null,
            lastAdvice = null,
        )
    )
    val status: StateFlow<WatchStatus> = _status.asStateFlow()

    @Volatile private var runningFlag = false
    @Volatile private var lastMiners: List<MinerInfo> = emptyList()
    @Volatile private var lastSweepAtMs: Long = 0
    @Volatile private var lastAutoSpendAtMs: Long? = null
    @Volatile private var lastAutoSpendInfoText: String? = null
    @Volatile private var watchJob: Job? = null
    @Volatile private var watchScope: CoroutineScope? = null
    @Volatile private var wasEnabled = true
    @Volatile private var lastGlobalSpendMs: Long = 0
    @Volatile private var lastDrainInfoText: String? = null

    /**
     * v1.14.3: advisory belanja terakhir dari SpendAdvisor — null bila fitur
     * AI belum pernah aktif saat sweep. Dipublikasikan via WatchStatus.lastAdvice.
     */
    @Volatile private var lastAdviceResult: SpendAdvisor.SpendAdvice? = null

    private val autoSpendCount = AtomicLong(0)
    private val autoSpendOkCount = AtomicLong(0)
    private val previousStates = ConcurrentHashMap<String, MinerState>()
    private val lastSpendPerMiner = ConcurrentHashMap<String, Long>()

    /** Mutex sweep: cegah refreshOnce tumpang-tindih (loop vs panggilan UI). */
    private val sweepMutex = Mutex()

    private companion object {
        const val DISABLED_POLL_MS = 5000L
        const val AUTO_SPEND_MINER_LIMIT_MS = 60_000L
        const val AUTO_SPEND_GLOBAL_LIMIT_MS = 30_000L
        const val MAX_SESSIONS_PER_DRAIN = 50
        val AVAIL_WORDS = listOf("avail", "free", "idle", "kosong")
    }

    // ================= Control =================

    /** Mulai loop watch (idempotent). Scope internal SupervisorJob + Dispatchers.IO. */
    fun start() {
        if (watchJob?.isActive == true) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        watchScope = scope
        runningFlag = true
        wasEnabled = true
        watchJob = scope.launch { watchLoop() }
        pushStatus()
        LogHub.info("miner-watch start")
    }

    /** Hentikan loop: cancel job + scope, running=false (idempotent). */
    fun stop() {
        runningFlag = false
        watchJob?.cancel()
        watchJob = null
        watchScope?.cancel()
        watchScope = null
        pushStatus()
        LogHub.info("miner-watch stop")
    }

    private suspend fun watchLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val cfg = settings.snapshot()
                if (!cfg.minerWatchEnabled) {
                    if (wasEnabled) {
                        wasEnabled = false
                        LogHub.info("miner-watch dinonaktifkan — loop idle (cek setting tiap 5s)")
                    }
                    runningFlag = false
                    pushStatus()
                    delay(DISABLED_POLL_MS)
                    continue
                }
                if (!wasEnabled) {
                    wasEnabled = true
                    LogHub.info("miner-watch diaktifkan kembali")
                }
                runningFlag = true
                refreshOnce()
                delay(cfg.minerWatchIntervalSec.coerceAtLeast(1) * 1000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // loop tak boleh mati karena error satu sweep
                LogHub.fail("miner-watch loop error: ${e.message}")
                delay(DISABLED_POLL_MS)
            }
        }
    }

    // ================= Sweep =================

    /**
     * Satu sapuan: katalog + offers, turunkan state per miner, emit status,
     * deteksi transisi ke KOSONG (log + auto-spend bila aktif). Aman dipanggil
     * manual dari UI (bila sweep lain sedang jalan, langsung return).
     */
    suspend fun refreshOnce() {
        if (!sweepMutex.tryLock()) return
        try {
            withContext(Dispatchers.IO) {
                sweepLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("miner-watch refresh error: ${e.message}")
        } finally {
            sweepMutex.unlock()
        }
    }

    private suspend fun sweepLocked() {
        val cfg = settings.snapshot()
        val now = System.currentTimeMillis()

        // 1) Katalog (parse defensif: null = gagal/tidak terbaca) + offers usable
        val catRes = lease.withNetworkOrDirect("miner-catalog") {
            network.fetchMinerCatalog(null)
        }
        val catalog = if (catRes.code == 200) parseCatalog(catRes.body) else null
        val usable = try {
            agent.fetchOffers(null).filter { agent.offerUsable(it, cfg) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.net("miner-watch offers error: ${e.message}")
            emptyList()
        }
        val offersByMiner: Map<String, List<AgentEngine.Offer>> = usable.groupBy { it.miner }

        val miners = ArrayList<MinerInfo>()
        when {
            catalog != null -> {
                if (catalog.isEmpty() && offersByMiner.isNotEmpty()) {
                    LogHub.net("katalog kosong/tidak terbaca — turunkan miner dari offers")
                }
                val catByMiner = LinkedHashMap<String, MutableList<CatalogEntry>>()
                for (e in catalog) catByMiner.getOrPut(e.miner) { ArrayList() }.add(e)
                for ((miner, group) in catByMiner) {
                    val os = offersByMiner[miner].orEmpty()
                    val avail = group.firstNotNullOfOrNull { it.available }
                    val busy = group.firstNotNullOfOrNull { it.busy }
                    val offline = group.firstNotNullOfOrNull { it.offline }
                    val state = when {
                        avail == true -> MinerState.KOSONG
                        busy == true -> MinerState.BUSY
                        avail == false -> MinerState.BUSY
                        busy == false -> MinerState.KOSONG
                        offline == true -> MinerState.OFFLINE
                        os.isNotEmpty() -> MinerState.KOSONG
                        else -> MinerState.BUSY
                    }
                    miners.add(
                        MinerInfo(
                            group.first().id, miner, state, os.size,
                            os.minOfOrNull { it.minEscrow }, now,
                        )
                    )
                }
                // miner hanya muncul di offers (tidak ada di katalog) -> KOSONG
                for ((miner, os) in offersByMiner) {
                    if (catByMiner.containsKey(miner)) continue
                    miners.add(MinerInfo(miner, miner, MinerState.KOSONG, os.size, os.minOfOrNull { it.minEscrow }, now))
                }
            }
            offersByMiner.isNotEmpty() -> {
                // katalog gagal tapi offers ada: turunkan semua dari offers
                LogHub.net("katalog miner http ${catRes.code} — turunkan miner dari offers")
                for ((miner, os) in offersByMiner) {
                    miners.add(MinerInfo(miner, miner, MinerState.KOSONG, os.size, os.minOfOrNull { it.minEscrow }, now))
                }
            }
            else -> {
                // keduanya gagal: satu entri OFFLINE dengan lastError
                val err = buildString {
                    append("katalog http ${catRes.code}")
                    if (!catRes.error.isNullOrEmpty()) append(" ").append(catRes.error.take(80))
                    append("; offers tidak tersedia")
                }
                miners.add(MinerInfo("katalog", "katalog", MinerState.OFFLINE, 0, null, now, err))
            }
        }

        // 2) Emit status
        lastMiners = miners
        lastSweepAtMs = now
        pushStatus()

        // 3) Log transisi -> KOSONG (tetap dicatat), lalu bila auto-spend
        //    aktif dan ada miner KOSONG -> drain kontinu (loop pembelian
        //    penuh memakai seluruh saldo wallet eligible).
        for (m in miners) {
            val prev = previousStates[m.miner]
            if (m.state == MinerState.KOSONG && prev != MinerState.KOSONG) {
                val esc = m.minEscrow?.let { "%.2f".format(it) } ?: "-"
                LogHub.info("miner ${m.miner} KOSONG (${m.offers} offer, escrow $esc)")
            }
            previousStates[m.miner] = m.state
        }
        if (cfg.minerAutoSpend && miners.any { it.state == MinerState.KOSONG }) {
            drainFreeMiners(cfg, offersByMiner)
        }
        pushStatus() // counter auto-spend / drain info mungkin berubah
    }

    // ================= Auto-spend (drain kontinu) =================

    /**
     * Loop pembelian KONTINU untuk miner KOSONG (pemicu: transisi sweep):
     * beli terus-menerus memakai SELURUH saldo semua wallet eligible —
     * sesuai AccountMode (manual: hanya wallet terpilih; automatic: semua
     * wallet) — sampai saldo habis, offer habis, setting dimatikan, atau
     * guard 50 sesi tercapai (anti infinite loop bila saldo RPC stale).
     *
     * Tiap iterasi while = satu "ronde": scan SEMUA wallet eligible (tanpa
     * break di wallet pertama), tiap wallet membeli offer termurah dari
     * miner kosong (dibagi round-robin antar miner kosong agar semua
     * miner mendapat sesi). Saldo live diambil ULANG sebelum tiap sesi;
     * offers diambil ULANG di akhir tiap ronde — bila tidak ada lagi offer
     * usable / wallet ber saldo cukup, loop berhenti. Rate-limit per-miner
     * 60s + global 30s TIDAK di-skip diam-diam: sisa waktu ditunggu via
     * [delay] supaya pembelian lanjutan tetap berjalan. Seluruh drain
     * dibungkus try/catch (CancellationException diteruskan) agar loop
     * watch tidak mati; dipanggil dari [sweepLocked] sehingga aman dari
     * reentry sweepMutex.
     */
    private suspend fun drainFreeMiners(
        cfg: AppSettings.Snapshot,
        offersByMiner: Map<String, List<AgentEngine.Offer>>,
    ) {
        try {
            if (cfg.agentMinFlop > cfg.agentOfferMaxEscrow) {
                LogHub.warn(
                    "belanja beruntun: agentMinFlop %.2f > batas penawaran %.2f — konfigurasi tidak valid, batal"
                        .format(cfg.agentMinFlop, cfg.agentOfferMaxEscrow)
                )
                return
            }

            // v1.14.3: AI BELANJA ADVISOR — saat fitur AI aktif, keputusan
            // belanja drain diputuskan SpendAdvisor dulu ("selalu untung"):
            // BUY → drain lanjut BELANJA OFFER TERPILIH advisor (bukan
            // semua offer murah sekaligus); SKIP/WAIT → drain tidak belanja
            // sama sekali, alasan dicatat ke LogHub + WatchStatus.lastAdvice.
            // Auto-spend TANPA AI tidak berubah: gate ini hanya jalan bila
            // cfg.aiEnabled true (perilaku lama persis sebelum baris ini).
            if (cfg.aiEnabled) {
                val adv = runAdvisorSnapshot(cfg, offersByMiner.values.flatten())
                lastAdviceResult = adv
                pushStatus()
                when (adv.decide) {
                    "BUY" -> {
                        LogHub.info(
                            "advisor BUY: skor ${adv.skor}/100 risk=${adv.riskLevel} — ${adv.alasan}"
                        )
                        // Belanja TERBATAS pada offer terpilih advisor (satu
                        // sesi per ronde-1), lalu drain berhenti menganalisis
                        // ulang di sweep berikutnya; jalur belanja runSession
                        // yang lama dipakai apa adanya (reuse penuh).
                        buyAdvisedOfferOnce(cfg, offersByMiner)
                        pushStatus()
                        return
                    }
                    "WAIT" -> LogHub.warn("advisor WAIT: ${adv.alasan}")
                    else -> LogHub.warn("advisor SKIP: ${adv.alasan}")
                }
                // SKIP/WAIT: tidak ada pembelian ronde ini; counter drain
                // 0 — sweep berikutnya akan menilai ulang dengan data segar.
                lastDrainInfoText = "advisor ${adv.decide}: ${adv.alasan}"
                pushStatus()
                return
            }
            var round = 0
            var sessions = 0
            var okSessions = 0
            var currentOffers = offersByMiner
            // Miner kosong awal: state dari sweep terakhir. Ronde berikutnya
            // diturunkan ulang dari offers segar (fallback katalog: miner
            // dengan >= 1 offer usable dianggap KOSONG).
            var freeMiners = lastMiners.filter { it.state == MinerState.KOSONG }.map { it.miner }

            drain@ while (true) {
                // v1.11.1 (audit 02 P0): operasi manual (buy/refill/spend/recovery)
                // sedang berjalan → tunda ronde ini. Tanpa gate ini dua sesi bisa
                // bersaing untuk saldo wallet yang sama (buyTask manual vs drain).
                val busyKind = manualOps?.state?.value?.busyKind
                if (busyKind != null) {
                    LogHub.info("belanja beruntun: operasi manual berjalan ($busyKind) — tunda ronde")
                    break
                }
                // Setting bisa dimatikan di tengah drain -> hentikan segera.
                if (!settings.snapshot().minerAutoSpend) {
                    LogHub.warn("belanja beruntun berhenti: minerAutoSpend dimatikan saat belanja beruntun")
                    break
                }
                val wallets = try {
                    AccountMode.select(cfg, store)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.warn("belanja beruntun: gagal memuat wallet — ${e.message}")
                    emptyList()
                }
                if (wallets.isEmpty()) {
                    LogHub.warn("belanja beruntun selesai: tidak ada wallet eligible (mode=${cfg.accountMode})")
                    break
                }

                // Offer termurah utk TIAP miner kosong — offerUsable sudah
                // memfilter minEscrow <= agentOfferMaxEscrow (v1.12), filter
                // ganda di sini hanya utk defensif ( offersByMiner bisa berasal
                // dari sweep lama saat setting berubah).
                val targets = freeMiners.mapNotNull { m ->
                    currentOffers[m]
                        ?.filter { agent.offerUsable(it, cfg) && it.minEscrow <= cfg.agentOfferMaxEscrow }
                        ?.minByOrNull { it.minEscrow }
                        ?.let { m to it }
                }
                if (targets.isEmpty()) {
                    LogHub.warn("belanja beruntun selesai: tidak ada offer usable untuk miner kosong")
                    break
                }

                round++
                LogHub.info(
                    "belanja beruntun: ronde $round, ${wallets.size} wallet eligible, ${targets.size} miner kosong"
                )

                var boughtThisRound = 0
                var idx = 0
                for (w in wallets) {
                    if (sessions >= MAX_SESSIONS_PER_DRAIN) break
                    val (_, offer) = targets[idx++ % targets.size]

                    // v1.12: spend = kebutuhan minimal (bukan drain) — cukup utk
                    // offer terpilih; sisa saldo tetap di wallet.
                    var spend = maxOf(cfg.minerAutoSpendFlop, cfg.agentMinFlop)
                    if (offer.minEscrow > spend) {
                        if (offer.minEscrow > cfg.agentOfferMaxEscrow) continue // > batas penawaran: skip offer
                        spend = offer.minEscrow
                    }

                    // Quick-reject saldo live (sebelum menunggu rate-limit).
                    if (liveBalance(w.address) < spend + cfg.minimumSaldoWallet + cfg.agentSpendReserve) continue

                    // Rate-limit per-miner 60s + global 30s: TUNGGU sisa
                    // waktu via delay (bukan skip diam-diam) agar ronde
                    // berikutnya tetap lanjut tanpa tertunda tak berbatas.
                    val minerWait = AUTO_SPEND_MINER_LIMIT_MS -
                        (System.currentTimeMillis() - (lastSpendPerMiner[offer.miner] ?: 0L))
                    if (minerWait > 0) delay(minerWait)
                    val globalWait = AUTO_SPEND_GLOBAL_LIMIT_MS -
                        (System.currentTimeMillis() - lastGlobalSpendMs)
                    if (globalWait > 0) delay(globalWait)

                    // Re-check real-time: saldo live diambil ULANG sebelum
                    // tiap sesi; setting juga bisa berubah selama menunggu.
                    // v1.15: toggle tugas "Belanjakan FLOP" ikut dicek — OFF →
                    // drain berhenti, bukan jalan terus lalu gagal per sesi.
                    if (!settings.snapshot().let { it.minerAutoSpend && it.taskSpendEnabled }) {
                        LogHub.warn("belanja beruntun berhenti: minerAutoSpend/tugas belanja dimatikan saat belanja beruntun")
                        break@drain
                    }
                    val balance = liveBalance(w.address)
                    if (balance < spend + cfg.minimumSaldoWallet + cfg.agentSpendReserve) continue

                    if (runOneSession(offer, w, balance, spend)) okSessions++
                    sessions++
                    boughtThisRound++
                }

                if (sessions >= MAX_SESSIONS_PER_DRAIN) {
                    LogHub.warn("belanja beruntun berhenti: guard maksimal $MAX_SESSIONS_PER_DRAIN sesi tercapai")
                    break
                }
                if (boughtThisRound == 0) {
                    LogHub.warn("belanja beruntun selesai: tidak ada wallet tersisa dengan saldo cukup")
                    break
                }

                // v1.7.1: jeda antar ronde drain memakai agent_repeat_sec
                // (kunci v1.3.0 "interval repetisi sesi agent" yang sebelumnya
                // tidak pernah dibaca engine) — 0 = langsung lanjut (perilaku
                // lama); nilai besar mencegah sesi beruntun terlalu rapat.
                val repeatPauseSec = cfg.agentRepeatSec
                if (repeatPauseSec > 0 && repeatPauseSec < 86_400) {
                    LogHub.info("belanja beruntun: jeda ronde $repeatPauseSec s (agent_repeat_sec)")
                    delay(repeatPauseSec * 1000L)
                }

                // Ambil ULANG offers untuk ronde berikutnya (re-check real-time).
                val fresh = try {
                    agent.fetchOffers(null).filter { agent.offerUsable(it, cfg) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.warn("belanja beruntun: gagal ambil ulang offers — ${e.message}")
                    break
                }
                if (fresh.isEmpty()) {
                    LogHub.warn("belanja beruntun selesai: katalog tidak tersedia (tidak ada offer usable)")
                    break
                }
                currentOffers = fresh.groupBy { it.miner }
                freeMiners = currentOffers.keys.toList()
            }

            val info = "belanja beruntun selesai: $sessions sesi ($okSessions ok) dalam $round ronde"
            lastDrainInfoText = info
            LogHub.ok(info)
            pushStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.fail("belanja beruntun error: ${e.message}")
        }
    }

    // ================= v1.14.3: AI belanja advisor =================

    /**
     * Kumpulkan data nyata (offers usable + saldo live + voucher tersimpan +
     * riwayat voucher dari jurnal spend/agent runs) dan jalankan
     * [SpendAdvisor.advise]. Semua akses dibungkus try/catch — kegagalan
     * baca salah satu sumber tidak boleh mematikan drain; bila data
     * menolak dikumpulkan, kembalikan SKIP konservatif dengan alasan error.
     */
    private suspend fun runAdvisorSnapshot(
        cfg: AppSettings.Snapshot,
        offers: List<AgentEngine.Offer>,
    ): SpendAdvisor.SpendAdvice {
        val usable = offers.filter { agent.offerUsable(it, cfg) }
        val advisorOffers = usable.mapIndexed { i, o ->
            SpendAdvisor.AdvisorOffer(
                index = i,
                offerId = o.id,
                miner = o.miner,
                minEscrow = o.minEscrow,
                maxDurationSec = o.maxDurationSec,
                estimatedRewardFlop = advisorRewardOf(o),
            )
        }
        val wallets = try {
            AccountMode.select(cfg, store)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.warn("advisor: gagal memuat wallet — ${e.message}")
            emptyList()
        }
        val vouchers = try {
            store.loadVouchers()
        } catch (e: Exception) {
            emptyMap()
        }
        val funds = wallets.map { w ->
            SpendAdvisor.WalletFunds(
                address = w.address,
                balanceFlop = liveBalance(w.address),
                voucherFlop = vouchers[w.address]?.voucherFlop ?: 0.0,
            )
        }
        val history = try {
            advisorHistory(cfg)
        } catch (e: Exception) {
            emptyList()
        }
        val activeMiners = collectActiveMiners(cfg)
        return SpendAdvisor.advise(
            SpendAdvisor.AdviceInput(
                offers = advisorOffers,
                funds = funds,
                history = history,
                cfg = cfg,
                activeMiners = activeMiners,
            )
        )
    }

    /**
     * Imbal eksplisit offer bila format live menyediakan field reward/
     * yield/rate (raw JsonObject). Saat ini flopmesh tidak menyertakan
     * field tersebut → null (heuristik ROI historis dipakai advisor).
     * Pembacaan longgar multi-key, defensif (exception diabaikan).
     */
    private fun advisorRewardOf(o: AgentEngine.Offer): Double? {
        // v1.14.3 (fix CI): block body — expression body tidak boleh memuat
        // `return` non-local; loop multi-key ini perlu early-return eksplisit.
        return try {
            val keys = listOf("reward", "rewardFlop", "yield", "yieldRate", "rate", "payout", "pricePerVoucher")
            for (k in keys) {
                val el = o.raw[k] ?: continue
                val p = el as? JsonPrimitive ?: continue
                val v = p.content.trim().toDoubleOrNull() ?: continue
                if (v > 0.0) return v
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Riwayat ROI advisor = entri jurnal spend berstatus confirmed yang
     * membawa voucher delta (heuristik: hasil voucher per FLOP belanja).
     * SpendEntry tidak menyimpan voucherDelta — jadi voucher delta
     * disarikan dari agent runs (voucherDelta/spendFlop) via file jsonl
     * yang dibaca defensif; bila file tidak ada → riwayat kosong
     * (advisor akan konservatif SKIP "data riwayat kurang").
     */
    private fun advisorHistory(@Suppress("UNUSED_PARAMETER") cfg: AppSettings.Snapshot): List<SpendAdvisor.HistoryEntry> {
        val f = try {
            store.agentRunsFile
        } catch (e: Exception) {
            return emptyList()
        }
        if (!f.exists()) return emptyList()
        return try {
            f.readLines().mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                try {
                    val o = Json.parseToJsonElement(line) as? JsonObject ?: return@mapNotNull null
                    val kind = (o["kind"] as? JsonPrimitive)?.content
                    val status = (o["status"] as? JsonPrimitive)?.content
                    if (kind != "session") return@mapNotNull null
                    if (status != "verified" && status != "ok") return@mapNotNull null
                    val spend = (o["spendFlop"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                    val delta = (o["voucherDelta"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                    if (spend == null || delta == null || spend <= 0.0 || delta <= 0.0) return@mapNotNull null
                    SpendAdvisor.HistoryEntry(spendFlop = spend, voucherDelta = delta)
                } catch (e: Exception) {
                    null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Miner yang sedang punya sesi aktif = miner yang masih muncul di
     * katalog dengan state BUSY (heuristik; katalog live tidak membedakan
     * sesi milik wallet user vs orang lain — dipakai sebagai sinyal
     * duplikat yang paling dekat dengan data yang tersedia).
     */
    private fun collectActiveMiners(@Suppress("UNUSED_PARAMETER") cfg: AppSettings.Snapshot): Set<String> =
        lastMiners.filter { it.state == MinerState.BUSY }.map { it.miner }.toSet()

    /**
     * Belanjakan SATU offer terpilih advisor: wallet eligible pertama
     * dengan saldo cukup (mengikuti pola AiActionRegistry.buyMinerSlot),
     * spend = kebutuhan minimal via computeSpend, sesi via runSession
     * lama (semua rate-limit + counter auto-spend tetap dicatat oleh
     * [runOneSession]). Keputusan dicatat ke log (alasan advisor).
     */
    private suspend fun buyAdvisedOfferOnce(
        cfg: AppSettings.Snapshot,
        offersByMiner: Map<String, List<AgentEngine.Offer>>,
    ) {
        val adv = lastAdviceResult ?: return
        val offerId = adv.offerId ?: return
        val usable = offersByMiner.values.flatten().filter { agent.offerUsable(it, cfg) }
        val offer = usable.find { it.id == offerId } ?: run {
            // offer advisor sudah hilang (race) → fallback offer termurah usable
            usable.minByOrNull { it.minEscrow } ?: run {
                LogHub.warn("advisor BUY: offer $offerId sudah tidak usable — batal belanja")
                return
            }
        }
        val wallets = try {
            AccountMode.select(cfg, store)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogHub.warn("advisor BUY: gagal memuat wallet — ${e.message}")
            return
        }
        for (w in wallets) {
            val balance = liveBalance(w.address)
            val spend = agent.computeSpend(balance, offer.minEscrow, cfg) ?: continue
            LogHub.info(
                "advisor BUY dieksekusi: sesi #${w.id} miner=${offer.miner} spend=%.2f FLOP (%s)"
                    .format(spend, adv.alasan.take(120))
            )
            runOneSession(offer, w, balance, spend)
            return
        }
        LogHub.warn("advisor BUY: tidak ada wallet dengan saldo cukup — sesi tidak dibeli")
    }

    /**
     * v1.14.3: API publik — jalankan advisor sekali atas data live dan
     * publikasikan hasilnya ke [status] (dipakai tombol "Minta Saran" di
     * MinersScreen; tidak membeli apa pun). Return advice yang sama.
     */
    suspend fun adviseOnce(): SpendAdvisor.SpendAdvice {
        val cfg = settings.snapshot()
        val usable = try {
            agent.fetchOffers(null).filter { agent.offerUsable(it, cfg) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val adv = runAdvisorSnapshot(cfg, usable)
        lastAdviceResult = adv
        LogHub.info("advisor manual: ${adv.decide} — ${adv.alasan}")
        pushStatus()
        return adv
    }

    /** Saldo live wallet via RPC; 0.0 bila gagal (drain tidak boleh crash). */
    private suspend fun liveBalance(address: String): Double =
        try {
            agent.liveBalanceFlop(address)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            0.0
        }

    /**
     * Satu sesi spend otomatis ke miner kosong untuk wallet [w]: rate-limit
     * per-miner + global dicatat saat attempt (berlaku juga bila sesi gagal),
     * counter autoSpendCount/autoSpendOkCount dan lastAutoSpendInfo diperbarui.
     * Return true bila sesi sukses.
     */
    private suspend fun runOneSession(
        offer: AgentEngine.Offer,
        w: Wallet,
        balance: Double,
        spend: Double,
    ): Boolean {
        // v1.15: gate toggle tugas "Belanjakan FLOP" — auto-spend miner-watch
        // ikut berhenti saat toggle OFF (runSession juga digate di AgentEngine;
        // cek di sini supaya loop drain berhenti dengan pesan jelas).
        if (!settings.snapshot().taskSpendEnabled) {
            LogHub.warn("auto-spend diblokir: tugas \"Belanjakan FLOP\" OFF (toggle di Worker/Dashboard)")
            return false
        }
        val now = System.currentTimeMillis()
        lastSpendPerMiner[offer.miner] = now
        lastGlobalSpendMs = now

        val item = AgentEngine.PlanItem(w, balance, spend, offer, "planned")
        LogHub.info("auto-spend: sesi #${w.id} miner=${offer.miner} spend=%.2f FLOP".format(spend))
        val res = try {
            agent.runSession(item, "auto-spend miner kosong")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        autoSpendCount.incrementAndGet()
        return if (res != null && res.ok) {
            autoSpendOkCount.incrementAndGet()
            // Y = delta voucher hasil sesi (fallback ke spend bila delta null)
            val delta = res.voucherDelta ?: spend
            lastAutoSpendAtMs = System.currentTimeMillis()
            lastAutoSpendInfoText = "miner ${offer.miner} +%.4f FLOP (wallet #${w.id})".format(delta)
            LogHub.ok("auto-spend ok: $lastAutoSpendInfoText")
            true
        } else {
            val why = res?.let { "status=${it.status}${it.error?.let { e -> " $e" } ?: ""}" }
                ?: "exception saat sesi"
            LogHub.fail("auto-spend gagal: miner ${offer.miner} wallet #${w.id} — $why")
            false
        }
    }

    // ================= Parse katalog =================

    /** Satu baris katalog /api/miners (semua field dibaca longgar). */
    private data class CatalogEntry(
        val id: String,
        val miner: String,
        val available: Boolean?,
        val busy: Boolean?,
        val offline: Boolean?,
        val routable: Boolean?,   // dibaca untuk kelengkapan; filter routable sudah di offers
        val capacityFits: Boolean?,
    )

    /**
     * Parse defensif body katalog: root harus array JSON, tiap elemen object.
     * Return null bila body kosong/bukan array (dianggap katalog gagal);
     * elemen aneh diabaikan, tidak pernah crash.
     */
    private fun parseCatalog(body: String): List<CatalogEntry>? {
        if (body.isBlank()) return null
        return try {
            val root = Json.parseToJsonElement(body)
            val arr = root as? JsonArray ?: return null
            val out = ArrayList<CatalogEntry>(arr.size)
            for (el in arr) {
                try {
                    val o = el as? JsonObject ?: continue
                    val id = o.strOf("id", "offerId", "miner", "minerAddress", "address") ?: continue
                    val miner = o.strOf("miner", "minerAddress", "address") ?: id
                    val statusText = o.strOf("status", "state")?.lowercase()
                    out.add(
                        CatalogEntry(
                            id = id,
                            miner = miner,
                            available = o.boolOf("available", "isAvailable", "free")
                                ?: statusText?.let { if (AVAIL_WORDS.any { w -> it.contains(w) }) true else null },
                            busy = o.boolOf("busy", "isBusy")
                                ?: statusText?.let { if (it.contains("busy") || it.contains("occupied")) true else null },
                            offline = o.boolOf("offline", "isOffline")
                                ?: statusText?.let { if (it.contains("offline") || it.contains("down")) true else null },
                            routable = o.boolOf("routable", "isRoutable"),
                            capacityFits = o.boolOf("capacityFits", "capacity_fits"),
                        )
                    )
                } catch (e: Exception) { /* elemen aneh diabaikan */ }
            }
            out
        } catch (e: Exception) {
            LogHub.net("parse miners: ${e.message}")
            null
        }
    }

    /** Baca string longgar dari salah satu key (JsonPrimitive pertama yang terisi). */
    private fun JsonObject.strOf(vararg keys: String): String? {
        for (k in keys) {
            val el = this[k] ?: continue
            val p = el as? JsonPrimitive ?: continue
            val s = p.content.trim()
            if (s.isNotEmpty() && s != "null") return s
        }
        return null
    }

    /** Baca boolean longgar: true/false, atau angka non-nol dianggap true. */
    private fun JsonObject.boolOf(vararg keys: String): Boolean? {
        for (k in keys) {
            val el = this[k] ?: continue
            val p = el as? JsonPrimitive ?: continue
            val s = p.content.trim()
            if (s.equals("true", ignoreCase = true)) return true
            if (s.equals("false", ignoreCase = true)) return false
            s.toDoubleOrNull()?.let { return it != 0.0 }
        }
        return null
    }

    // ================= Emit =================

    /** Bangun ulang WatchStatus dari state internal (thread-safe via StateFlow). */
    private fun pushStatus() {
        _status.value = WatchStatus(
            running = runningFlag,
            miners = lastMiners,
            freeCount = lastMiners.count { it.state == MinerState.KOSONG },
            lastSweepAt = lastSweepAtMs,
            autoSpendCount = autoSpendCount.get(),
            autoSpendOkCount = autoSpendOkCount.get(),
            lastAutoSpendAt = lastAutoSpendAtMs,
            lastAutoSpendInfo = lastAutoSpendInfoText,
            lastDrainInfo = lastDrainInfoText,
            lastAdvice = lastAdviceResult,
        )
    }
}
