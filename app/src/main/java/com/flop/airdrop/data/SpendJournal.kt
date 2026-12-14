package com.flop.airdrop.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

/**
 * Jurnal belanja (spend) — basis fitur RECOVERY v1.4.0.
 *
 * Setiap operasi belanja FLOP dicatat sebagai [SpendEntry] SEBELUM dieksekusi
 * (status "pending"), sehingga bila app crash / mati di tengah jalan, entri
 * tersebut bisa dideteksi dan diulang/diverifikasi saat startup berikutnya.
 *
 * Persistensi: file spend_journal.json di filesDir via pola JsonStore
 * (atomic write tmp + rename, backup .bak, Mutex untuk serialisasi akses).
 */
@Serializable
data class SpendEntry(
    val id: Long,
    val walletId: Int,
    val address: String,
    val dest: String,
    val amountFlop: Double,
    /** pending | submitted | confirmed | failed | needs_review */
    val status: String,
    val attempts: Int = 0,
    val txHash: String? = null,
    val error: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /**
     * v1.13 (permintaan R2): nonce akun pengirim pada saat submit — kunci
     * verifikasi deterministik on-chain (system_accountNextIndex > nilai ini
     * = tx benar-benar terkirim), pengganti heuristik saldo dest yang bisa
     * false-confirm. Null = entri lama pra-v1.13 (serialisasi backward-
     * compat: ignoreUnknownKeys lama + default null → file lama tetap load).
     */
    val nonceAtSubmit: Long? = null,
    /** v1.13 (permintaan R2): id run sesi/starter/refill pemilik entri —
     *  dipakai idempotency POST non-idempoten (beli ulang hanya bila run
     *  sama belum punya hasil). Null = entri pra-v1.13. */
    val runId: String? = null,
)

/**
 * Store jurnal spend — API:
 *  - [entries]: StateFlow daftar entri (reaktif untuk UI & service).
 *  - [load]: baca file ke memori (dipanggil sekali saat startup).
 *  - [append]: tambah entri baru (id auto-increment) + persist.
 *  - [update]: ganti entri (match by id) + persist.
 *  - [loadNeedsAttention]: entri yang perlu tindak lanjut — status failed,
 *    needs_review, atau submitted tapi tidak ada kabar > 10 menit.
 */
class SpendJournal(private val store: JsonStore) {

    companion object {
        const val FILE_NAME = "spend_journal.json"
        const val STATUS_PENDING = "pending"
        const val STATUS_SUBMITTED = "submitted"
        const val STATUS_CONFIRMED = "confirmed"
        const val STATUS_FAILED = "failed"
        const val STATUS_NEEDS_REVIEW = "needs_review"

        /** submitted lebih tua dari ini (ms) dianggap "perlu diperiksa ulang". */
        const val STALE_SUBMITTED_MS = 10 * 60 * 1000L

        /** Batas riwayat yang disimpan (jaga file kecil; entri lama dipangkas). */
        const val MAX_ENTRIES = 500
    }

    private val file: File get() = File(store.dir, FILE_NAME)
    private val serializer = ListSerializer(SpendEntry.serializer())
    private val mutex = Mutex()

    private val _entries = MutableStateFlow<List<SpendEntry>>(emptyList())
    val entries: MutableStateFlow<List<SpendEntry>> = _entries

    /** ID berikutnya (max+1 dari daftar saat ini; monotonik dalam satu proses). */
    private var nextId: Long = 1L

    /** Baca file jurnal ke memori. Aman dipanggil berkali-kali. */
    suspend fun load() = mutex.withLock {
        val list = store.load(file, serializer, emptyList())
        _entries.value = list
        nextId = (list.maxOfOrNull { it.id } ?: 0L) + 1L
    }

    /** Tambah entri baru dengan status awal (default pending) + persist atomik.
     *  v1.13: [nonceAtSubmit]/[runId] opsional (verifikasi on-chain + idempotency
     *  run — dibaca RecoveryEngine/AgentEngine R2; default null = perilaku lama). */
    suspend fun append(
        walletId: Int,
        address: String,
        dest: String,
        amountFlop: Double,
        status: String = STATUS_PENDING,
        attempts: Int = 0,
        txHash: String? = null,
        error: String? = null,
        nonceAtSubmit: Long? = null,
        runId: String? = null,
    ): SpendEntry = mutex.withLock {
        val now = System.currentTimeMillis()
        val e = SpendEntry(
            id = nextId++,
            walletId = walletId,
            address = address,
            dest = dest,
            amountFlop = amountFlop,
            status = status,
            attempts = attempts,
            txHash = txHash,
            error = error,
            createdAtMs = now,
            updatedAtMs = now,
            nonceAtSubmit = nonceAtSubmit,
            runId = runId,
        )
        val list = (_entries.value + e).takeLast(MAX_ENTRIES)
        persistLocked(list)
        _entries.value = list
        e
    }

    /** Ganti entri (match by id) dengan salinan baru + persist atomik. */
    suspend fun update(entry: SpendEntry) = mutex.withLock {
        val list = _entries.value.map { if (it.id == entry.id) entry else it }
        persistLocked(list)
        _entries.value = list
    }

    /** Entri perlu tindak lanjut: failed | needs_review | submitted stale >10 menit. */
    suspend fun loadNeedsAttention(): List<SpendEntry> {
        val now = System.currentTimeMillis()
        return _entries.value.filter { e ->
            e.status == STATUS_FAILED ||
                e.status == STATUS_NEEDS_REVIEW ||
                (e.status == STATUS_SUBMITTED && now - e.updatedAtMs > STALE_SUBMITTED_MS)
        }
    }

    /** Cari entri by id (null bila tidak ada). */
    suspend fun byId(id: Long): SpendEntry? = _entries.value.find { it.id == id }

    /** Tulis daftar ke file via pola atomic JsonStore (dipanggil dalam mutex). */
    private fun persistLocked(list: List<SpendEntry>) {
        try {
            store.save(file, serializer, list)
        } catch (_: Exception) {
            // jangan crash engine karena gagal tulis jurnal — entri tetap
            // hidup di memori (StateFlow) dan dicoba lagi pada update berikut.
        }
    }
}
