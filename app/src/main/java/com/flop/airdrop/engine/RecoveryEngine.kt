package com.flop.airdrop.engine

import com.flop.airdrop.crypto.KeyPairFlop
import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.SpendEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.network.ProxyActivity
import com.flop.airdrop.network.ProxyActivity.RECOVERY as ProxyActivityRECOVERY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * RECOVERY ENGINE (v1.4.0) — belanja FLOP dengan jurnal + auto-retry + verifikasi on-chain.
 *
 * Alur spendWithRecovery:
 *  1. append jurnal status "pending" (sebelum eksekusi — bukti niat belanja
 *     tetap ada walau app mati mendadak).
 *  2. coba transfer.spend → sukses: status "submitted" + txHash.
 *  3. poll verifikasi on-chain (maks 10x @3s via saldo sumber/tujuan) →
 *     terverifikasi: "confirmed"; tidak: "needs_review".
 *  4. gagal submit: klasifikasi error — transient (timeout, UnknownHost,
 *     HTTP >= 500 / 429, reset koneksi) → retry (total 3 attempt, backoff
 *     [retryDelayMs]); permanen (saldo kurang, alamat invalid, dsb.) →
 *     langsung "failed" tanpa retry.
 *
 * API publik: spendWithRecovery / retryEntry / retryAllPending / verifyEntry /
 * state (RecoveryUiState) + companion isTransientError (open-for-test).
 *
 * v1.8.1 GUARD ANTI DOUBLE-SPEND: entri yang sudah punya txHash TIDAK PERNAH
 * di-re-spend oleh retryEntry/retryAllPending — tx app memakai era IMMORTAL
 * (0x00, tidak kedaluwarsa di chain) sehingga tx lama bisa mendarat kapan
 * saja; mengirim tx baru untuk entri sama berarti membayar DUA KALI. Entri
 * ber-tx hanya diverifikasi ulang on-chain; re-spend hanya untuk entri
 * pending/failed yang belum pernah berhasil submit.
 */
class RecoveryEngine(
    private val journal: SpendJournal,
    private val transfer: TransferEngine,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
    /** Wallet + mnemonic untuk sign (dari WalletManager; null = wallet hilang). */
    private val pairProvider: suspend (Int) -> Pair<Wallet, String>?,
    /** Delay antar retry — bisa diperkecil di unit test. */
    private val retryDelayMs: Long = 3000L,
    /** v1.10: koordinator proxy (null = test lama; recovery jalan direct). */
    val coordinator: com.flop.airdrop.network.ProxyCoordinator? = null,
    private val walletIndexOf: (Wallet) -> Int = { it.id - 1 },
) {

    companion object {
        const val VERIFY_MAX_TRIES = 10
        const val VERIFY_INTERVAL_MS = 3000L
        const val MAX_ATTEMPTS = 3 // 1 percobaan awal + 2 retry

        /**
         * Klasifikasi error transient vs permanen (public-for-test).
         * Transient: gangguan jaringan / server 5xx — layak retry.
         * Permanen: saldo kurang, alamat invalid, format salah — retry tak membantu.
         */
        fun isTransientError(e: Throwable?): Boolean = isTransientMessage(e?.message ?: "")

        /** Klasifikasi berbasis teks pesan error (TransferEngine mengembalikan String). */
        fun isTransientMessage(msg: String): Boolean {
            val m = msg.lowercase()
            // permanen dulu: saldo kurang / alamat atau format salah — retry tak membantu
            if (m.contains("balance too low") || m.contains("saldo") ||
                m.contains("invalid") || m.contains("tidak cukup") ||
                m.contains("bad format") || m.contains("decode")
            ) return false
            return when {
                m.contains("timeout") || m.contains("timed out") -> true
                m.contains("unknownhost") || m.contains("unknown host") -> true
                m.contains("unreachable") -> true
                m.contains("econnreset") || m.contains("connection reset") -> true
                m.contains("socket") -> true
                m.contains("http 429") -> true
                m.contains("http 500") || m.contains("http 502") ||
                    m.contains("http 503") || m.contains("http 504") -> true
                Regex("""\b5\d{2}\b""").containsMatchIn(m) -> true // "submit: 503 bad gateway" dsb.
                m.contains("parse runtime") || m.contains("parse error") -> true
                m.startsWith("rpc:") -> true // rpc error lain (jaringan) — layak retry
                else -> false
            }
        }
    }

    /** Hasil satu operasi recovery untuk UI/service. */
    data class RecoveryOutcome(
        val ok: Boolean,
        val message: String,
        val entry: SpendEntry,
    )

    /** State ringan untuk UI (busy + hasil terakhir + jumlah perlu perhatian). */
    data class RecoveryUiState(
        val busy: Boolean = false,
        val lastOutcome: String? = null,
        val needsAttention: Int = 0,
        /** v1.5: stop kooperatif diminta user — di-clear saat operasi berikutnya mulai. */
        val stopRequested: Boolean = false,
    )

    private val _state = MutableStateFlow(RecoveryUiState())
    val state: MutableStateFlow<RecoveryUiState> = _state

    /** Mutex operasi: satu spend/retry pada satu waktu (hindari nonce race). */
    private val opMutex = Mutex()

    private val keyring = Sr25519Keyring()

    /**
     * v1.11.1 (audit 02 P1): alamat wallet milik sendiri — verifikasi on-chain
     * TIDAK boleh memakai heuristik saldo dest untuk wallet sendiri (bisa
     * menerima klaim faucet/refill dari sumber lain → false-confirm).
     * Late-inject dari FlopEngine; null/test = perilaku lama.
     */
    @Volatile var ownWalletAddresses: Set<String>? = null
    private val ownAddresses: Set<String>
        get() = ownWalletAddresses ?: emptySet()

    // ================= Stop kooperatif (v1.5) =================

    /**
     * Minta stop operasi berjalan (tombol "Stop" di UI). Berlaku untuk:
     * spend/retry yang sedang berjalan, poll verifikasi, dan retryAllPending.
     * Aman dipanggil kapan pun; flag di-clear otomatis saat operasi baru mulai.
     */
    fun requestStop() {
        stopFlag.set(true)
        pushStateAsync()
        LogHub.warn("recovery: STOP diminta user — operasi berjalan dihentikan di titik aman")
    }

    /** True bila user sudah minta stop (di-clear saat start operasi baru). */
    fun isStopRequested(): Boolean = stopFlag.get()

    private val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Clear flag stop lalu set busy=true (dipanggil saat operasi mulai). */
    private fun beginOp() {
        stopFlag.set(false)
        pushStateAsync(busy = true)
    }

    /** Batal-check di titik aman; throw StopRequestedException bila diminta. */
    private fun checkStop() {
        if (stopFlag.get()) throw StopRequestedException()
    }

    /** Sinyal internal: user meminta stop operasi recovery saat ini. */
    class StopRequestedException : Exception("stop diminta pengguna")

    // ================= Spend utama =================

    /**
     * Belanja dengan recovery penuh. Return [RecoveryOutcome] berisi status
     * akhir entri jurnal (confirmed/failed/needs_review).
     */
    suspend fun spendWithRecovery(
        walletId: Int,
        address: String,
        dest: String,
        amountFlop: Double,
    ): RecoveryOutcome {
        val entry = journal.append(walletId, address, dest, amountFlop)
        beginOp()
        try {
            return opMutex.withLock { spendLocked(entry, expectedAfter = null) }
        } catch (e: StopRequestedException) {
            return stopOutcome(entry, "Transfer dihentikan user — entri tersimpan sebagai pending")
        } finally {
            pushState(busy = false)
        }
    }

    /**
     * Inti spend + retry loop (dipanggil dalam mutex).
     * [expectedAfter]: saldo sumber yang diharapkan setelah tx (dari submit
     * sukses sebelumnya — dipakai retry untuk verifikasi tanpa submit ulang).
     */
    private suspend fun spendLocked(initial: SpendEntry, expectedAfter: Double?): RecoveryOutcome {
        var entry = initial
        while (true) {
            checkStop()
            val pair = pairProvider(entry.walletId)
            if (pair == null) {
                entry = entry.copy(
                    status = SpendJournal.STATUS_FAILED,
                    error = "wallet #${entry.walletId} tidak ditemukan / tanpa mnemonic",
                    updatedAtMs = System.currentTimeMillis(),
                )
                journal.update(entry)
                return outcome(false, "Wallet tidak ditemukan", entry)
            }
            entry = entry.copy(attempts = entry.attempts + 1, updatedAtMs = System.currentTimeMillis())
            journal.update(entry)

            // v1.10: proxy RECOVERY untuk attempt ini (ganti proxy antar-attempt,
            // tetap SATU proxy untuk seluruh attempt — runtime/nonce/submit/verify
            // konsisten). Unavailable → attempt gagal jujur (bukan direct).
            val recoveryProxy: com.flop.airdrop.network.ProxySpec? = try {
                coordinator?.specOrNull(ProxyActivityRECOVERY, walletIndexOf(pair.first))
            } catch (e: com.flop.airdrop.network.ProxyUnavailableException) {
                entry = entry.copy(
                    status = SpendJournal.STATUS_PENDING,
                    error = e.message,
                    updatedAtMs = System.currentTimeMillis(),
                )
                journal.update(entry)
                LogHub.net("TX #${entry.id}: proxy recovery tidak tersedia — attempt ${entry.attempts} pending: ${e.message}")
                return outcome(false, "Proxy Recovery tidak tersedia: ${e.message}", entry)
            }
            if (recoveryProxy != null) {
                LogHub.info("TX #${entry.id} via proxy ${coordinator?.router?.describeSpec(recoveryProxy) ?: "?"}")
            }

            val res = try {
                transfer.spend(pair.first, entry.dest, entry.amountFlop, recoveryProxy) { w -> pairOf(w, pair) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StopRequestedException) {
                // sinyal stop dari lapisan transfer — propagasi sebagai stop,
                // bukan kegagalan belanja (v1.5).
                throw e
            } catch (e: Exception) {
                TransferEngine.TransferResult(false, error = e.message ?: e.javaClass.simpleName)
            }

            if (res.ok) {
                entry = entry.copy(
                    status = SpendJournal.STATUS_SUBMITTED,
                    txHash = res.txHash,
                    error = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                journal.update(entry)
                LogHub.ok("TX #${entry.id}: submitted tx=${short(res.txHash)} — verifikasi on-chain…")
                return verifyAndFinalize(entry, res.balanceAfter, recoveryProxy)
            }

            // gagal submit — klasifikasi transient vs permanen
            val err = res.error ?: "?"
            val transient = isTransientMessage(err)
            LogHub.net("TX #${entry.id}: gagal (attempt ${entry.attempts}/$MAX_ATTEMPTS): $err")
            if (transient && entry.attempts < MAX_ATTEMPTS) {
                LogHub.busy("TX #${entry.id}: error transient — retry dalam ${retryDelayMs}ms")
                waitInterruptible(retryDelayMs)
                continue
            }
            entry = entry.copy(
                status = SpendJournal.STATUS_FAILED,
                error = err,
                updatedAtMs = System.currentTimeMillis(),
            )
            journal.update(entry)
            LogHub.fail("TX #${entry.id}: FAILED — $err")
            return outcome(false, "Spend gagal: $err", entry)
        }
    }

    /** Build pair sr25519 dari mnemonic wallet (mirror WalletManager.pairOf). */
    private fun pairOf(w: Wallet, pair: Pair<Wallet, String>): KeyPairFlop {
        val junctions = pair.first.derivation?.let { listOf(it.toString()) } ?: emptyList()
        val kp = keyring.keyPairFromMnemonic(pair.second, junctions)
        check(kp.address == pair.first.address) {
            "alamat derive tidak cocok untuk wallet #${pair.first.id}"
        }
        return kp
    }

    // ================= Verifikasi on-chain =================

    /**
     * Poll verifikasi (maks 10x @3s): confirmed bila saldo sumber turun ke
     * [expectedAfter] (atau saldo tujuan naik >= amount). Gagal verifikasi →
     * needs_review (tx mungkin masih masuk blok — user tinggal verifikasi ulang).
     */
    private suspend fun verifyAndFinalize(
        submitted: SpendEntry,
        expectedAfter: Double,
        proxy: com.flop.airdrop.network.ProxySpec? = null,
    ): RecoveryOutcome {
        var confirmed = false
        // v1.14.2 (crash fix): seluruh polling dibungkus — liveBalanceFlop →
        // freeBalance → systemAccountKey bisa melempar (alamat SS58 korup /
        // decode hex) dan jalur ini berada DI LUAR try/catch submit di
        // spendWithRecovery. Kegagalan verifikasi = needs_review (tx sudah
        // tersubmit — tidak boleh jadi crash app / double-spend).
        try {
            for (i in 1..VERIFY_MAX_TRIES) {
                waitInterruptible(VERIFY_INTERVAL_MS)
                if (stopFlag.get()) {
                    // stop saat menunggu konfirmasi — tx sudah tersubmit; tandai
                    // needs_review supaya user bisa verifikasi ulang nanti.
                    val entry = submitted.copy(
                        status = SpendJournal.STATUS_NEEDS_REVIEW,
                        error = "dihentikan user saat verifikasi — tx ${short(submitted.txHash)} sudah tersubmit",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    journal.update(entry)
                    LogHub.warn("TX #${entry.id}: NEEDS_REVIEW — verifikasi dihentikan user")
                    return outcome(false, "Dihentikan saat verifikasi — tx sudah dikirim, cek ulang nanti", entry)
                }
                val src = transfer.liveBalanceFlop(submitted.address, proxy)
                if (expectedAfter > 0.0 && src <= expectedAfter + submitted.amountFlop * 0.01) {
                    confirmed = true; break
                }
                // v1.11.1 (audit 02/03 P1): heuristik saldo absolut dest mudah
                // FALSE-POSITIVE (dest menerima transfer lain / sudah kaya sejak
                // awal → "confirmed" padahal tx tidak pernah mendarat → guard anti
                // double-spend lalu MENOLAK re-spend selamanya → dana hilang).
                // Pertajam: hanya percaya dest bila dest BUKAN wallet milik sendiri
                // (wallet sendiri bisa menerima klaim faucet/refill dari sumber lain
                // dalam window verifikasi) — dan bila expectedAfter tidak diketahui
                // (verifyEntry, expectedAfter=0.0) minta saldo dest NAIK melebihi
                // baseline-nya sendiri tidak bisa dibuktikan; jadi untuk dest milik
                // sendiri hanya jalur src (expectedAfter) yang berlaku.
                val destIsOwnWallet = ownAddresses.contains(submitted.dest)
                if (!destIsOwnWallet) {
                    val destBal = transfer.liveBalanceFlop(submitted.dest, proxy)
                    if (destBal >= submitted.amountFlop * 0.999) {
                        confirmed = true; break
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // verifikasi error (RPC/decode) — tx SUDAH tersubmit: needs_review,
            // jangan crash dan jangan re-spend.
            val entry = submitted.copy(
                status = SpendJournal.STATUS_NEEDS_REVIEW,
                error = "verifikasi error: ${e.message ?: e.javaClass.simpleName}",
                updatedAtMs = System.currentTimeMillis(),
            )
            journal.update(entry)
            LogHub.fail("TX #${entry.id}: NEEDS_REVIEW — verifikasi error: ${e.message}")
            return outcome(false, "Spend tersubmit tapi verifikasi error — cek ulang nanti", entry)
        }
        val entry = submitted.copy(
            status = if (confirmed) SpendJournal.STATUS_CONFIRMED else SpendJournal.STATUS_NEEDS_REVIEW,
            error = if (confirmed) null
            else "tx ${short(submitted.txHash)} belum terlihat on-chain setelah $VERIFY_MAX_TRIES polling",
            updatedAtMs = System.currentTimeMillis(),
        )
        journal.update(entry)
        return if (confirmed) {
            LogHub.ok("TX #${entry.id}: CONFIRMED tx=${short(entry.txHash)}")
            outcome(true, "Spend terverifikasi on-chain", entry)
        } else {
            LogHub.warn("TX #${entry.id}: NEEDS_REVIEW — tx ${short(entry.txHash)} tak terverifikasi")
            outcome(false, "Spend submitted tapi belum terverifikasi — perlu review", entry)
        }
    }

    // ================= Retry & verify publik =================

    /**
     * Ulangi satu entri. GUARD ANTI DOUBLE-SPEND (v1.8.1):
     *  - confirmed → no-op.
     *  - entri PUNYA txHash (submitted / needs_review, termasuk failed yang
     *    masih menyimpan tx lama) → JANGAN re-spend: tx memakai era IMMORTAL
     *    (0x00 — tidak pernah kedaluwarsa di chain) dan bisa mendarat kapan
     *    saja; kirim tx baru = membayar jumlah itu DUA KALI. Verifikasi
     *    ulang on-chain saja; bila belum terlihat → tetap needs_review.
     *  - entri TANPA txHash (pending / failed — tak pernah ada tx tersubmit)
     *    → aman di-re-spend. Status dibaca ULANG di dalam mutex: bila operasi
     *    lain sudah submit sementara kita menunggu lock → batal (guard sama).
     */
    suspend fun retryEntry(id: Long): RecoveryOutcome? {
        val old = journal.byId(id) ?: return null
        if (old.status == SpendJournal.STATUS_CONFIRMED) {
            return outcome(true, "Entri #${id} sudah confirmed", old)
        }
        if (old.txHash != null) {
            LogHub.warn("TX #${old.id}: punya tx ${short(old.txHash)} — hanya verifikasi ulang (anti double-spend)")
            val r = verifyEntry(id) ?: return null
            if (r.ok) return r
            val msg = "Entri #${id} TIDAK di-re-spend (anti double-spend) — tx ${short(old.txHash)} " +
                "sudah pernah dikirim (era immortal, bisa mendarat kapan saja): ${r.message}"
            LogHub.warn("TX #${old.id}: $msg")
            return outcome(false, msg, r.entry)
        }
        beginOp()
        var target = old
        try {
            return opMutex.withLock {
                // Baca ulang DI DALAM mutex: operasi lain (spendWithRecovery /
                // retry paralel) mungkin sudah submit saat kita menunggu lock.
                val fresh = journal.byId(id)
                    ?: return@withLock outcome(false, "Entri #${id} hilang dari jurnal", old)
                target = fresh
                if (fresh.status == SpendJournal.STATUS_CONFIRMED) {
                    return@withLock outcome(true, "Entri #${id} sudah confirmed", fresh)
                }
                if (fresh.txHash != null) {
                    return@withLock outcome(
                        false,
                        "Entri #${id} sudah memiliki tx ${short(fresh.txHash)} saat lock diperoleh — dibatalkan (anti double-spend)",
                        fresh,
                    )
                }
                val reset = fresh.copy(
                    status = SpendJournal.STATUS_PENDING,
                    error = null,
                    txHash = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                journal.update(reset)
                target = reset
                spendLocked(reset, expectedAfter = null)
            }
        } catch (e: StopRequestedException) {
            return stopOutcome(target, "Retry dihentikan user — entri kembali pending")
        } finally {
            pushState(busy = false)
        }
    }

    /**
     * Entri jurnal yang perlu tindak lanjut (failed / needs_review /
     * submitted stale) — versi publik untuk ManualTaskOrchestrator.recoveryTask
     * (grouping per walletId utk rotasi antar-grup; v1.11).
     */
    suspend fun needsAttention(): List<SpendEntry> = journal.loadNeedsAttention()

    /** Retry semua entri perlu-perhatian (maks [max]); return jumlah sukses.
     *  Batal kooperatif saat user minta stop (entri tersisa dibiarkan).
     *  [onEachEntry] (v1.11): dipanggil per entri dengan (id, status akhir)
     *  — dipakai orchestrator/pane untuk progress per entri. */
    suspend fun retryAllPending(
        max: Int = 5,
        onEachEntry: suspend (Long, String) -> Unit = { _, _ -> },
    ): Int {
        val targets = journal.loadNeedsAttention().take(max)
        if (targets.isEmpty()) return 0
        LogHub.info("recovery: proses ${targets.size} entri perlu-perhatian (gagal → jalankan ulang, sudah ada tx → verifikasi)")
        beginOp()
        var ok = 0
        try {
            for (t in targets) {
                checkStop()
                try {
                    val r = retryEntry(t.id)
                    if (r != null && r.ok) ok++
                    onEachEntry(t.id, r?.entry?.status ?: "missing")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: StopRequestedException) {
                    throw e
                } catch (e: Exception) {
                    LogHub.fail("recovery retry #${t.id}: ${e.message}")
                }
            }
            pushState(lastOutcome = "retryAllPending: $ok/${targets.size} sukses")
        } catch (e: StopRequestedException) {
            pushState(lastOutcome = "retryAllPending dihentikan user — $ok sukses sebelum stop")
        } finally {
            pushState(busy = false)
        }
        return ok
    }

    /**
     * Verifikasi ulang satu entri yang punya tx on-chain (submitted /
     * needs_review / failed-yang-masih-punya-tx). Confirmed → no-op; tanpa
     * txHash → tidak ada yang bisa diverifikasi. Heuristik: saldo tujuan
     * >= jumlah (expectedAfter historis tidak diketahui dari jurnal).
     */
    suspend fun verifyEntry(id: Long): RecoveryOutcome? {
        val e = journal.byId(id) ?: return null
        if (e.status == SpendJournal.STATUS_CONFIRMED) {
            return outcome(true, "Entri #${id} sudah confirmed", e)
        }
        if (e.txHash == null) {
            return outcome(false, "Entri #${id} tidak ada tx untuk diverifikasi (status ${e.status})", e)
        }
        // v1.10: verifikasi read-only boleh direct bila proxy tak tersedia;
        // bila tersedia, pakai proxy pertama aktivitas RECOVERY (egress konsisten).
        val verifyProxy: com.flop.airdrop.network.ProxySpec? = try {
            coordinator?.specOrNull(ProxyActivityRECOVERY, 0)
        } catch (ex: com.flop.airdrop.network.ProxyUnavailableException) {
            null
        }
        return verifyAndFinalize(e, expectedAfter = 0.0, proxy = verifyProxy)
    }

    // ================= helpers =================

    /** Delay interruptible: keluar lebih awal bila stop diminta (v1.5). */
    private suspend fun waitInterruptible(ms: Long) {
        var remaining = ms
        while (remaining > 0 && !stopFlag.get()) {
            val step = minOf(250L, remaining)
            delay(step)
            remaining -= step
        }
    }

    /** Finalisasi entri saat operasi dibatalkan user: kembali pending. */
    private suspend fun stopOutcome(entry: SpendEntry, msg: String): RecoveryOutcome {
        val stopped = entry.copy(
            status = SpendJournal.STATUS_PENDING,
            updatedAtMs = System.currentTimeMillis(),
        )
        journal.update(stopped)
        return outcome(false, msg, stopped)
    }

    private suspend fun outcome(ok: Boolean, msg: String, entry: SpendEntry): RecoveryOutcome {
        pushState(lastOutcome = msg)
        return RecoveryOutcome(ok, msg, entry)
    }

    /** Push state tanpa suspend-context (dipakai requestStop dari UI thread). */
    private fun pushStateAsync(busy: Boolean? = null, lastOutcome: String? = null) {
        val cur = _state.value
        _state.value = RecoveryUiState(
            busy = busy ?: cur.busy,
            lastOutcome = lastOutcome ?: cur.lastOutcome,
            needsAttention = cur.needsAttention,
            stopRequested = stopFlag.get(),
        )
    }

    private suspend fun pushState(busy: Boolean? = null, lastOutcome: String? = null) {
        val cur = _state.value
        _state.value = RecoveryUiState(
            busy = busy ?: cur.busy,
            lastOutcome = lastOutcome ?: cur.lastOutcome,
            needsAttention = journal.loadNeedsAttention().size,
            stopRequested = stopFlag.get(),
        )
    }

    private fun short(s: String?): String =
        s?.let { if (it.length > 12) "${it.take(6)}…${it.takeLast(4)}" else it } ?: "?"
}
