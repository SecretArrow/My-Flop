package com.flop.airdrop.engine

import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.network.FaucetClient
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Composition root manual (DI tanpa Hilt): satu instance engine dibagikan ke
 * Activity & Service via FlopApp. balanceFlow: ringkasan saldo untuk dashboard.
 */
class FlopEngine(
    private val app: FlopApp,
    val settings: AppSettings,
    val store: JsonStore,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    data class BalanceSummary(
        val walletCount: Int = 0,
        val totalFlop: Double = 0.0,
        /** v1.14.3: jumlah wallet dengan flop > 0 (stat "Wallet Bersaldo"). */
        val walletsWithFlop: Int = 0,
        val updatedAt: Long = 0,
        /** v1.17.2: jumlah entry flop=null (cek RPC gagal / akun belum ada
         *  di chain) — membedakan "0 karena semua cek gagal" dari "0 sejati".
         *  UI memakai ini untuk indikator cek-gagal, bukan angka 0.00 polos
         *  yang tampak seperti data valid. */
        val failedCount: Int = 0,
    )

    private val _balanceFlow = MutableStateFlow(BalanceSummary())
    val balanceFlow: StateFlow<BalanceSummary> = _balanceFlow.asStateFlow()

    data class VoucherSummary(
        val walletCount: Int = 0,
        val totalVoucherFlop: Double = 0.0,
        val updatedAt: Long = 0,
    )

    // v1.17: ringkasan voucher reaktif — checkAllVouchers/AgentEngine kini
    // menulis vouchers.json, dashboard perlu melihat perubahan itu.
    private val _voucherFlow = MutableStateFlow(VoucherSummary())
    val voucherFlow: StateFlow<VoucherSummary> = _voucherFlow.asStateFlow()

    /**
     * v1.17.4: ringkasan kesehatan PROXY reaktif untuk indikator dashboard.
     * Sebelumnya DashboardScreen memanggil coordinator.listFor() (stat mtime
     * file = I/O) langsung di composition — main thread + angka tidak
     * reaktif (proxy yang pulih setelah TTL 5 menit tetap terhitung "mati"
     * sampai state lain kebetulan berubah). Kini flow ini yang jadi sumber
     * tunggal tampilan: dihitung di scope engine, dashboard tinggal collect.
     */
    data class ProxyHealth(
        /** true bila proxy global ON dan minimal satu aktivitas aktif. */
        val enabled: Boolean = false,
        /** Total proxy di daftar semua aktivitas aktif (faucet/spend/…). */
        val total: Int = 0,
        /** Proxy terblokir (TTL 5 mnt) = MATI. */
        val dead: Int = 0,
        /** Label aktivitas aktif utk pesan banner (mis. "Faucet, Kirim / Belanja FLOP"). */
        val labels: String = "",
        /** Waktu hitung terakhir (epoch ms). */
        val updatedAt: Long = 0,
    ) {
        val alive: Int get() = (total - dead).coerceAtLeast(0)
    }

    private val _proxyHealth = MutableStateFlow(ProxyHealth())
    val proxyHealth: StateFlow<ProxyHealth> = _proxyHealth.asStateFlow()

    init {
        // refresh ringkasan saldo saat start + tiap kali balances.json berubah
        scope.launch {
            refreshBalanceSummary()
        }
        // v1.14.3: file-watch sederhana balances.json — BUG UTAMA v1.14.2:
        // balanceFlow hanya di-refresh sekali saat init (+delay 5 detik yang
        // TIDAK mengulang apa pun), sehingga hasil checkAllBalances yang
        // ditulis FaucetEngine ke balances.json tidak pernah terlihat UI.
        // Mekanisme dipilih: POLL mtime file tiap ~5 detik DI SCOPE ENGINE ini
        // (bukan callback FaucetEngine -> FlopEngine) supaya TIDAK ada
        // dependensi sirkular baru faucet<->engine dan tidak menyentuh
        // FaucetEngine/ManualOps sama sekali. Poll mtime = murah (stat call),
        // aman restart (sumber kebenaran = file), dan menangkap SEMUA penulis
        // balances.json (worker, autorun fase saldo, cek saldo Wallets tab).
        // Manual refresh (refreshBalanceSummary) tetap jalan untuk refresh
        // paksa dari UI — poller memakai mtime sebagai cache key sehingga
        // refresh manual tidak memicu re-read dobel.
        scope.launch {
            var lastMtime = -1L
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                try {
                    // Dispatchers.Default: File.lastModified = syscall singkat.
                    val mtime = store.balancesFile.lastModified()
                    if (mtime != lastMtime) {
                        lastMtime = mtime
                        refreshBalanceSummary()
                    }
                } catch (_: Exception) {
                    // stat gagal (file sementara hilang saat atomic rename) —
                    // coba lagi tick berikutnya; jangan matikan poller.
                }
                kotlinx.coroutines.delay(5000)
            }
        }
        // v1.17: file-watch vouchers.json — pola identik poller balances.json
        // di atas (mtime sebagai cache key, stat murah, sumber kebenaran =
        // file supaya menangkap semua penulis: checkAllVouchers, AgentEngine
        // voucherFlop, cek voucher per-wallet di UI).
        scope.launch {
            var lastMtime = -1L
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                try {
                    val mtime = store.vouchersFile.lastModified()
                    if (mtime != lastMtime) {
                        lastMtime = mtime
                        refreshVoucherSummary()
                    }
                } catch (_: Exception) {
                    // stat gagal (atomic rename) — coba lagi tick berikutnya.
                }
                kotlinx.coroutines.delay(5000)
            }
        }
        // v1.17.4: poller kesehatan proxy — pola identik poller balances/
        // vouchers. Dua pemicu digabung: (1) TTL blacklist 5 menit — entri
        // kedaluwarsa harus hilang dari "mati" TANPA menunggu state lain
        // berubah (bug lama: banner proxy basi saat dashboard idle);
        // (2) mtime file list proxy — edit daftar di Pengaturan langsung
        // terlihat. Interval 15 detik cukup (indikator, bukan kontrol).
        scope.launch {
            while (isActive) {
                try {
                    val cfg = settings.snapshot()
                    // Selalu recompute tiap 15 s: TTL blacklist bisa habis
                    // kapan pun. Murah — listFor() cache by (mtime,size),
                    // parse ulang hanya bila file list berubah.
                    refreshProxyHealth(cfg)
                } catch (_: Exception) {
                    // stat gagal (atomic rename) — coba lagi tick berikutnya.
                }
                kotlinx.coroutines.delay(15_000)
            }
        }
    }

    /**
     * Hitung ulang [ProxyHealth] — dipanggil poller init + refresh manual.
     * cfg opsional (null = ambil snapshot sendiri di dalam coroutine scope
     * engine — tanpa runBlocking default param yang bisa memblok caller).
     * Body dibungkus try/catch: poller init bisa dispatch SEBELUM konstruktor
     * selesai (proxyRouter/proxyCoordinator dideklarasikan setelah init block)
     * — akses premature di-skip, tick poller berikutnya mengulang.
     */
    fun refreshProxyHealth(cfgOrNull: AppSettings.Snapshot? = null) {
        scope.launch {
            try {
                val cfg = cfgOrNull ?: settings.snapshot()
                val enabledActs = com.flop.airdrop.network.ProxyActivity.entries
                    .filter { proxyCoordinator.activityEnabled(cfg, it) }
                if (enabledActs.isEmpty()) {
                    _proxyHealth.value = ProxyHealth(enabled = false, updatedAt = System.currentTimeMillis())
                    return@launch
                }
                val total = enabledActs.sumOf { proxyCoordinator.listFor(it).size }
                // blockedSummary sudah purge entri TTL kedaluwarsa (fix v1.17.3).
                val dead = enabledActs.sumOf { proxyRouter.blockedSummary(it).size }
                _proxyHealth.value = ProxyHealth(
                    enabled = true,
                    total = total,
                    dead = dead,
                    labels = enabledActs.joinToString { it.label() },
                    updatedAt = System.currentTimeMillis(),
                )
            } catch (_: Exception) {
                // konstruksi belum selesai / file sedang di-rename atomic —
                // tick poller berikutnya (15 s) mencoba lagi.
            }
        }
    }

    fun refreshVoucherSummary() {
        scope.launch {
            val v = store.loadVouchers()
            val total = v.values.mapNotNull { it.voucherFlop }.sum()
            _voucherFlow.value = VoucherSummary(v.size, total, System.currentTimeMillis())
        }
    }

    fun refreshBalanceSummary() {
        scope.launch {
            val b = store.loadBalances()
            val total = b.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
            // v1.14.3: wallet BERSALDO (flop > 0) ikut dibawa di ringkasan —
            // dashboard butuh angka itu tanpa membaca ulang file di composition.
            val withBalance = b.values.count { (it.flop?.toDoubleOrNull() ?: 0.0) > 0.0 }
            // v1.17.2: jumlah cek gagal (flop=null) ikut dibawa — UI bisa
            // menunjukkan "cek gagal utk N wallet" alih-alih 0.00 menyesatkan.
            val failed = b.values.count { it.flop == null }
            _balanceFlow.value = BalanceSummary(b.size, total, withBalance, System.currentTimeMillis(), failed)
        }
    }

    val network: FlopNetwork = FlopNetwork(
        settingsRpcUrl = { kotlinx.coroutines.runBlocking { settings.snapshot().rpcUrl } },
        connectTimeoutSec = 15,
        callTimeoutSec = 60,
        // v1.13 (audit 03 P1): setting proxyRetryAttempts (default 4) kini
        // benar-benar dipakai sebagai batas attempt retry RPC (dulu dead).
        rpcRetryLimitProvider = { kotlinx.coroutines.runBlocking { settings.snapshot().proxyRetryAttempts } },
    )

    val faucetClient = FaucetClient(network) {
        kotlinx.coroutines.runBlocking { settings.snapshot().faucetUrl }
    }

    val walletManager = WalletManager(store, settings)

    // v1.9: LEASE NETWORK bersama — koordinasi "jangan ganggu tugas network
    // berjalan" antara rotasi Mode Pesawat dan semua engine. Dibuat SEKALI di
    // composition root dan dipakai airplane.rotator + faucet + transfer +
    // agent + minerWatch; barrier rotator menunggu operasi aktif selesai.
    val networkLease = NetworkLease()

    // v1.10: PROXY ROUTER + COORDINATOR — assignment proxy per-aktivitas
    // (Faucet/Spend/Recovery/Refill; mode wallet_index|sequential; cursor
    // persist restart-safe; blacklist TTL 5 menit). Satu coordinator dipakai
    // SEMUA engine supaya daftar & counter konsisten.
    val proxyRouter = com.flop.airdrop.network.ProxyRouter(store)
    val proxyCoordinator = com.flop.airdrop.network.ProxyCoordinator(
        settings, store, proxyRouter)

    /** v1.10: index wallet utk assignment WALLET_INDEX — index dalam daftar
     *  wallet LENGKAP yang diurut id (stabil antar-restart, bukan id mentah:
     *  kalau wallet dihapus, index bergeser konsisten utk semua aktivitas). */
    private val walletIndexOf: (com.flop.airdrop.data.Wallet) -> Int = { w ->
        try {
            store.loadWallets().sortedBy { it.id }.indexOfFirst { it.id == w.id }.coerceAtLeast(0)
        } catch (e: Exception) { w.id - 1 }
    }

    // IP-Guard: 1 IP = 1 wallet (fitur on/off di Settings; skip wallet lain + peringatan).
    val ipGuard = IpGuard(app, settings, network)

    // Rotasi IP via on/off Mode Pesawat (root | accessibility | manual | auto).
    val airplane = AirplaneModeRotator(app, settings, network, ipGuard, scope, lease = networkLease)

    val faucet = FaucetEngine(app, settings, store, walletManager, network, faucetClient, scope,
        ipGuard = ipGuard, lease = networkLease,
        coordinator = proxyCoordinator, walletIndexOf = walletIndexOf)
    val agent = AgentEngine(app, settings, store, walletManager, network, faucet,
        lease = networkLease, coordinator = proxyCoordinator, walletIndexOf = walletIndexOf
    ).apply {
        // v1.20: pair provider sesi 4-turn — sign extrinsic openChannelWithProfiledOffer
        // dengan keypair wallet (sama provider TransferEngine/SendEngine).
        fourTurnPairProvider = { w -> walletManager.pairOf(w) }

        // v1.21: engine keunikan prompt — SHA-256 + minhash Jaccard dgn
        // riwayat persist (filesDir/prompt_history.jsonl); regenerasi
        // otomatis bila prompt mirip (>0.55) atau hash sama.
        uniqueness = com.flop.airdrop.ai.UniquenessEngine.fromContext(app)

        // v1.21: verifikasi prompt oleh asisten AI saat aktif (async, tanpa
        // veto — cek lokal otoritatif). Provider dibangun per-verifikasi
        // dari snapshot settings terbaru; ring/policy lokal (instance state
        // rotasi key milik closure ini).
        aiVerifyScope = scope
        val verifyKeyRing = com.flop.airdrop.ai.OpenRouterKeyRing(settings = settings)
        val verifyPolicy = com.flop.airdrop.ai.AiModelPolicy()
        aiVerifyProvider = { verifyPrompt ->
            val cfgNow = settings.snapshot()
            if (!cfgNow.aiEnabled) null
            else {
                val provider = com.flop.airdrop.ai.AiProviderFactory.providerOf(
                    cfgNow, app, verifyKeyRing, verifyPolicy)
                provider.chat(
                    listOf(
                        com.flop.airdrop.ai.AiChatMessage("system",
                            "Kamu pemeriksa keunikan dokumen teknis. Jawab hanya JSON yang diminta."),
                        com.flop.airdrop.ai.AiChatMessage("user", verifyPrompt),
                    ),
                    emptyList(),
                ).getOrNull()?.text
            }
        }
    }
    val minerWatch = MinerWatchEngine(app, settings, store, network, agent, lease = networkLease)

    init {
        // Notifikasi ketika wallet di-SKIP karena IP dipakai wallet lain
        // (permintaan user: "beri peringatan dan tak usah dikerjakan").
        ipGuard.onBlocked = { address, reason ->
            try {
                val nm = app.getSystemService(android.content.Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
                val n = com.flop.airdrop.service.Notifications.statusNotification(
                    app, "IP-Guard: wallet dilewati",
                    (reason ?: "IP sedang dipakai wallet lain") + " — tugas $address di-SKIP",
                )
                nm.notify(3005, n)
            } catch (_: Exception) {}
        }
    }

    // Fitur "Kirim / Transfer FLOP" (v1.17.5, sebelumnya keliru berlabel
    // "Belanja FLOP"): transfer native (transfer_keep_alive) via RPC.
    // v1.9: lease diteruskan — spend + liveBalance ikut koordinasi rotasi.
    val transfer = TransferEngine(settings, store, network, lease = networkLease)

    // v1.17: engine "Kirim FLOP" massal (pane Send + aksi AI send_flop_batch)
    // — reuse transfer untuk spend & estimasi fee, walletManager untuk pair.
    val sendEngine = SendEngine(settings, store, network, transfer, walletManager, networkLease, scope)
    // ===== v1.4.0: RECOVERY (jurnal belanja + auto-retry + verifikasi) =====
    // spendJournal & recovery dibangun SEBELUM manualOps karena belanja
    // manual kini berjalan melalui recovery (jurnal + retry + verifikasi).
    val spendJournal = com.flop.airdrop.data.SpendJournal(store)

    /** Wallet + mnemonic untuk sign (dari walletManager; null = tanpa mnemonic). */
    private suspend fun walletWithSeed(walletId: Int): Pair<com.flop.airdrop.data.Wallet, String>? {
        val w = store.loadWallets().find { it.id == walletId } ?: return null
        val mnemonic = w.mnemonic ?: return null
        return w to mnemonic
    }

    val recovery = RecoveryEngine(
        journal = spendJournal,
        transfer = transfer,
        settings = settings,
        scope = scope,
        pairProvider = { walletId -> walletWithSeed(walletId) },
        coordinator = proxyCoordinator,
        walletIndexOf = walletIndexOf,
    ).also {
        // v1.11.1 (audit 02 P1): verifikasi on-chain tidak memakai heuristik
        // saldo dest untuk wallet milik sendiri (false-confirm). Alamat wallet
        // dimuat ulang tiap kali verifikasi berjalan (relaxed: null saat file
        // belum terbaca) via provider read-only; sederhana: set awal + refresh
        // saat composition root dibangun (wallet jaris berubah via import).
        it.ownWalletAddresses = try {
            store.loadWallets().map { w -> w.address }.toSet()
        } catch (_: Exception) { emptySet() }
    }

    // Facade tombol manual (faucet / belanja / refill / refresh saldo);
    // belanja kini via RecoveryEngine (jurnal + auto-retry + verifikasi).
    val manualOps = ManualOps(
        settings = settings,
        store = store,
        faucet = faucet,
        agent = agent,
        transfer = transfer,
        scope = scope,
        recovery = recovery,
        coordinator = proxyCoordinator,
        walletIndexOf = walletIndexOf,
        airplane = airplane, // v1.17: tombol manual lama ikut rotasi per-wallet mode pesawat
    ).apply {
        // inject pair provider dari walletManager (hindari circular ctor)
        pairProvider = { w -> walletManager.pairOf(w) }
    }

    // ===== v1.11: TASK MANUAL ORCHESTRATOR (4 tombol tab Worker) =====
    // Dibangun SETELAH manualOps (gate-nya mutex manual) — semua dependency
    // sudah tersedia di composition root ini. `autorun` di-late-inject oleh
    // FlopApp setelah AutorunEngine dibangun (cek gate "autorun berjalan").
    // v1.11.1 (audit 02 P0): minerWatch diberi gate ManualOps yang sama —
    // drainFreeMiners tidak boleh balapan dengan buy task manual.
    val orchestrator = ManualTaskOrchestrator(
        settings = settings,
        store = store,
        faucet = faucet,
        agent = agent,
        recovery = recovery,
        manualOps = manualOps,
        ipGuard = ipGuard,
        airplane = airplane,
        coordinator = proxyCoordinator,
        walletIndexOf = walletIndexOf,
    )
    init { minerWatch.manualOps = manualOps }

    // ===== v1.4.0: AUTO-GATEWAY (health-check RPC/AI + default endpoint) =====
    val autoGateway = AutoGatewayEngine(settings, network, scope)

    // ===== v1.4.0: PARTICIPANT (profil aktivitas per wallet) =====
    val participants = ParticipantEngine(
        store = com.flop.airdrop.data.ParticipantStore(store),
        settings = settings,
        engine = this,
        scope = scope,
    )

    init {
        // Hook participant tracking ke engine lama (callback nullable —
        // tanpa refactor kontrak lama; guard di sisi pemanggil).
        faucet.onClaimOutcome = { walletId, address, ok, body ->
            participants.onClaimOutcome(walletId, address, ok, body)
        }
        agent.onSessionBought = { walletId, address, ok ->
            participants.onSessionBought(walletId, address, ok)
        }
    }

    // Katalog model AI (fetch/search/free-filter) untuk Settings & AI screen.
    val aiModelCatalog = com.flop.airdrop.ai.AiModelCatalog(settings, network)

    fun refreshBalancesAfterJob() = refreshBalanceSummary()
}
