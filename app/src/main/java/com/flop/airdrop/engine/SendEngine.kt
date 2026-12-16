package com.flop.airdrop.engine

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.network.FlopNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SendEngine (v1.17) — orkestrator "Kirim FLOP" massal (pane Send + aksi AI
 * send_flop_batch). Tiga mode:
 *  - ALL_TO_ONE      : semua wallet → SATU alamat tujuan.
 *  - BATCH_20_TO_LIST: wallet di-chunk 20; chunk k → penerima
 *    recipients[k % recipients.size] (round-robin antar chunk).
 *  - ONE_TO_MANY     : wallet AKTIF (wallet pertama daftar eligible) →
 *    SETIAP penerima di daftar (max saldo dibagi rata).
 *
 * Perhitungan jumlah (maxSaldo):
 *  amount = saldoLive - fee - KEEP_ALIVE_RESERVE_FLOP; <= 0 → wallet
 *  di-SKIP dengan alasan (bukan abort — batch lanjut ke wallet berikut).
 *  Fee diestimasi SEKALI di awal (feeAuto → TransferEngine.estimateFeeFlop
 *  live; gagal/feeAuto off → FALLBACK_FEE_FLOP konservatif).
 *
 * Eksekusi serial per tx via [TransferEngine.spend] (proxy = null — jalur
 * direct; jurnal recovery tetap diurus jalur belanja manual, kirim massal
 * ini sadar-sendiri). Progress dipublikasikan via [progress]
 * (MutableStateFlow, pola ManualTaskOrchestrator); stop kooperatif via
 * [requestStop] (pola ManualOps.stopFlag) — berhenti ANTAR tx, hasil parsial
 * tetap dikembalikan.
 *
 * Alamat tujuan invalid → item error (planSpend menolak SS58) lalu lanjut
 * item berikutnya — batch TIDAK di-abort.
 *
 * Konstruktor tanpa Context Android supaya bisa diuji JVM (mockk).
 */
class SendEngine(
    private val settings: AppSettings,
    private val store: JsonStore,
    private val network: FlopNetwork,
    private val transfer: TransferEngine,
    private val walletManager: WalletManager,
    /** v1.17: lease koordinasi network (null = test lama tanpa lease). */
    private val lease: NetworkLease? = null,
    private val scope: CoroutineScope,
) {

    enum class SendMode { ALL_TO_ONE, BATCH_20_TO_LIST, ONE_TO_MANY }

    /** Spec satu operasi kirim massal (dari pane Send / aksi AI). */
    data class SendSpec(
        val mode: SendMode,
        /** ALL_TO_ONE: alamat tujuan tunggal. */
        val destAddress: String? = null,
        /** BATCH_20_TO_LIST / ONE_TO_MANY: daftar penerima. */
        val recipients: List<String> = emptyList(),
        /** Jumlah tetap per tx — wajib bila bukan maxSaldo. */
        val amountFlop: Double? = null,
        /** true = kirim saldo maksimal (dikurangi fee + reserve). */
        val maxSaldo: Boolean = false,
        /** true = estimasi fee live sekali di awal; false = pakai fallback. */
        val feeAuto: Boolean = true,
    )

    /** Hasil SATU tx (atau skip) — baris daftar hasil di pane Send. */
    data class SendItemResult(
        val walletId: Int,
        val address: String,
        val dest: String,
        val amountFlop: Double? = null,
        val ok: Boolean = false,
        val txHash: String? = null,
        val error: String? = null,
        /** true = wallet dilewati (saldo tipis setelah fee+reserve) — bukan gagal kirim. */
        val skipped: Boolean = false,
    )

    /** Snapshot progres live (dipublikasikan tiap perubahan maknawi). */
    data class SendProgress(
        val total: Int = 0,
        val done: Int = 0,
        val currentIndex: Int = 0,
        val currentAddress: String? = null,
        val statusLine: String = "",
        val results: List<SendItemResult> = emptyList(),
    )

    /** Ringkasan akhir satu runSend (untuk UI banner + aksi AI). */
    data class SendSummary(
        val okCount: Int = 0,
        val failCount: Int = 0,
        val skipCount: Int = 0,
        val totalSentFlop: Double = 0.0,
        val stopped: Boolean = false,
        /** Fee yang DIPAKAI untuk perhitungan maxSaldo (null = mode fixed amount). */
        val feeEstimateFlop: Double? = null,
        val firstTxHash: String? = null,
        val firstError: String? = null,
        /** Error level-spec (validasi gagal — tidak ada tx yang dikirim). */
        val error: String? = null,
        val results: List<SendItemResult> = emptyList(),
    ) {
        val processedCount: Int get() = okCount + failCount
    }

    companion object {
        /** Cadangan keep-alive (ED) yang tetap tinggal di wallet sumber. */
        const val KEEP_ALIVE_RESERVE_FLOP = 0.001

        /** Fee cadangan bila estimasi live gagal / feeAuto off. */
        const val FALLBACK_FEE_FLOP = 0.0001

        /** Ukuran chunk mode BATCH_20_TO_LIST. */
        const val CHUNK_SIZE = 20
    }

    private val _progress = MutableStateFlow(SendProgress())
    val progress: StateFlow<SendProgress> = _progress.asStateFlow()

    /** v1.17: stop kooperatif — diperiksa ANTAR tx (pola ManualOps.stopFlag). */
    private val stopFlag = AtomicBoolean(false)

    /** Minta stop batch yang sedang berjalan — hasil parsial tetap dikembalikan. */
    fun requestStop() {
        stopFlag.set(true)
        LogHub.warn("send: STOP diminta user — batch berhenti di titik aman berikutnya")
    }

    /**
     * Validasi level-spec: null = lolos, non-null = pesan error (tidak ada tx
     * dikirim; summary.error dipakai UI/AI). amount wajib utk mode non-maxSaldo.
     */
    private fun validateSpec(spec: SendSpec, wallets: List<Wallet>): String? {
        if (wallets.isEmpty()) return "tidak ada wallet eligible (cek mode akun / daftar wallet)"
        val amount = spec.amountFlop
        when (spec.mode) {
            SendMode.ALL_TO_ONE -> {
                if (spec.destAddress.isNullOrBlank()) return "alamat tujuan kosong (mode all_to_one)"
                if (!spec.maxSaldo && (amount == null || amount <= 0.0)) {
                    return "jumlah FLOP wajib > 0 untuk mode all_to_one tanpa max saldo"
                }
            }
            SendMode.BATCH_20_TO_LIST -> {
                if (spec.recipients.isEmpty()) return "daftar penerima kosong (mode batch_20_to_list)"
                if (!spec.maxSaldo && (amount == null || amount <= 0.0)) {
                    return "jumlah FLOP wajib > 0 untuk mode batch_20_to_list tanpa max saldo"
                }
            }
            SendMode.ONE_TO_MANY -> {
                if (spec.recipients.isEmpty()) return "daftar penerima kosong (mode one_to_many)"
                if (!spec.maxSaldo && (amount == null || amount <= 0.0)) {
                    return "jumlah FLOP wajib > 0 untuk mode one_to_many tanpa max saldo"
                }
            }
        }
        return null
    }

    /**
     * Estimasi fee SEKALI di awal run (feeAuto) — dipakai untuk perhitungan
     * maxSaldo semua wallet. Gagal / feeAuto off → fallback konservatif.
     */
    private suspend fun resolveFeeFlop(spec: SendSpec, wallets: List<Wallet>): Double {
        if (!spec.feeAuto) return FALLBACK_FEE_FLOP
        val sampleDest = when (spec.mode) {
            SendMode.ALL_TO_ONE -> spec.destAddress ?: wallets.first().address
            else -> spec.recipients.first()
        }
        val sampleAmount = spec.amountFlop ?: 1.0
        val live = transfer.estimateFeeFlop(sampleDest, sampleAmount, wallets.first().address)
        return live ?: FALLBACK_FEE_FLOP
    }

    /** Satu item rencana: wallet sumber + tujuan (jumlah dihitung saat eksekusi). */
    private data class SendItem(val wallet: Wallet, val dest: String)

    /**
     * Jalankan batch kirim. Serial per tx; alamat invalid / saldo kurang →
     * item gagal/skip lalu LANJUT item berikutnya; stopFlag diperiksa antar
     * tx. Semua hasil dikumpulkan di [SendSummary] + progress live.
     */
    suspend fun runSend(spec: SendSpec, wallets: List<Wallet>): SendSummary {
        stopFlag.set(false)
        val validationError = validateSpec(spec, wallets)
        if (validationError != null) {
            LogHub.fail("send: spec invalid — $validationError")
            _progress.value = SendProgress(statusLine = "GAGAL: $validationError")
            return SendSummary(error = validationError)
        }
        val all = wallets

        // Fee dipakai hanya untuk perhitungan maxSaldo — tetap dilaporkan.
        val feeFlop: Double? = if (spec.maxSaldo) resolveFeeFlop(spec, all) else null

        // Susun daftar item (wallet, dest) per mode.
        val items: List<SendItem> = when (spec.mode) {
            SendMode.ALL_TO_ONE -> {
                val dest = spec.destAddress!!.trim()
                all.map { w -> SendItem(w, dest) }
            }
            SendMode.BATCH_20_TO_LIST -> {
                // chunk k → penerima recipients[k % recipients.size].
                val dests = spec.recipients.map { it.trim() }
                all.chunked(CHUNK_SIZE).flatMapIndexed { k, chunk ->
                    val dest = dests[k % dests.size]
                    chunk.map { w -> SendItem(w, dest) }
                }
            }
            SendMode.ONE_TO_MANY -> {
                // wallet AKTIF = wallet pertama daftar eligible (manual →
                // AccountMode.select sudah kembalikan wallet aktif itu).
                val active = all.first()
                spec.recipients.map { r -> SendItem(active, r.trim()) }
            }
        }

        // ONE_TO_MANY + maxSaldo: jumlah per penerima dihitung SEKALI dari
        // saldo wallet aktif (dibagi rata setelah fee*N + reserve).
        var oneToManyMaxAmount: Double? = null
        if (spec.mode == SendMode.ONE_TO_MANY && spec.maxSaldo) {
            val live = transfer.liveBalanceFlop(all.first().address)
            val n = items.size.coerceAtLeast(1)
            oneToManyMaxAmount = (live - (feeFlop ?: 0.0) * n - KEEP_ALIVE_RESERVE_FLOP) / n
        }

        _progress.value = SendProgress(
            total = items.size,
            statusLine = if (feeFlop != null) {
                "Fee ≈ %.6f FLOP/tx — mulai kirim %d tx".format(feeFlop, items.size)
            } else {
                "Mulai kirim %d tx".format(items.size)
            },
        )

        val results = mutableListOf<SendItemResult>()
        var stopped = false
        for ((idx, item) in items.withIndex()) {
            if (stopFlag.get()) { stopped = true; break }

            // Jumlah per item: fixed, atau maxSaldo per wallet (saldo live).
            val amount: Double? = if (!spec.maxSaldo) {
                spec.amountFlop
            } else if (spec.mode == SendMode.ONE_TO_MANY) {
                oneToManyMaxAmount
            } else {
                val live = transfer.liveBalanceFlop(item.wallet.address)
                live - (feeFlop ?: 0.0) - KEEP_ALIVE_RESERVE_FLOP
            }

            if (amount != null && amount <= 0.0) {
                // Saldo tipis setelah fee + reserve → SKIP jujur, lanjut item berikutnya.
                val r = SendItemResult(
                    walletId = item.wallet.id,
                    address = item.wallet.address,
                    dest = item.dest,
                    amountFlop = null,
                    ok = false,
                    error = "dilewati: saldo terlalu kecil setelah fee + reserve 0.001",
                    skipped = true,
                )
                results.add(r)
                LogHub.warn("send: #${item.wallet.id} ${short(item.wallet.address)} dilewati (saldo tipis)")
                _progress.value = _progress.value.copy(
                    done = idx + 1,
                    currentIndex = idx,
                    currentAddress = item.wallet.address,
                    statusLine = "#${idx + 1}/${items.size} ${short(item.wallet.address)} dilewati (saldo tipis)",
                    results = results.toList(),
                )
                continue
            }

            _progress.value = _progress.value.copy(
                currentIndex = idx,
                currentAddress = item.wallet.address,
                statusLine = "#${idx + 1}/${items.size} ${short(item.wallet.address)} → ${short(item.dest)} " +
                    "(%.6f FLOP)".format(amount ?: 0.0),
            )

            // Eksekusi tx — spend menangkap error internal (validasi SS58,
            // saldo, rpc) sebagai TransferResult gagal; exception eksternal
            // di-net juga jadi item gagal (jangan matikan batch).
            val res = try {
                transfer.spend(item.wallet, item.dest, amount ?: 0.0, null) { w ->
                    walletManager.pairOf(w)
                }
            } catch (e: Exception) {
                TransferEngine.TransferResult(false, error = "exception: ${e.message ?: e.javaClass.simpleName}")
            }

            val r = SendItemResult(
                walletId = item.wallet.id,
                address = item.wallet.address,
                dest = item.dest,
                amountFlop = amount,
                ok = res.ok,
                txHash = res.txHash,
                error = res.error,
            )
            results.add(r)
            if (res.ok) {
                LogHub.ok(
                    "send: #${item.wallet.id} ${short(item.wallet.address)} → ${short(item.dest)} " +
                        "%.6f FLOP OK tx ${res.txHash?.take(10) ?: "?"}",
                )
            } else {
                LogHub.fail(
                    "send: #${item.wallet.id} ${short(item.wallet.address)} → ${short(item.dest)} gagal: ${res.error}",
                )
            }
            _progress.value = _progress.value.copy(
                done = idx + 1,
                results = results.toList(),
                statusLine = "#${idx + 1}/${items.size} " +
                    if (res.ok) "OK ${res.txHash?.take(10) ?: "?"}" else "gagal: ${res.error?.take(40) ?: "?"}",
            )
        }

        val okCount = results.count { it.ok }
        val skipCount = results.count { it.skipped }
        val failCount = results.count { !it.ok && !it.skipped }
        val totalSent = results.filter { it.ok }.sumOf { it.amountFlop ?: 0.0 }
        val stoppedNow = stopped || stopFlag.get()
        val summary = SendSummary(
            okCount = okCount,
            failCount = failCount,
            skipCount = skipCount,
            totalSentFlop = totalSent,
            stopped = stoppedNow,
            feeEstimateFlop = feeFlop,
            firstTxHash = results.firstOrNull { it.ok }?.txHash,
            firstError = results.firstOrNull { !it.ok && !it.skipped }?.error,
            results = results.toList(),
        )
        _progress.value = _progress.value.copy(
            statusLine = when {
                summary.error != null -> "GAGAL: ${summary.error}"
                stoppedNow -> "Dihentikan: $okCount/${items.size} sukses, $skipCount dilewati"
                else -> "Selesai: $okCount/${items.size} sukses, $skipCount dilewati, $failCount gagal"
            },
        )
        LogHub.log(
            if (okCount > 0) LogHub.Tag.OK else LogHub.Tag.FAIL,
            "send selesai: $okCount/${items.size} sukses ($skipCount skip, $failCount gagal), total %.6f FLOP".format(totalSent),
        )
        return summary
    }

    private fun short(a: String): String =
        if (a.length > 14) "${a.take(8)}…${a.takeLast(4)}" else a
}
