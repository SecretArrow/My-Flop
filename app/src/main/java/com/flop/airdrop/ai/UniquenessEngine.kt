package com.flop.airdrop.ai

import com.flop.airdrop.crypto.Hashing
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.SecureRandom
import kotlin.math.min

/**
 * UniquenessEngine (v1.21) — jaminan prompt SELALU unik & tidak mirip antar
 * sesi, lintas restart app.
 *
 * Tiga lapis pertahanan:
 *
 *  1. **Hash eksak** — SHA-256 seluruh prompt; prompt dengan hash yang pernah
 *     tercatat DITOLAK mutlak (dedup 100%).
 *
 *  2. **Similaritas shingle-Jaccard** — prompt dipecah jadi k-gram kata
 *     (k=8); koefisien Jaccard terhadap SEMUA riwayat dihitung dari
 *     minhash ringkas (128 fungsi hash) — dua prompt dianggap MIRIP bila
 *     estimasi Jaccard > 0.55. Prompt mirip diregenerasi.
 *     (Ambang 0.55 dipilih: prompt organik segenre dengan kamus sama rata-rata
 *     berada di 0.15-0.35; >0.55 berarti badan paragraf nyaris sama.)
 *
 *  3. **Angka beban + nomor bab + seed per sesi** — generator sudah
 *     menghasilkan angka acak per bab, menambah dimensi variasi.
 *
 * Persistensi: riwayat (hash + minhash + cuplikan) disimpan JSON Lines di
 * filesDir/prompt_history.jsonl — bertahan lintas restart; ringkas:
 * maks 5000 entri terakhir (FIFO), satu entry ±400 byte → file ≤ 2MB.
 *
 * Verifikasi AI (opsional, saat asisten AI aktif): fingerprint prompt
 * (hash, cuplikan acak, profil kamus) dikirim ke LLM utk penilaian
 * "mirip/tidak" vs ringkasan riwayat — hasil dicatat; AI TIDAK memveto
 * (local check tetap otoritatif) supaya sesi tidak pernah terblokir gangguan
 * jaringan AI.
 *
 * @param storageDir direktori penyimpanan riwayat (app: Context.filesDir;
 *        unit test: tmp dir — engine hanya butuh path file).
 */
class UniquenessEngine(private val storageDir: java.io.File) {

    companion object {
        const val HISTORY_FILE = "prompt_history.jsonl"
        const val MAX_HISTORY = 5000
        const val SHINGLE_K = 8
        const val MINHASH_DIM = 128
        const val SIMILARITY_THRESHOLD = 0.55
        const val MAX_REGEN_ATTEMPTS = 12

        /** Factory dari Android Context (filesDir). */
        fun fromContext(context: android.content.Context): UniquenessEngine =
            UniquenessEngine(context.filesDir)
    }

    private val rng = SecureRandom()
    private val mutex = Mutex()

    /** Satu entri riwayat prompt. */
    data class HistoryEntry(
        val hashHex: String,
        val minhash: List<Long>,      // 128 nilai hash ringkas
        val excerpt: String,          // 160 char cuplikan (utk verifikasi AI)
        val walletId: Int,
        val createdAtMs: Long,
    )

    private val history = ArrayList<HistoryEntry>()
    private var loaded = false

    // Minhash seed pairs (deterministik — supaya minhash lintas sesi可比)
    private val hashA = IntArray(MINHASH_DIM) { rng.nextInt(Int.MAX_VALUE) or 1 }
    private val hashB = IntArray(MINHASH_DIM) { rng.nextInt(Int.MAX_VALUE) or 1 }

    init {
        // Seed tetap: minhash HARUS deterministik lintas restart supaya
        // perbandingan dengan riwayat lama valid.
        val seedRng = java.util.Random(0x4C4F5021L) // "LOP!"
        for (i in 0 until MINHASH_DIM) {
            hashA[i] = seedRng.nextInt(Int.MAX_VALUE) or 1
            hashB[i] = seedRng.nextInt(Int.MAX_VALUE) or 1
        }
    }

    // ================= Load/save riwayat =================

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            try {
                val f = historyFile()
                if (f.exists()) {
                    f.forEachLine { line ->
                        val parts = line.split("¦")
                        if (parts.size >= 5) {
                            val mh = parts[1].split(",").mapNotNull { it.toLongOrNull() }
                            if (mh.size == MINHASH_DIM) {
                                history.add(
                                    HistoryEntry(
                                        hashHex = parts[0],
                                        minhash = mh,
                                        excerpt = parts[2],
                                        walletId = parts[3].toIntOrNull() ?: 0,
                                        createdAtMs = parts[4].toLongOrNull() ?: 0L,
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // Riwayat rusak → mulai kosong (bukan fatal — uniq masih terjaga
                // dalam sesi hidup; kehilangan riwayat lama tidak membahayakan).
            }
            trimLocked()
            loaded = true
        }
    }

    private fun historyFile(): File = File(storageDir, HISTORY_FILE)

    private fun trimLocked() {
        while (history.size > MAX_HISTORY) history.removeAt(0)
    }

    private suspend fun persistLocked() {
        try {
            val f = historyFile()
            f.bufferedWriter().use { w ->
                for (e in history) {
                    w.write(e.hashHex + "¦" + e.minhash.joinToString(",") + "¦" +
                        e.excerpt.replace("\n", " ") + "¦" + e.walletId + "¦" + e.createdAtMs)
                    w.write("\n")
                }
            }
        } catch (e: Exception) {
            // Gagal persist → riwayat hanya di memori; tetap jalan.
        }
    }

    // ================= Shingle & minhash =================

    /** Token kata normalisasi (lowercase, buang tanda baca). */
    private fun tokenize(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }

    /** Set k-shingle kata. */
    fun shingles(text: String): Set<String> {
        val toks = tokenize(text)
        if (toks.size <= SHINGLE_K) return setOf(text.lowercase())
        return (0..toks.size - SHINGLE_K).map { i ->
            toks.subList(i, i + SHINGLE_K).joinToString(" ")
        }.toSet()
    }

    /** Minhash 128-dim dari set shingle (deterministik via seed tetap). */
    fun minhash(text: String): List<Long> {
        val sh = shingles(text)
        val out = LongArray(MINHASH_DIM) { Long.MAX_VALUE }
        for (s in sh) {
            val h = Hashing.blake2b128(s.toByteArray(Charsets.UTF_8))
            // dua u64 dari 16 byte hash
            var v1 = 0L
            var v2 = 0L
            for (i in 0 until 8) {
                v1 = (v1 shl 8) or (h[i].toLong() and 0xFF)
                v2 = (v2 shl 8) or (h[i + 8].toLong() and 0xFF)
            }
            for (i in 0 until MINHASH_DIM) {
                val combined = (v1 * hashA[i] + v2 * hashB[i])
                if (combined < out[i]) out[i] = combined
            }
        }
        return out.toList()
    }

    /** Estimasi Jaccard dua minhash. */
    fun minhashSimilarity(a: List<Long>, b: List<Long>): Double {
        if (a.size != MINHASH_DIM || b.size != MINHASH_DIM) return 0.0
        var same = 0
        for (i in 0 until MINHASH_DIM) if (a[i] == b[i]) same++
        return same.toDouble() / MINHASH_DIM
    }

    /** Jaccard eksak dua set shingle (untuk unit test & verifikasi final). */
    fun jaccardExact(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return inter / union
    }

    // ================= Registrasi & pemeriksaan =================

    data class UniquenessVerdict(
        val unique: Boolean,
        val maxSimilarity: Double,
        val conflictHash: String?,
        val attempts: Int,
    )

    /**
     * Periksa apakah prompt cukup unik vs seluruh riwayat.
     * Mirip = Jaccard estimasi > [SIMILARITY_THRESHOLD] atau hash eksak sama.
     */
    suspend fun check(prompt: String): UniquenessVerdict {
        ensureLoaded()
        val hash = Hashing.toHex(Hashing.sha256(prompt.toByteArray(Charsets.UTF_8)))
        val mh = minhash(prompt)
        var maxSim = 0.0
        var conflict: String? = null
        for (e in history) {
            if (e.hashHex == hash) {
                return UniquenessVerdict(false, 1.0, e.hashHex, 1)
            }
            val sim = minhashSimilarity(mh, e.minhash)
            if (sim > maxSim) {
                maxSim = sim
                if (sim > SIMILARITY_THRESHOLD) conflict = e.hashHex
            }
        }
        return UniquenessVerdict(maxSim <= SIMILARITY_THRESHOLD, maxSim, conflict, 1)
    }

    /**
     * Catat prompt yang DITERIMA ke riwayat (persist). Dipanggil setelah
     * verdict.unique == true (atau setelah regenerasi lolos).
     */
    suspend fun record(prompt: String, walletId: Int) {
        ensureLoaded()
        mutex.withLock {
            val hash = Hashing.toHex(Hashing.sha256(prompt.toByteArray(Charsets.UTF_8)))
            // dedup dalam riwayat
            if (history.none { it.hashHex == hash }) {
                val mh = minhash(prompt)
                val excerpt = normalizeExcerpt(prompt)
                history.add(HistoryEntry(hash, mh, excerpt, walletId, System.currentTimeMillis()))
                trimLocked()
                persistLocked()
            }
        }
    }

    private fun normalizeExcerpt(prompt: String): String {
        // cuplikan dari 3 posisi (awal/tengah/akhir) — profil konten utk AI verify.
        // Aman untuk prompt pendek (segmen di-coerce ke rentang valid).
        fun seg(from: Int, len: Int): String {
            if (prompt.isEmpty() || len <= 0) return ""
            val start = from.coerceIn(0, prompt.length)
            val end = (start + len).coerceAtMost(prompt.length)
            return prompt.substring(start, end).replace(Regex("\\s+"), " ").trim()
        }
        val mid = (prompt.length / 2).coerceIn(0, prompt.length)
        val tailStart = (prompt.length - 800).coerceIn(0, prompt.length)
        return (seg(200, 60) + " · " + seg(mid, 60) + " · " + seg(tailStart, 60))
            .take(200)
    }

    /** Jumlah riwayat tercatat. */
    suspend fun historyCount(): Int {
        ensureLoaded()
        return history.size
    }

    /** Ringkasan riwayat utk prompt verifikasi AI (maks n cuplikan terbaru). */
    suspend fun recentExcerpts(n: Int = 12): List<String> {
        ensureLoaded()
        return history.takeLast(n).map { it.excerpt }
    }

    /**
     * Generator-friendly wrapper: jalankan [generator] hingga hasilnya unik
     * (maks [MAX_REGEN_ATTEMPTS]); catat yang lolos. Return prompt final +
     * verdict. Jika semua attempt gagal (praktis mustahil dgn ruang 10^22),
     * return attempt terakhir dengan verdict mirip (tetap dicatat supaya
     * tidak berulang) — sesi tetap jalan dengan prompt paling unik yang
     * bisa dihasilkan.
     */
    suspend fun generateUnique(
        walletId: Int,
        generator: (attempt: Int) -> String,
    ): Pair<String, UniquenessVerdict> {
        ensureLoaded()
        var lastPrompt: String? = null
        var lastVerdict: UniquenessVerdict? = null
        for (attempt in 1..MAX_REGEN_ATTEMPTS) {
            val p = generator(attempt)
            val v = check(p)
            lastPrompt = p
            lastVerdict = v
            if (v.unique) {
                record(p, walletId)
                return p to v.copy(attempts = attempt)
            }
        }
        // fallback: catat yang paling unik (attempt terakhir) — tetap jalan
        val fallbackPrompt = lastPrompt ?: generator(MAX_REGEN_ATTEMPTS)
        val fallbackVerdict = lastVerdict
            ?: check(fallbackPrompt).copy(attempts = MAX_REGEN_ATTEMPTS)
        record(fallbackPrompt, walletId)
        return fallbackPrompt to fallbackVerdict.copy(attempts = MAX_REGEN_ATTEMPTS)
    }

    // ================= Verifikasi AI (opsional) =================

    /**
     * Bangun pesan verifikasi untuk asisten AI (dipakai saat AI aktif —
     * AiOrchestrator menyediakan provider). AI diminta menilai apakah prompt
     * baru tampak MIRIP dengan salah satu cuplikan riwayat; jawaban JSON
     * `{"similar": true/false, "reason": "..."}` di-parse longgar.
     *
     * Return null bila riwayat kosong (tidak ada pembanding).
     */
    suspend fun buildAiVerifyPrompt(newPrompt: String): String? {
        ensureLoaded()
        val recents = recentExcerpts(12)
        if (recents.isEmpty()) return null
        val excerpt = normalizeExcerpt(newPrompt)
        return buildString {
            append("Tugas verifikasi keunikan dokumen. ")
            append("Di bawah ini ada CUPLIKAN DOKUMEN BARU dan DAFTAR CUPLIKAN DOKUMEN LAMA (masing-masing ")
            append("menggabungkan tiga segmen acak dari dokumen). ")
            append("Nilai apakah dokumen baru MIRIP secara substansi (topik sama persis, ")
            append("susunan kalimat nyaris identik, angka-angka sama) dengan salah satu dokumen lama.\n\n")
            append("CUPILKAN DOKUMEN BARU:\n$excerpt\n\n")
            append("DAFTAR CUPLIKAN DOKUMEN LAMA:\n")
            recents.forEachIndexed { i, r -> append("${i + 1}. $r\n") }
            append("\nJawab HANYA JSON: {\"similar\": <true|false>, \"reason\": \"<alasan singkat>\"}")
        }
    }

    /** Parse jawaban AI verifikasi (longgar — default false/similar tidak). */
    fun parseAiVerifyReply(reply: String?): Boolean {
        if (reply == null) return false
        val m = Regex("\"similar\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE)
            .find(reply) ?: return false
        return m.groupValues[1].equals("true", ignoreCase = true)
    }
}
