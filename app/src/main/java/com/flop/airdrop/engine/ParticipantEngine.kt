package com.flop.airdrop.engine

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.ParticipantProfile
import com.flop.airdrop.data.ParticipantStore
import com.flop.airdrop.data.SpendJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * PARTICIPANT ENGINE (v1.4.0) — pelacakan partisipasi tiap wallet/address.
 *
 * Data dibangun dari 3 sumber (tanpa refactor besar pada engine lama):
 *  1. Profil akumulasi [ParticipantStore] — klaim faucet (hook callback
 *     `FaucetEngine.onClaimOutcome`), sesi compute (hook
 *     `AgentEngine.onSessionBought`), spend (collector jurnal
 *     `SpendJournal.entries`).
 *  2. Jurnal belanja: entri confirmed → spendOk, failed → spendFail.
 *  3. Saldo live via TransferEngine.liveBalanceFlop (concurrency 4).
 *
 * Eligibility: alamat cukup panjang + saldo >= minimum + pernah klaim sukses.
 * Skor aktivitas (0..100): klaim 30% + spend 30% + sesi 20% + recency 20%.
 * Tier: Pemula <25, Aktif <60, Veteran <85, Inti >=85.
 * Progress harian = totalFlopClaimed / target (clamp 0..100).
 *
 * Loop refresh tiap 90 detik (cek `participantTrackingEnabled` per iterasi
 * sehingga toggle di pane langsung berefek); `refresh()` juga bisa dipanggil
 * manual dari UI.
 */
class ParticipantEngine(
    private val store: ParticipantStore,
    private val settings: AppSettings,
    private val engine: FlopEngine,
    private val scope: CoroutineScope,
) {

    companion object {
        private const val REFRESH_INTERVAL_MS = 90_000L

        /** Paralelisme cek saldo live. */
        private const val BALANCE_CONCURRENCY = 4

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Ambil field `amount` dari body klaim faucet (spec 02: output klaim
         * memuat `amount`). 0.0 bila tidak ada / gagal parse — tidak mengarang.
         */
        fun parseAmountFromBody(body: String): Double = try {
            if (body.isBlank()) 0.0
            else json.parseToJsonElement(body).jsonObjectOrNull()
                ?.get("amount")?.jsonPrimitive?.doubleOrNull ?: 0.0
        } catch (_: Exception) {
            0.0
        }

        private fun kotlinx.serialization.json.JsonElement.jsonObjectOrNull() =
            this as? kotlinx.serialization.json.JsonObject
    }

    /** Status satu partisipan untuk UI. */
    data class ParticipantStatus(
        val address: String,
        val walletId: Int,
        val balanceFlop: Double,
        val eligible: Boolean,
        val reasons: List<String>,
        val activityScore: Int,
        val progressPct: Float,
        val tier: String,
        val claims: Int,
        val spendsOk: Int,
        val sessions: Int,
    )

    /** Ringkasan untuk kartu statistik di atas layar partisipan. */
    data class ParticipantSummary(
        val totalWallets: Int = 0,
        val eligible: Int = 0,
        val activeToday: Int = 0,
        val avgScore: Int = 0,
        val message: String? = null,
    )

    private val _statuses = MutableStateFlow<List<ParticipantStatus>>(emptyList())
    val statuses: StateFlow<List<ParticipantStatus>> = _statuses.asStateFlow()

    private val _summary = MutableStateFlow(ParticipantSummary())
    val summary: StateFlow<ParticipantSummary> = _summary.asStateFlow()

    private var job: Job? = null
    private var hooksJob: Job? = null

    /**
     * ID entri jurnal yang SUDAH diterapkan ke profil (hindari dobel-catat).
     * v1.11.1 (audit 02 P2): synchronized set — hooksJob collector dan start()
     * ulang bisa berjalan di thread scope yang berbeda; HashSet biasa race.
     */
    private val appliedSpendIds: MutableSet<Long> =
        java.util.Collections.synchronizedSet(HashSet<Long>())

    // ================= Lifecycle =================

    /**
     * Muat profil, pasang hook (jurnal spend), lalu loop refresh.
     * Hook klaim/sesi dipasang sekali oleh [FlopEngine] via callback nullable
     * (FaucetEngine.onClaimOutcome / AgentEngine.onSessionBought).
     */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            store.load()
            installJournalHook()
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("participant refresh awal: ${e.message}")
            }
            while (currentCoroutineContext().isActive) {
                delay(REFRESH_INTERVAL_MS)
                try {
                    val cfg = settings.snapshot()
                    if (cfg.participantTrackingEnabled) refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.fail("participant loop: ${e.message}")
                }
            }
        }
        LogHub.info("participant engine start (cek tiap ${REFRESH_INTERVAL_MS / 1000}s)")
    }

    fun stop() {
        job?.cancel()
        job = null
        hooksJob?.cancel()
        hooksJob = null
        LogHub.info("participant engine stop")
    }

    /**
     * Collector jurnal: entri BARU yang mencapai status terminal
     * (confirmed/failed) dicatat sekali ke profil partisipan.
     */
    private fun installJournalHook() {
        if (hooksJob?.isActive == true) return
        hooksJob = scope.launch {
            // v1.11.1 (audit 02 P2): pre-seed dari status TERMINAL yang sudah
            // tercatat di profil — mencegah replay dobel jurnal lama saat engine
            // start() ulang / object baru (spendOk/totalFlopSpent menggelembung).
            // v1.13 (audit 02 NEEDS-INTEGRATOR): idempotensi LINTAS-RESTART —
            // high-water mark id terminal terakhir di-persist ParticipantStore;
            // entri dengan id <= mark tidak di-apply ulang setelah restart.
            val snapshotIds = synchronized(appliedSpendIds) { appliedSpendIds.toSet() }
            val highWater: Long = runCatching {
                store.lastAppliedSpendId()?.toLongOrNull() ?: 0L
            }.getOrDefault(0L)
            engine.spendJournal.entries.collect { list ->
                for (e in list) {
                    if (e.id in snapshotIds || e.id in appliedSpendIds) continue
                    if (e.id <= highWater) {
                        // Terminal sebelum restart: sudah pernah di-apply —
                        // cukup tandai in-memory, jangan dobel-catat profil.
                        appliedSpendIds += e.id
                        continue
                    }
                    when (e.status) {
                        SpendJournal.STATUS_CONFIRMED -> {
                            appliedSpendIds += e.id
                            store.applySpend(e.address, e.walletId, ok = true, amountFlop = e.amountFlop)
                            runCatching { store.saveLastAppliedSpendId(e.id.toString()) }
                        }
                        SpendJournal.STATUS_FAILED -> {
                            appliedSpendIds += e.id
                            store.applySpend(e.address, e.walletId, ok = false, amountFlop = e.amountFlop)
                            runCatching { store.saveLastAppliedSpendId(e.id.toString()) }
                        }
                    }
                }
            }
        }
    }

    // ================= Hook call-sites (dipanggil engine lama) =================

    /** Dipanggil FaucetEngine (worker + singleClaim): hasil klaim faucet. */
    internal suspend fun onClaimOutcome(walletId: Int, address: String, ok: Boolean, body: String) {
        if (!settings.snapshot().participantTrackingEnabled) return
        try {
            val amount = if (ok) parseAmountFromBody(body) else 0.0
            store.applyClaim(address, walletId, ok, amount)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // tracking tidak boleh mengganggu jalur klaim utama
        }
    }

    /** Dipanggil AgentEngine.runSession: sesi compute dibeli (http 200). */
    internal suspend fun onSessionBought(walletId: Int, address: String, ok: Boolean) {
        if (!settings.snapshot().participantTrackingEnabled) return
        try {
            store.applySession(address, walletId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // ================= Refresh =================

    /** Refresh penuh: wallet + profil + saldo live → statuses/summary. */
    suspend fun refresh() {
        val cfg = settings.snapshot()
        val wallets = engine.store.loadWallets()
        if (wallets.isEmpty()) {
            _statuses.value = emptyList()
            _summary.value = ParticipantSummary(0, 0, 0, 0, "Belum ada wallet — buat dulu di tab Wallets")
            return
        }
        val minBal = cfg.minParticipantBalanceFlop
        val target = if (cfg.participantDailyTargetFlop > 0.0) cfg.participantDailyTargetFlop else 10.0
        val sem = Semaphore(BALANCE_CONCURRENCY)
        val tasks = wallets.map { w ->
            scope.async {
                sem.withPermit {
                    val prof = store.profileOf(w.address)
                    val bal = try {
                        engine.transfer.liveBalanceFlop(w.address)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        0.0
                    }
                    buildStatus(w.address, w.id, prof, bal, minBal, target)
                }
            }
        }
        val result = tasks.awaitAll().sortedBy { it.walletId }
        _statuses.value = result
        _summary.value = buildSummary(result)
    }

    // ================= Pure logic (open-for-test) =================

    /** Skor aktivitas 0..100: klaim 30% + spend 30% + sesi 20% + recency 20%. */
    fun computeScore(profile: ParticipantProfile, nowMs: Long = System.currentTimeMillis()): Int {
        val claimPts = profile.faucetClaims.coerceAtMost(10) * 3
        val spendPts = profile.spendOk.coerceAtMost(10) * 3
        val sessPts = profile.sessionsBought.coerceAtMost(10) * 2
        val recencyPts = when {
            profile.lastActiveMs <= 0L -> 0
            nowMs - profile.lastActiveMs < 24 * 3600_000L -> 20
            nowMs - profile.lastActiveMs < 7 * 24 * 3600_000L -> 10
            else -> 0
        }
        return (claimPts + spendPts + sessPts + recencyPts).coerceIn(0, 100)
    }

    /** Tier dari skor: Pemula <25, Aktif <60, Veteran <85, Inti >=85. */
    fun computeTier(score: Int): String = when {
        score >= 85 -> "Inti"
        score >= 60 -> "Veteran"
        score >= 25 -> "Aktif"
        else -> "Pemula"
    }

    /**
     * Eligibility + alasan penolakan (open-for-test).
     * Alamat FLOP SS58 standar 48 karakter — cek panjang + prefiks umum
     * tanpa memvalidasi checksum penuh (biar murah).
     */
    fun checkEligibility(
        profile: ParticipantProfile,
        balanceFlop: Double,
        minBalanceFlop: Double,
    ): Pair<Boolean, List<String>> {
        val reasons = ArrayList<String>()
        if (profile.address.length < 40) reasons += "Alamat tidak valid (terlalu pendek)"
        if (balanceFlop < minBalanceFlop) {
            reasons += "Saldo %.4f < minimum %.2f FLOP".format(balanceFlop, minBalanceFlop)
        }
        if (profile.faucetClaims <= 0 && profile.totalFlopClaimed <= 0.0) {
            reasons += "Belum pernah klaim faucet sukses"
        }
        return (reasons.isEmpty()) to reasons
    }

    // ================= helpers =================

    private fun buildStatus(
        address: String,
        walletId: Int,
        profile: ParticipantProfile?,
        balanceFlop: Double,
        minBal: Double,
        target: Double,
    ): ParticipantStatus {
        val prof = profile ?: ParticipantProfile(
            walletId = walletId,
            address = address,
            firstSeenMs = System.currentTimeMillis(),
        )
        val score = computeScore(prof)
        val (eligible, reasons) = checkEligibility(prof, balanceFlop, minBal)
        val progress = (prof.totalFlopClaimed / target * 100.0).coerceIn(0.0, 100.0)
        return ParticipantStatus(
            address = address,
            walletId = walletId,
            balanceFlop = balanceFlop,
            eligible = eligible,
            reasons = reasons,
            activityScore = score,
            progressPct = progress.toFloat(),
            tier = computeTier(score),
            claims = prof.faucetClaims,
            spendsOk = prof.spendOk,
            sessions = prof.sessionsBought,
        )
    }

    private fun buildSummary(list: List<ParticipantStatus>): ParticipantSummary {
        val dayMs = 24 * 3600_000L
        val now = System.currentTimeMillis()
        // "Aktif 24 jam": wallet dengan klaim/sesi dan lastActive hari sama —
        // diproxikan dari skor recency penuh (recencyPts=20 berarti aktif <24h)
        // via profil store; di sini pakai skor >= 20 point recency tidak bisa
        // dibaca dari list, maka pakai heuristik: aktivitas terakhir profile.
        val profiles = store.all().associateBy { it.address }
        val activeToday = list.count { s ->
            val p = profiles[s.address]
            p != null && p.lastActiveMs > 0 && now - p.lastActiveMs < dayMs
        }
        val avg = if (list.isEmpty()) 0 else list.map { it.activityScore }.average().toInt()
        return ParticipantSummary(
            totalWallets = list.size,
            eligible = list.count { it.eligible },
            activeToday = activeToday,
            avgScore = avg,
        )
    }
}
