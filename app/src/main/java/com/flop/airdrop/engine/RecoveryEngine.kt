package com.flop.airdrop.engine

import com.flop.airdrop.crypto.KeyPairFlop
import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.SpendEntry
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.Wallet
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
    )

    private val _state = MutableStateFlow(RecoveryUiState())
    val state: MutableStateFlow<RecoveryUiState> = _state

    /** Mutex operasi: satu spend/retry pada satu waktu (hindari nonce race). */
    private val opMutex = Mutex()

    private val keyring = Sr25519Keyring()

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
        pushState(busy = true)
        try {
            return opMutex.withLock { spendLocked(entry, expectedAfter = null) }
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

            val res = try {
                transfer.spend(pair.first, entry.dest, entry.amountFlop) { w -> pairOf(w, pair) }
            } catch (e: CancellationException) {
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
                return verifyAndFinalize(entry, res.balanceAfter)
            }

            // gagal submit — klasifikasi transient vs permanen
            val err = res.error ?: "?"
            val transient = isTransientMessage(err)
            LogHub.net("TX #${entry.id}: gagal (attempt ${entry.attempts}/$MAX_ATTEMPTS): $err")
            if (transient && entry.attempts < MAX_ATTEMPTS) {
                LogHub.busy("TX #${entry.id}: error transient — retry dalam ${retryDelayMs}ms")
                delay(retryDelayMs)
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
    private suspend fun verifyAndFinalize(submitted: SpendEntry, expectedAfter: Double): RecoveryOutcome {
        var confirmed = false
        for (i in 1..VERIFY_MAX_TRIES) {
            delay(VERIFY_INTERVAL_MS)
            val src = transfer.liveBalanceFlop(submitted.address)
            if (expectedAfter > 0.0 && src <= expectedAfter + submitted.amountFlop * 0.01) {
                confirmed = true; break
            }
            val destBal = transfer.liveBalanceFlop(submitted.dest)
            if (destBal >= submitted.amountFlop * 0.999) {
                confirmed = true; break
            }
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
     * Ulang satu entri: status di-reset ke pending (entri sama dipakai lagi,
     * history attempts bertambah) lalu jalankan spendLocked penuh.
     */
    suspend fun retryEntry(id: Long): RecoveryOutcome? {
        val old = journal.byId(id) ?: return null
        if (old.status == SpendJournal.STATUS_CONFIRMED) {
            return outcome(true, "Entri #${id} sudah confirmed", old)
        }
        val reset = old.copy(
            status = SpendJournal.STATUS_PENDING,
            error = null,
            updatedAtMs = System.currentTimeMillis(),
        )
        journal.update(reset)
        pushState(busy = true)
        try {
            return opMutex.withLock { spendLocked(reset, expectedAfter = null) }
        } finally {
            pushState(busy = false)
        }
    }

    /** Retry semua entri perlu-perhatian (maks [max]); return jumlah sukses. */
    suspend fun retryAllPending(max: Int = 5): Int {
        val targets = journal.loadNeedsAttention().take(max)
        if (targets.isEmpty()) return 0
        LogHub.info("recovery: retry ${targets.size} entri jurnal")
        var ok = 0
        for (t in targets) {
            try {
                val r = retryEntry(t.id)
                if (r != null && r.ok) ok++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogHub.fail("recovery retry #${t.id}: ${e.message}")
            }
        }
        pushState(lastOutcome = "retryAllPending: $ok/${targets.size} sukses")
        return ok
    }

    /** Verifikasi ulang manual satu entri submitted/needs_review. */
    suspend fun verifyEntry(id: Long): RecoveryOutcome? {
        val e = journal.byId(id) ?: return null
        if (e.status != SpendJournal.STATUS_SUBMITTED && e.status != SpendJournal.STATUS_NEEDS_REVIEW) {
            return outcome(e.status == SpendJournal.STATUS_CONFIRMED, "Entri #${id} status ${e.status}", e)
        }
        // verifikasi ulang: expected = saldo sekarang tidak diketahui historisnya —
        // pakai heuristik saldo tujuan saja (amount penuh diterima).
        return verifyAndFinalize(e, expectedAfter = 0.0)
    }

    // ================= helpers =================

    private suspend fun outcome(ok: Boolean, msg: String, entry: SpendEntry): RecoveryOutcome {
        pushState(lastOutcome = msg)
        return RecoveryOutcome(ok, msg, entry)
    }

    private suspend fun pushState(busy: Boolean? = null, lastOutcome: String? = null) {
        val cur = _state.value
        _state.value = RecoveryUiState(
            busy = busy ?: cur.busy,
            lastOutcome = lastOutcome ?: cur.lastOutcome,
            needsAttention = journal.loadNeedsAttention().size,
        )
    }

    private fun short(s: String?): String =
        s?.let { if (it.length > 12) "${it.take(6)}…${it.takeLast(4)}" else it } ?: "?"
}
