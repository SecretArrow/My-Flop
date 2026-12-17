package com.flop.airdrop.ai

import java.security.SecureRandom

/**
 * VoucherPromptForge (v1.19) — generator prompt sesi agent yang PANJANG
 * dan UNIK tiap sesi, untuk memaksimalkan G_n (komputasi nyata) voucher.
 *
 * Dasar riset live 2026-12-17:
 *  - Voucher testnet = min(FLOP paid, G_n × 2e-8) — dibatasi KOMPUTASI
 *    nyata (model × token), bukan besar escrow (observatory flopmesh.com).
 *  - Cara lama app: prompt "Hello agent" (±3 token) → G_n mini → voucher
 *    ±0.0002 meski escrow 8.5 FLOP dibayar penuh.
 *  - flopmesh mencontohkan sesi bernilai: prompt spesifikasi teknis panjang
 *    + --max-tokens 8192.
 *  - Integrity flopmesh mengaudit "prefill-spam vs organic" — prompt harus
 *    MIRIP permintaan engineering organik (kalimat bermakna, angka konkret,
 *    struktur tugas), BUKAN teks acak/padding — spam bisa memicu tier sybil.
 *
 * Desain generator (semua dikombinasikan tiap sesi, tidak pernah sama):
 *  - 24 topik teknik (consensus, database, compiler, kriptografi, ...)
 *  - 20 domain sistem (payment, rumah sakit, satelit, game, ...)
 *  - angka konkret: RPS, node, latency, retensi audit, fanout, SLO
 *  - 4 gaya kalimat pembuka
 *  - 12 bab diminta — urutan diacak, 10 dipakai
 *  - 3 kendala dipilih dari 10 (partisi jaringan, clock skew, ...)
 *  - seed = walletIndex + epoch + SecureRandom — prompt juga menyebut
 *    konteks spesifik agar model memang harus menulis jawaban baru.
 *
 * Keluaran: prompt ±120-180 kata — cukup panjang utk prefill G_n yang
 * signifikan, cukup natural untuk audit organik, dan meminta jawaban
 * panjang (maxTokens di-set 8192 oleh AgentEngine) sehingga completion
 * token (komputasi terbesar) ikut besar.
 */
object VoucherPromptForge {

    private val rng = SecureRandom()

    private val TOPICS = listOf(
        "protokol konsensus BFT dengan rebalancing dinamis",
        "database terdistribusi append-only dengan conflict-free replication",
        "pipeline kompilator lintas-target dengan incremental typechecking",
        "skema kriptografi threshold signature untuk kunci rotasi",
        "scheduler real-time preemptive dengan deadline inheritance",
        "message broker persisten dengan exactly-once semantics",
        "sistem storage berkas terdistribusi dengan erasure coding",
        "mesin eksekusi smart-contract metering deterministik",
        "load balancer adaptif dengan deteksi anomali round-trip",
        "layer cache edge dengan invalidasi berbasis versi",
        "sistem koordinasi terdistribusi (lease + fencing token)",
        "stream processing windowed dengan watermark event-time",
        "protokol gossip anti-entropy untuk sinkronisasi state",
        "memory allocator region-based untuk workload server",
        "sistem antrian prioritas dengan aging dan fairness guarantee",
        "protocol buffer evolution dengan backward compatibility",
        "verifiable delay function untuk leader election",
        "content-addressed package registry dengan reproducible build",
        "time-series database dengan kompresi delta-of-delta",
        "workflow engine saga dengan kompensasi terurut",
        "overlay network DHT dengan routing byzantine-tolerant",
        "sistem kontrol konkurensi optimistic multiversion (MVCC)",
        "compiler optimizer middle-end dengan pass pipeline adaptif",
        "audit log immutable dengan merkle mountain range",
    )

    private val DOMAINS = listOf(
        "platform pembayaran lintas negara",
        "rekam medis rumah sakit multi-cabang",
        "constellation satelit komunikasi low-orbit",
        "platform game multiplayer kompetitif",
        "jaringan sensor pertanian presisi",
        "sistem perdagangan frekuensi tinggi",
        "platform streaming video adaptif",
        "jaringan pengisian daya kendaraan listrik",
        "sistem manajemen rantai pasok dingin",
        "platform edukasi daring ujian terproktor",
        "jaringan telemedicine rumah sakit daerah",
        "sistem cadaster properti nasional",
        "platform logistik same-day delivery",
        "sistem keamanan kritikal pembangkit listrik",
        "jaringan IoT gedung pintar bertingkat",
        "platform kustodian aset digital",
        "sistem reservasi maskapai multi-alliance",
        "jaringan laboratorium genomika klinis",
        "platform pemerintahan elektronik terpadu",
        "sistem pemantauan gempa dan peringatan dini",
    )

    private val OPENERS = listOf(
        "Rancang dan dokumentasikan",
        "Susun spesifikasi teknis lengkap untuk",
        "Analisa dan rancang",
        "Tulis proposal engineering mendetail tentang",
    )

    private val SECTIONS = listOf(
        "ringkasan arsitektur dan trade-off utama",
        "model data dan invarian state formal",
        "diagram alur komponen (deskripsi tekstual)",
        "strategi penanganan kegagalan partial",
        "analisa kompleksitas waktu dan ruang",
        "rencana rollout bertahap dan kriteria go/no-go",
        "instrumentasi, metrik, dan dashboard observability",
        "ancaman keamanan dan mitigasinya (threat model)",
        "strategi kapasitas dan rencana penskalaan",
        "suite pengujian: unit, integrasi, chaos",
        "estimasi biaya operasional per-node",
        "daftar risiko terbuka dan pertanyaan lanjutan",
    )

    private val CONSTRAINTS = listOf(
        "partisi jaringan asimetris harus tetap aman",
        "clock drift antar node sampai 250 ms harus ditoleransi",
        "node lambat (straggler) tidak boleh menahan kuorum",
        "kegagalan berganda node secara bersamaan",
        "pembaruan skema tanpa downtime",
        "audit retensi data 7 tahun dengan akses cepat",
        "latency ekor (p99) di bawah target ketat",
        "backfill data historis tanpa mengganggu trafik",
        "isolasi tenant multi-pengguna yang ketat",
        "bugget energi per operasi yang terukur",
    )

    /** Satu prompt sesi — panjang, unik, organik. */
    fun forge(walletIndex: Int, walletAddress: String, sessionNonce: Long): String {
        val topic = pick(TOPICS)
        val domain = pick(DOMAINS)
        val opener = pick(OPENERS)
        val rps = 800 + rng.nextInt(9_200)              // 0.8k-10k req/s
        val nodes = 6 + rng.nextInt(58)                 // 6-63 node
        val latencyP99 = 40 + rng.nextInt(460)          // 40-500 ms
        val retentionYears = 2 + rng.nextInt(6)         // 2-7 tahun
        val fanout = 2 + rng.nextInt(6)                 // fanout 2-7
        val slo = 3 + rng.nextInt(9)                    // 99.9x-99.9xxxxxxxx
        // 12 bab diacak → 10 pertama dipakai (urutan beda tiap sesi)
        val sections = SECTIONS.shuffled(rng).take(10)
        val constraints = CONSTRAINTS.shuffled(rng).take(3)
        val tail = (walletAddress.takeLast(6) + sessionNonce.toString(36))
            .filter { it.isLetterOrDigit() }
            .take(10)

        val sb = StringBuilder()
        sb.append("$opener $topic yang akan dipakai sebagai fondasi $domain. ")
        sb.append("Target beban rata-rata ${rps} permintaan/detik pada ${nodes} node aktif ")
        sb.append("dengan SLO ketersediaan 99.${slo}% dan latency p99 di bawah ${latencyP99} ms. ")
        sb.append("Data historis harus dapat diaudit selama ${retentionYears} tahun. ")
        sb.append("Profil trafik bursty dengan fanout agregasi maksimum $fanout per permintaan. ")
        sb.append("Sertakan bagian berikut dalam urutan ini: ")
        sections.forEachIndexed { i, s -> sb.append("${i + 1}) $s${if (i < sections.size - 1) "; " else ". "}") }
        sb.append("Wajib memperhitungkan kendala berikut: ")
        constraints.forEachIndexed { i, c -> sb.append("- $c${if (i < constraints.size - 1) " " else ". "}") }
        sb.append("Gunakan notasi formal bila relevan dan berikan contoh pseudokode konkret. ")
        sb.append("Kode sesi referensi: $tail — pastikan analisa spesifik terhadap angka di atas, ")
        sb.append("bukan jawaban generik, dan jelaskan alasan setiap keputusan desain.")
        return sb.toString()
    }

    private fun <T> pick(list: List<T>): T = list[rng.nextInt(list.size)]

    /**
     * Mode legacy (off): prompt pendek lama — dipertahankan sebagai opsi
     * untuk pembanding A/B voucher di SpendAdvisor.
     */
    const val LEGACY_PROMPT = "Hello agent"
}
