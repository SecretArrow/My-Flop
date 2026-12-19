package com.flop.airdrop.engine

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyActivity.SPEND as ProxyActivitySPEND
import com.flop.airdrop.network.ProxySpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID

/**
 * Agent session engine — port buildAgentPlan/runOneAgentWallet (spec 04).
 *
 * Alur per wallet:
 * 1. Pre-cek saldo live (state_getStorage).
 * 2. Ambil signed offers dari flopmesh /api/session-offers; filter routable,
 *    capacity_fits, belum expired, minEscrow <= batas penawaran, maxDuration cukup.
 * 3. Spend: kebutuhan minimal = max(minFlop, minEscrow) — bukan drain maksimal
 *    (v1.12; dulu min(cap, saldo-reserve) menguras saldo per wallet).
 * 4. Refill opsional (klaim faucet) bila saldo kurang.
 * 5. Jalankan sesi inference (chat completion via compute channel) — pada port
 *    native, gateway testnet tidak tersedia; sesi memakai endpoint inference
 *    flopmesh (jika ada) atau dicatat sebagai "devnet unavailable" bila 404.
 * 6. Verifikasi voucher: polling delta summary.agentVouchers.
 */
class AgentEngine(
    private val app: android.content.Context,
    private val settings: AppSettings,
    private val store: JsonStore,
    private val walletManager: WalletManager,
    private val network: FlopNetwork,
    private val faucetEngine: FaucetEngine,
    /** v1.9: lease koordinasi network (null = test lama tanpa lease). */
    private val lease: NetworkLease? = null,
    /** v1.10: koordinator proxy (null = test lama; jalur SPEND direct). */
    val coordinator: com.flop.airdrop.network.ProxyCoordinator? = null,
    private val walletIndexOf: (com.flop.airdrop.data.Wallet) -> Int = { it.id - 1 },
) {
    /**
     * Hook sesi compute (v1.4 participant tracking): dipanggil saat sesi
     * dibeli (http 200) — null default, diisi FlopEngine saat wiring.
     * Call-site memakai notifySessionBought (guard) supaya tracking tidak
     * pernah mengganggu jalur sesi utama.
     */
    @Volatile var onSessionBought: (suspend (walletId: Int, address: String, ok: Boolean) -> Unit)? = null

    private suspend fun notifySessionBought(walletId: Int, address: String, ok: Boolean) {
        val cb = onSessionBought ?: return
        try {
            cb(walletId, address, ok)
        } catch (_: Exception) {
        }
    }

    data class Offer(
        val id: String,
        val miner: String,
        val minEscrow: Double,
        val maxDurationSec: Int,
        val routable: Boolean,
        val capacityFits: Boolean,
        val expiresAt: String?,
        val raw: JsonObject,
    )

    data class PlanItem(
        val wallet: Wallet,
        var balanceFlop: Double,
        var spendFlop: Double,
        val offer: Offer?,
        val status: String, // planned | low_balance | no_offer | refill_queued
    )

    data class SessionResult(
        val ok: Boolean,
        val status: String,
        val voucherDelta: Double?,
        val error: String?,
    )

    private val json = Json { ignoreUnknownKeys = true }

    // ================= Offers =================

    suspend fun fetchOffers(proxy: ProxySpec? = null): List<Offer> =
        lease.withNetworkOrDirect("offers") {
            val res = network.fetchSessionOffers(proxy)
            if (res.code != 200) {
                LogHub.net("session-offers http ${res.code}")
                return@withNetworkOrDirect emptyList()
            }
            parseOffers(res.body)
        }

    /**
     * Parse body offers (murni, tanpa network) — dipisah agar testabel.
     * v1.12.1: internal (bukan private) supaya regresi test JVM dapat
     * menguji parsing wei-string langsung (audit 03 P0) — tidak dipakai luar
     * modul app selain test.
     */
    internal fun parseOffers(body: String): List<Offer> = try {
        // Format live flopmesh: {"data":[{"offer":{...}}]} — objek nyata
        // nested di bawah key "offer"; elemen langsung juga didukung.
        val root = json.parseToJsonElement(body).jsonObject
        val arr = (root["data"] as? kotlinx.serialization.json.JsonArray)
            ?: (root as? kotlinx.serialization.json.JsonArray)
            ?: kotlinx.serialization.json.JsonArray(emptyList())
        arr.mapNotNull { el ->
            val o = (el as? JsonObject)?.get("offer") as? JsonObject
                ?: el as? JsonObject ?: return@mapNotNull null
            val minEscrowRaw = o["minEscrow"]?.jsonPrimitive?.content
                ?: o["minEscrowFlop"]?.jsonPrimitive?.content ?: return@mapNotNull null
            // v1.12.1 (audit 03 P0): minEscrow live berupa STRING WEI
            // ("890000000000000000") — toDoubleOrNull() BERHASIL mem-parse-nya
            // sebagai 8.9e17 sehingga cabang BigDecimal wei→FLOP di bawahnya
            // DEAD CODE dan semua offer ditolak offerUsable (minEscrow > batas)
            // → pipeline spend/refill mati. Fix: parse BigDecimal dulu; nilai
            // >= 1e12 pasti wei (18 desimal), bukan FLOP harfiah → /1e18.
            // "890000000000000000" → 0.89 FLOP; "1.80" (minEscrowFlop live
            // /api/miners) → 1.80 FLOP apa adanya.
            val minEscrow = runCatching {
                val bd = minEscrowRaw.toBigDecimal()
                val v = if (bd >= java.math.BigDecimal(1_000_000_000_000L))
                    bd.divide(java.math.BigDecimal.TEN.pow(18)) else bd
                v.toDouble()
            }.getOrNull() ?: return@mapNotNull null
            Offer(
                id = o["id"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(),
                miner = o["miner"]?.jsonPrimitive?.content
                    ?: o["minerAddress"]?.jsonPrimitive?.content ?: "?",
                minEscrow = minEscrow,
                maxDurationSec = o["maxDuration"]?.jsonPrimitive?.content?.toDoubleOrNull()?.toInt()
                    ?: o["maxDurationSec"]?.jsonPrimitive?.content?.toIntOrNull() ?: 900,
                routable = o["routable"]?.toString()?.toBoolean() ?: true,
                capacityFits = o["capacityHint"]?.toString()?.let { it.toIntOrNull()?.let { n -> n > 0 } }
                    ?: o["capacityFits"]?.toString()?.toBoolean() ?: true,
                expiresAt = o["expiresAt"]?.jsonPrimitive?.content ?: o["expiry"]?.jsonPrimitive?.content,
                raw = o,
            )
        }.filter { it.routable && it.capacityFits }
    } catch (e: Exception) {
        LogHub.net("parse offers: ${e.message}")
        emptyList()
    }

    fun offerUsable(o: Offer, cfg: AppSettings.Snapshot): Boolean {
        // v1.12: batas ini utk PENAWARAN (dulu agentMaxFlopCap 9.9 dipakai
        // ganda: filter penawaran + target drain per wallet). Hanya penawaran
        // murah yang masuk daftar — penawaran mahal tak pernah dibeli.
        if (o.minEscrow > cfg.agentOfferMaxEscrow) return false
        if (o.maxDurationSec < 60) return false
        if (o.expiresAt != null) {
            try {
                if (Instant.parse(o.expiresAt).toEpochMilli() < System.currentTimeMillis()) return false
            } catch (e: Exception) { /* format bebas: anggap valid */ }
        }
        return true
    }

    // ================= Plan =================

    suspend fun buildPlan(limit: Int? = null): List<PlanItem> {
        val cfg = settings.snapshot()
        val wallets = AccountMode.select(cfg, store)
        val offers = fetchOffers().filter { offerUsable(it, cfg) }.sortedBy { it.minEscrow }
        if (offers.isEmpty()) LogHub.warn("tidak ada signed offer usable — sesi butuh offer aktif")

        val items = ArrayList<PlanItem>()
        val wList = if (limit != null) wallets.take(limit) else wallets
        for (w in wList) {
            // v1.10: saldo live via proxy SPEND wallet ini (bukan direct).
            val balance = liveBalanceFlop(w.address, spendProxyFor(w))
            val best = offers.firstOrNull { it.minEscrow <= balance - cfg.minimumSaldoWallet - cfg.agentSpendReserve }
            val spend = computeSpend(balance, best?.minEscrow, cfg)
            val status = when {
                best == null && balance < cfg.agentMinFlop -> "low_balance"
                best == null -> "no_offer"
                spend != null -> "planned"
                else -> "low_balance"
            }
            items.add(PlanItem(w, balance, spend ?: 0.0, best, status))
        }
        return items
    }

    /**
     * v1.10: helper resolve proxy SPEND utk wallet — null-safe (coordinator
     * null di test lama). TIDAK melempar: bila unavailable, kembalikan null
     * saja di helper ini (pemanggil preview/balance boleh direct); jalur
     * transaksi nyata (runSession/spend) memakai specOrNull yang melempar.
     */
    private suspend fun spendProxyFor(w: com.flop.airdrop.data.Wallet): com.flop.airdrop.network.ProxySpec? =
        try {
            if (coordinator == null) null
            else coordinator.specOrNull(ProxyActivitySPEND, walletIndexOf(w))
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            null // preview/balance path: lanjut direct (transaksi nyata yang melempar)
        }

    suspend fun liveBalanceFlop(
        address: String,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Double =
        lease.withNetworkOrDirect("balance:$address") {
            val res = network.freeBalance(address, proxy)
            if (res.result != null) {
                val raw = network.decodeFreeBalance(res.result)
                if (raw == null) {
                    // v1.17.2: decode-gagal TIDAK lagi ditelan jadi 0.0 senyap —
                    // log jelas supaya "saldo 0" bisa didiagnosis, bukan misteri.
                    com.flop.airdrop.engine.LogHub.net(
                        "saldo $address gagal decode AccountInfo (cek tidak valid)")
                    0.0
                } else network.formatUnits(raw).toDoubleOrNull() ?: 0.0
            } else {
                // v1.17.2: result null (RPC gagal / akun belum ada) — catat supaya
                // "saldo 0" yang menyesatkan kelihatan alasannya di log.
                com.flop.airdrop.engine.LogHub.net(
                    "saldo $address gagal dicek RPC${res.error?.let { ": $it" } ?: " (result null)"}")
                0.0
            }
        }

    /**
     * v1.12: spend = KEBUTUHAN MINIMAL, bukan drain maksimal.
     * Dulu: min(cap 9.9, saldo-reserve) → wallet menguras saldo sebanyak
     * mungkin tiap sesi. Kini: max(agentMinFlop, minEscrow) — secukupnya utk
     * offer terpilih; sisanya tetap di wallet utk belanja/voucher lain.
     * Return null bila saldo tak cukup utk kebutuhan minimal + reserve.
     *
     * v1.19 (optimasi voucher): voucher = min(FLOP paid, G_n × 2e-8) —
     * escrow BESAR tidak menambah voucher (G_n-lah pembatasnya). Kebutuhan
     * minimal kini dijepit dari atas oleh [AppSettings.Snapshot.agentEscrowTarget]
     * (default 0.45 — ambang sesi standar flopmesh & ≥ refill 0.425) dan
     * dari bawah oleh minEscrow offer: spend = min(escrowTarget, max(minFlop, minEscrow)).
     * Wallet tetap bisa ikut offer mahal (spend = minEscrow) bila target lebih
     * rendah — besaran mengikuti offer, drain tidak.
     */
    fun computeSpend(balanceFlop: Double, minEscrow: Double?, cfg: AppSettings.Snapshot): Double? {
        val need = maxOf(cfg.agentMinFlop, minEscrow ?: 0.0)
        val target = need.coerceAtMost(maxOf(cfg.agentEscrowTarget, minEscrow ?: 0.0))
        return if (balanceFlop - cfg.minimumSaldoWallet - cfg.agentSpendReserve >= target) target else null
    }

    // ================= Sesi direct 4-turn (v1.20) =================

    /**
     * Sesi belanja mode "fourturn" (preset offer-4turn-parallel PROVEN):
     * gate kandidat mailbox → wallet sign → FourTurnEngine.runSession.
     *
     * Perbedaan vs gateway lama:
     *  - TIDAK perlu PlanItem.offer (kandidat dicari sendiri dari mailbox live).
     *  - Escrow = cfg.agentDirectEscrow (0.5) + fee tx; budget shot wallet =
     *    floor((saldo − reserve − minimumSaldo) / 3.2) — 1 sesi per panggilan;
     *    orchestrator/autorun memanggil berulang utk multi-shot.
     *  - Prompt = FortyKPromptForge (40.367 token) mode "preset40k".
     *  - Verifikasi voucher TIDAK via delta flopmesh (sesi direct tidak lewat
     *    gateway) melainkan hasil settle flopscan dari engine (aggregateGn,
     *    minerPaid, voucher).
     */
    private suspend fun runFourTurnSession(
        item: PlanItem,
        cfg: AppSettings.Snapshot,
        shouldStop: (() -> Boolean)? = null,
    ): SessionResult {
        val w = item.wallet
        val runId = UUID.randomUUID().toString().take(8)

        // proxy SPEND wallet ini (egress konsisten utk sesi penuh)
        val spendProxy: com.flop.airdrop.network.ProxySpec? = try {
            coordinator?.specOrNull(ProxyActivitySPEND, walletIndexOf(w))
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            return SessionResult(false, "proxy_unavailable", null, e.message)
        }

        // budget: 1 sesi = escrow 0.5 + fee ~2.6 ≈ 3.1-3.2 FLOP (§6 dokumen)
        val sessionCost = 3.2
        val balance = liveBalanceFlop(w.address, spendProxy)
        if (balance - cfg.minimumSaldoWallet - cfg.agentSpendReserve < sessionCost) {
            return SessionResult(false, "low_balance", null,
                "saldo %.2f FLOP kurang utk sesi 4-turn (butuh ~%.1f + reserve)".format(balance, sessionCost))
        }

        // wallet pair provider di-inject dari luar (menghindari import secret di sini)
        val pairProvider = fourTurnPairProvider
            ?: return SessionResult(false, "internal", null, "pair provider 4-turn tidak ter-wiring")

        LogHub.info("sesi4t #$${w.id} ${faucetEngine.short(w.address)} saldo=%.2f mode=4turn×${cfg.agentTurns} runId=$runId".format(balance))

        val engine = FourTurnEngine(
            network = network,
            walletSign = { m -> pairProvider(w).sign(m) },
            walletPub = pairProvider(w).publicKey,
            walletAddress = w.address,
        )

        // gate kandidat: mailbox qwen3-14b, escrow plafon = direct escrow, durasi min
        val escrowWei = java.math.BigDecimal(cfg.agentDirectEscrow)
            .multiply(java.math.BigDecimal.TEN.pow(18)).toBigInteger()
        val candidates = try {
            engine.buildCandidates(
                modelHash = FourTurnEngine.MODEL_HASH_QWEN3_14B,
                maxEscrowWei = escrowWei,
                minDurationBlocks = cfg.agentDirectDuration.toLong(),
                turns = cfg.agentTurns,
                proxy = spendProxy,
            )
        } catch (e: Exception) {
            emptyList()
        }
        if (candidates.isEmpty()) {
            LogHub.warn("sesi4t $runId: tidak ada kandidat fit (offer/capacity) — coba lagi nanti")
            return SessionResult(false, "no_offer", null,
                "tidak ada kandidat 4-turn yang fit (mailbox kosong / capacity penuh)")
        }
        val cand = candidates.first()
        LogHub.ok("sesi4t $runId: kandidat ${cand.offer.miner.take(10)}… need=${cand.needBlocks}blok free=${cand.free} rate=${cand.rate}")

        // v1.21: prompt SELALU unik & tidak mirip — UniquenessEngine (hash
        // SHA-256 + minhash Jaccard vs seluruh riwayat, persist lintas
        // restart, regenerasi otomatis bila mirip). Kamus PromptDictionary
        // ≈10^22 kombinasi — praktis tak terulang.
        val prompt = generateUniquePrompt(w, cfg, runId)

        // v1.21: verifikasi tambahan oleh asisten AI bila aktif (async —
        // TIDAK memveto; cek lokal tetap otoritatif supaya sesi tak pernah
        // terblokir gangguan jaringan AI).
        verifyPromptViaAi(prompt, runId)

        val outcome = engine.runSession(
            candidate = cand,
            prompt = prompt,
            escrowWei = escrowWei,
            turns = cfg.agentTurns,
            maxTokens = 256, // resep PROVEN: N = 40.367 + 256 ≤ 40.960 max_model_len
            model = cfg.agentModel.ifEmpty { FourTurnEngine.MODEL_QWEN3_14B },
            proxy = spendProxy,
            shouldStop = { shouldStop?.invoke() == true },
        )

        if (outcome.ok) {
            LogHub.ok(
                "sesi4t $runId SETTLED: ${outcome.channelIdHex?.take(14)}… G_n=${outcome.aggregateGn} " +
                    "voucher=%.4f minerPaid=%.3f turns=${outcome.turnsCompleted} tx=${outcome.settleTx?.take(12) ?: "?"}".format(
                        outcome.voucherFlop ?: 0.0, outcome.minerPaidFlop ?: 0.0)
            )
        } else {
            LogHub.fail("sesi4t $runId gagal: ${outcome.error}")
        }
        notifySessionBought(w.id, w.address, outcome.ok)
        return SessionResult(
            ok = outcome.ok,
            status = if (outcome.ok) "verified" else "fail",
            voucherDelta = outcome.voucherFlop,
            error = outcome.error,
        )
    }

    /**
     * v1.20: provider keypair wallet utk sesi 4-turn (sign extrinsic openChannelWithProfiledOffer).
     * Di-wiring FlopEngine — sama provider dgn TransferEngine (SecretCipher).
     */
    @Volatile var fourTurnPairProvider: (suspend (Wallet) -> com.flop.airdrop.crypto.KeyPairFlop)? = null

    /**
     * v1.21: engine keunikan prompt (hash + minhash Jaccard + persist
     * lintas restart). Di-wiring FlopEngine; null = test lama tanap Android
     * context (fallback: forge langsung tanpa riwayat).
     */
    @Volatile var uniqueness: com.flop.airdrop.ai.UniquenessEngine? = null

    /**
     * v1.21: provider AI untuk VERIFIKASI prompt (dipakai bila asisten AI
     * aktif). Null = verifikasi AI dilewati (cek lokal tetap jalan).
     */
    @Volatile var aiVerifyProvider: (suspend (String) -> String?)? = null

    /**
     * v1.21: buat prompt yang DIJAMIN unik vs seluruh riwayat sesi.
     * Mode "preset40k" (default): FortyKPromptForge kamus raksasa;
     * mode "unique": forge lama. Bila UniquenessEngine tersedia, prompt
     * di-regenerasi otomatis sampai lolos cek hash + Jaccard (maks 12
     * attempt, ruang kamus ≈10^22 — collision praktis mustahil).
     */
    private suspend fun generateUniquePrompt(
        w: Wallet,
        cfg: AppSettings.Snapshot,
        runId: String,
    ): String {
        val forgeOne: (Int) -> String = { attempt ->
            if (cfg.agentPromptPreset == "preset40k") {
                com.flop.airdrop.ai.FortyKPromptForge.forge(
                    walletIndex = w.id,
                    walletAddress = w.address,
                    sessionNonce = System.currentTimeMillis(),
                    attempt = attempt,
                )
            } else {
                com.flop.airdrop.ai.VoucherPromptForge.forge(
                    walletIndex = w.id,
                    walletAddress = w.address,
                    sessionNonce = System.currentTimeMillis(),
                )
            }
        }
        val engine = uniqueness ?: return forgeOne(1)
        val (prompt, verdict) = engine.generateUnique(w.id, forgeOne)
        LogHub.info(
            "sesi4t $runId prompt ${com.flop.airdrop.ai.PromptDictionary.combinationSpaceText()} " +
                "unik=${verdict.unique} (mirip-max %.3f, attempt ${verdict.attempts})".format(verdict.maxSimilarity)
        )
        return prompt
    }

    /**
     * v1.21: verifikasi MIRIP oleh asisten AI (bila aktif). Fire-and-forget:
     * hasil dicatat ke LogHub; AI tidak memveto sesi (jaringan AI bisa
     * terganggu — sesi voucher tidak boleh terblokir karenanya).
     */
    private fun verifyPromptViaAi(prompt: String, runId: String) {
        val provider = aiVerifyProvider ?: return
        val engine = uniqueness ?: return
        aiVerifyScope?.let { scope ->
            scope.launch {
                try {
                    val verifyPrompt = engine.buildAiVerifyPrompt(prompt) ?: return@launch
                    val reply = provider(verifyPrompt) ?: return@launch
                    val similar = engine.parseAiVerifyReply(reply)
                    if (similar) {
                        // AI menilai mirip — log warning; cek lokal sudah
                        // menjamin Jaccard rendah, jadi ini hanya sinyal audit.
                        LogHub.warn("sesi4t $runId: AI-verify menilai prompt mirip riwayat — cek manual disarankan")
                    } else {
                        LogHub.ok("sesi4t $runId: AI-verify prompt unik ✓")
                    }
                } catch (e: Exception) {
                    LogHub.net("sesi4t $runId: AI-verify skip (${e.message?.take(60)})")
                }
            }
        }
    }

    /**
     * v1.21: scope coroutine utk verifikasi AI async (di-wiring FlopEngine).
     * Null = verifikasi AI dilewati.
     */
    @Volatile var aiVerifyScope: kotlinx.coroutines.CoroutineScope? = null

    // ================= Sesi =================

    /**
     * Jalankan satu sesi agent untuk wallet (dry-run friendly): port runAgentSession.
     * Sesi native memakai inference endpoint flopmesh bila tersedia; hasil
     * diverifikasi via delta voucher.
     *
     * v1.19 (optimasi voucher): prompt default kini dari [VoucherPromptForge]
     * (panjang + unik tiap sesi, mode cfg.agentPromptMode="unique") dan body
     * POST menyertakan `maxTokens` (default 8192) — dua komponen penentu G_n:
     * voucher testnet = min(FLOP paid, G_n × 2e-8), jadi token & prefill nyata
     * menaikkan voucher, sedangkan escrow besar tidak. Call-site lama yang
     * melewatkan prompt pendek ("autorun spend", "starter spend") otomatis
     * di-upgrade ke forge bila mode unique aktif.
     *
     * [shouldStop] (v1.11): poll kooperatif — dicek di loop polling verifikasi
     * voucher supaya stop task manual tidak menahan semaphore paralel sampai
     * 10×3s penuh. Default null = perilaku lama (polling sampai habis).
     */
    suspend fun runSession(
        item: PlanItem,
        prompt: String = "Hello agent",
        shouldStop: (() -> Boolean)? = null,
    ): SessionResult {
        // v1.15: gate toggle tugas "Belanja Miner" — SATU titik untuk SEMUA
        // jalur belanja miner (tombol Agent, starter sweep, auto-spend
        // miner-watch, autorun, AI buy_*): toggle OFF → tidak ada sesi belanja
        // sama sekali (gate fase autorun saja tidak menutup jalur lain).
        if (!settings.snapshot().taskSpendEnabled) {
            LogHub.warn("sesi agent diblokir: tugas \"Belanja Miner\" OFF (toggle di Worker/Dashboard)")
            return SessionResult(
                ok = false,
                status = "disabled",
                voucherDelta = null,
                error = "Tugas belanja miner dinonaktifkan (toggle di Worker/Dashboard)",
            )
        }
        val w = item.wallet
        val cfg = settings.snapshot()

        // v1.20: mode sesi DIRECT 4-TURN (preset offer-4turn-parallel PROVEN) —
        // sesi spot via signed offer langsung ke endpoint miner, TANPA gateway
        // flopmesh /api/session. Voucher 0.15/sesi (vs ~0.0002 gateway lama).
        if (cfg.agentSessionMode == "fourturn") {
            return runFourTurnSession(item, cfg, shouldStop)
        }

        val offer = item.offer ?: return SessionResult(false, "no_offer", null, "tidak ada offer")
        val runId = UUID.randomUUID().toString().take(8)

        // v1.10: proxy aktivitas SPEND untuk sesi ini (belanja sesi = spend).
        // Satu proxy utk seluruh sesi (voucher-before, POST, voucher-after)
        // supaya egress konsisten. Unavailable → gagal jujur (bukan direct).
        val spendProxy: com.flop.airdrop.network.ProxySpec? = try {
            coordinator?.specOrNull(ProxyActivitySPEND, walletIndexOf(w))
        } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
            return SessionResult(false, "proxy_unavailable", null, e.message)
        }
        if (spendProxy != null) {
            LogHub.info("sesi $runId via proxy ${coordinator?.router?.describeSpec(spendProxy) ?: spendProxy.toString()}")
        }

        LogHub.info("sesi #${w.id} ${faucetEngine.short(w.address)} miner=${offer.miner} spend=%.2f runId=$runId".format(item.spendFlop))

        // Verifikasi voucher sebelum
        val before = voucherFlop(w.address, spendProxy)

        // v1.19: prompt efektif — forge panjang-unik (mode "unique") atau
        // apa adanya (mode "legacy" / prompt eksplisit dari caller penting
        // seperti aksi AI buy_miner_slot).
        // v1.21: forge kini lewat UniquenessEngine — dijamin unik vs seluruh
        // riwayat (hash + Jaccard), regenerasi otomatis bila mirip.
        val legacyCallers = setOf("Hello agent", "autorun spend", "starter spend", "auto-spend miner kosong", "AI buy_miner_slot")
        val effectivePrompt = when {
            cfg.agentPromptMode == "unique" && prompt in legacyCallers ->
                generateUniquePrompt(w, cfg, runId)
            else -> prompt
        }

        // v1.9: inference POST dalam lease atom — jangan diputus rotasi pesawat.
        // v1.19: body + maxTokens (default 8192) — penentu G_n completion;
        // prompt di-escape JSON minimal (quote/backslash) supaya body tetap valid.
        val promptJson = effectivePrompt
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        val inferRes = lease.withNetworkOrDirect("session:$runId") {
            network.httpJson(
                "${FlopNetwork.FLOPMESH_URL}/api/session",
                "POST",
                """{"address":"${w.address}","offerId":"${offer.id}","maxFlop":${item.spendFlop},"model":"${cfg.agentModel}","maxTokens":${cfg.agentMaxTokens.coerceIn(256, 8192)},"prompt":"$promptJson"}""",
                headers = mapOf("Content-Type" to "application/json"),
                proxy = spendProxy,
            )
        }

        if (inferRes.code == 404 || inferRes.code == 501) {
            val msg = "gateway sesi testnet tidak tersedia (http ${inferRes.code}) — sesi dicatat pending"
            LogHub.warn("sesi $runId: $msg")
            if (inferRes.code == -1 && spendProxy != null && coordinator != null) {
                coordinator.router.markFailed(ProxyActivitySPEND, spendProxy)
            }
            return SessionResult(false, "unavailable", null, msg)
        }
        if (inferRes.code != 200) {
            LogHub.fail("sesi $runId: http ${inferRes.code} ${inferRes.error ?: ""}")
            if (inferRes.code == -1 && spendProxy != null && coordinator != null) {
                coordinator.router.markFailed(ProxyActivitySPEND, spendProxy)
            }
            return SessionResult(false, "fail", null, "http ${inferRes.code}")
        }

        // 2) polling verifikasi voucher (AGENT_VERIFY_TRIES x delay)
        var delta: Double? = null
        repeat(cfg.agentVerifyTries) {
            // v1.11: stop kooperatif — keluar dari polling lebih awal bila
            // user minta stop (sesi sudah dibayar; hasil = unverified).
            if (shouldStop?.invoke() == true) {
                LogHub.warn("sesi $runId: polling voucher dihentikan user (attempt lebih awal)")
                return@repeat
            }
            delay(cfg.agentVerifyDelaySec * 1000L)
            val now = voucherFlop(w.address, spendProxy)
            if (now != null && before != null && now > before) {
                delta = now - before
                return@repeat
            }
        }
        val ok = delta != null
        if (ok) {
            // v1.19: log voucher-per-FLOP langsung — metrik inti optimasi
            // (cara lama "Hello agent"+256 token: ±0.00002/FLOP).
            val perFlop = (delta ?: 0.0) / item.spendFlop.coerceAtLeast(0.0001)
            LogHub.ok(
                "sesi $runId verified: voucher +%.4f (%.4f/FLOP, spend %.2f, maxTok %d, prompt %d char)".format(
                    delta, perFlop, item.spendFlop, cfg.agentMaxTokens, effectivePrompt.length,
                )
            )
        } else {
            LogHub.warn("sesi $runId: voucher belum terlihat setelah ${cfg.agentVerifyTries} polling")
        }
        notifySessionBought(w.id, w.address, ok)
        return SessionResult(ok, if (ok) "verified" else "unverified", delta, null)
    }

    /**
     * v1.14.3: setelah sukses parse, hasil juga ditulis ke cache disk
     * vouchers.json (best-effort — try/catch penuh, gagal tulis tidak
     * pernah mengganggu return value / alur pemanggil). Merge per-address
     * (entry lama dipertahankan fieldnya, error tidak menghapus data
     * sukses sebelumnya). streams diisi bila response punya daftar
     * voucher (summary.vouchers = array) — jumlah item array = jumlah
     * voucher aktif; head = summary.head bila ada.
     */
    suspend fun voucherFlop(
        address: String,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): Double? =
        lease.withNetworkOrDirect("voucher:$address") {
            val res = network.fetchVoucherSummary(address, proxy)
            if (res.code != 200) return@withNetworkOrDirect null
            // v1.14.3: metadata tambahan di-parse TERPISAH dari nilai utama —
            // exception di field opsional tidak boleh membuat nilai voucher
            // ikut null. jumlah voucher = ukuran array summary.vouchers
            // (daftar stream voucher aktif) bila server menyertakannya;
            // head = summary.head bila ada.
            var streamsCount: Int? = null
            var head: String? = null
            try {
                val metaObj = json.parseToJsonElement(res.body).jsonObject
                val summary = metaObj["summary"] as? JsonObject
                streamsCount = (summary?.get("vouchers") as? kotlinx.serialization.json.JsonArray)?.size
                head = summary?.get("head")?.jsonPrimitive?.content
            } catch (_: Exception) { }
            val value: Double? = try {
                val obj = json.parseToJsonElement(res.body).jsonObject
                val summary = obj["summary"] as? JsonObject
                summary?.get("agentVouchers")?.jsonPrimitive?.content?.toDoubleOrNull()
                    ?: summary?.get("freeFlop")?.jsonPrimitive?.content?.toDoubleOrNull()
            } catch (e: Exception) { null }
            // v1.14.3: cache disk best-effort — tidak pernah lempar ke pemanggil.
            if (value != null) {
                try {
                    val merged = store.loadVouchers().toMutableMap()
                    val now = Instant.now().toString()
                    merged[address] = com.flop.airdrop.data.VoucherWalletEntry(
                        voucherFlop = value,
                        checkedAt = now,
                        lastGoodAt = now,
                        streams = streamsCount,
                        head = head,
                    ).let { fresh ->
                        // pertahankan id wallet bila entry lama sudah punya
                        merged[address]?.let { old ->
                            fresh.copy(id = old.id, lastError = old.lastError)
                        } ?: fresh
                    }
                    store.saveVouchers(merged)
                } catch (_: Exception) {
                    // disk gagal / parse ulang gagal — abaikan, fungsi utama
                    // tetap mengembalikan nilai live.
                }
            }
            value
        }

    // ================= Starter spend =================

    /**
     * Starter: wallet saldo kecil yang belum pernah spend — sesi minEscrow
     * termurah lalu auto-refill (spec 04 §5).
     *
     * v1.7.1: auto-refill kini benar-benar menjalankan klaim faucet (dulu
     * hanya log) dan menghormati setting agent_refill_before_session /
     * agent_faucet_retries (kunci v1.3.0 yang sebelumnya tidak dibaca).
     */
    suspend fun runStarterSweep(onEach: suspend (Int, Int, String) -> Unit): Int {
        val cfg = settings.snapshot()
        val wallets = AccountMode.select(cfg, store)
        val offers = fetchOffers().filter { offerUsable(it, cfg) }.sortedBy { it.minEscrow }
        val cheapest = offers.firstOrNull() ?: run {
            LogHub.warn("starter: tidak ada offer — skip")
            return 0
        }
        var count = 0
        for ((i, w) in wallets.withIndex()) {
            // v1.10: saldo starter via proxy SPEND wallet ini.
            val balance = liveBalanceFlop(w.address, spendProxyFor(w))
            if (balance <= 0.0 || balance >= cfg.agentMinFlop) continue // hanya saldo starter kecil
            if (w.faucetStatus != "success") continue // pernah dapat grant
            LogHub.info("starter #${w.id}: sesi murah ${cheapest.minEscrow} FLOP")
            val item = PlanItem(w, balance, cheapest.minEscrow, cheapest, "planned")
            val res = runSession(item, "starter spend")
            if (res.ok || res.status == "unverified") {
                // v1.7.1: refill setelah starter spend — jalankan klaim faucet
                // nyata (agent_refill_before_session ON, default) dengan retry
                // sesuai agent_faucet_retries; OFF = hanya catat.
                if (cfg.agentRefillBeforeSession) {
                    LogHub.info("starter #${w.id}: refill otomatis (${cfg.agentFaucetRetries}x)")
                    val refilled = faucetEngine.singleClaim(
                        w,
                        maxAttempts = cfg.agentFaucetRetries.coerceAtLeast(1),
                        refill = true,
                    )
                    LogHub.info(
                        "starter #${w.id}: refill ${if (refilled) "OK" else "gagal/queued"}"
                    )
                } else {
                    LogHub.info("starter #${w.id}: refill dilewati (agent_refill_before_session nonaktif)")
                }
                count++
            }
            onEach(i + 1, wallets.size, w.address)
        }
        return count
    }

    // ================= Refill =================

    /**
     * Refill semua wallet (menu 6 opsi 2): klaim faucet serial tanpa cek saldo.
     * [shouldStop] (v1.5): batal kooperatif antar wallet saat user minta stop.
     *
     * @deprecated v1.11: jalur ini memanggil singleClaim TANPA mutex manual —
     * pemanggil baru harus memakai
     * [ManualTaskOrchestrator.refillTask] (gate mutex ManualOps + mode
     * eksekusi proxy-paralel / serial-rotasi / direct). Call-site lama
     * (AiActionRegistry/AgentScreen) sedang dialihkan.
     */
    @Deprecated("pakai ManualTaskOrchestrator.refillTask", level = DeprecationLevel.WARNING)
    suspend fun refillAll(
        onEach: suspend (Int, Int, String, Boolean) -> Unit,
        shouldStop: (() -> Boolean)? = null,
    ): Int {
        val cfg = settings.snapshot()
        val wallets = AccountMode.select(cfg, store)
        var okCount = 0
        for ((i, w) in wallets.withIndex()) {
            if (shouldStop?.invoke() == true) {
                LogHub.info("refill-all dihentikan (stop) pada ${i}/${wallets.size}")
                break
            }
            val done = faucetEngine.singleClaim(w, shouldStop = shouldStop, refill = true)
            if (done) okCount++
            onEach(i + 1, wallets.size, w.address, done)
            kotlinx.coroutines.delay(cfg.agentFaucetMinIntervalSec * 1000L)
        }
        LogHub.summary("refill-all: $okCount/${wallets.size} klaim sukses")
        return okCount
    }
}
