package com.flop.airdrop.engine

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log terstruktur — padanan logLine() main.js: [HH:mm:ss] [TAG] pesan
 * dengan severity warna. Ring buffer untuk UI + file log opsional.
 *
 * v1.5.2: [events] SharedFlow — entri log baru juga di-emit realtime;
 * service memakainya untuk notifikasi live (buffer 64, tryEmit tanpa
 * suspend sehingga tidak pernah memblokir jalur utama).
 */
object LogHub {

    enum class Tag { OK, FAIL, SIGN, NET, BUSY, RETRY, COOLDOWN, INFO, SUMMARY, PENDING, WARN, TX }

    /**
     * v1.5.3: kategori TUGAS untuk baris filter kedua di tab Logs. Satu
     * baris log dipetakan ke kategori tugasnya (lihat [categoryOf]);
     * OTHER = baris di luar tugas (worker core, AI, airplane, dll).
     */
    enum class LogCategory { FAUCET, BELANJA, RECOVERY, REFILL, SETUP, OTHER }

    data class LogEntry(
        val time: Long,
        val tag: Tag,
        val message: String,
    ) {
        val timeText: String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(time))
        val line: String get() = "[$timeText] [${tag.name}] $message"

        /** Kategori tugas baris ini (v1.5.3 — filter kategori di Logs). */
        val category: LogCategory get() = categoryOf(message)
    }

    /**
     * Kategorisasi murni dari pola pesan — tidak menyentuh engine, mudah
     * diuji unit. Urutan pengecekan PENTING: REFILL sebelum FAUCET (pesan
     * refill juga menyebut "klaim"), TX/RECOVERY sebelum BELANJA (verifikasi
     * tx belanja adalah jalur pemulihan).
     */
    fun categoryOf(message: String): LogCategory {
        val m = message
        return when {
            // --- SETUP: bootstrap app, pembuatan wallet/DID, reset state, start/stop worker
            m.contains("wallet siap") || m.contains("DID #") ||
                m.contains("run_state di-reset") ||
                m.startsWith("AUTORUN start") || m.startsWith("AUTORUN stop") ||
                m.startsWith("AUTORUN nonaktif") || m.startsWith("AUTORUN menunggu wallet") ||
                m.startsWith("worker START") || m.contains("proxy dimuat") ||
                m.contains("cek ulang tiap 30s") -> LogCategory.SETUP

            // --- REFILL: klaim ulang saat saldo rendah (fase refill / starter / manual)
            m.startsWith("AUTORUN refill") || m.contains("fase refill") ||
                m.startsWith("refill-all") || m.startsWith("starter #") ||
                m.contains("refill ok tx=") -> LogCategory.REFILL

            // --- RECOVERY: verifikasi & pemulihan transfer (kirim FLOP) gagal + jurnal + loop recovery
            m.startsWith("TX #") || m.contains("recovery") || m.contains("RECOVERY") ||
                m.contains("fase voucher error") -> LogCategory.RECOVERY

            // --- BELANJA: sesi agent ke miner (beli sesi = "belanja"), belanja
            // beruntun, offer. v1.17.5: log KIRIM/TRANSFER antar wallet TIDAK
            // masuk kategori ini (bukan belanja).
            // ("drain" tetap dikenali — label lama log histori sebelum v1.17.3.)
            m.startsWith("sesi #") || m.startsWith("sesi ") ||
                m.startsWith("AUTORUN spend") || m.contains("fase spend") ||
                m.startsWith("auto-spend") || m.startsWith("drain") ||
                m.startsWith("belanja beruntun") ||
                m.contains("offer") || m.contains("miner ") ||
                m.startsWith("session-offers") ||
                (m.contains("belanja") && !m.contains("perlu perhatian")) -> LogCategory.BELANJA

            // --- FAUCET: klaim harian per wallet, fase faucet, cek saldo/voucher, siklus
            m.startsWith("AUTORUN faucet") || m.contains("fase faucet") ||
                m.startsWith("AUTORUN saldo") || m.startsWith("AUTORUN voucher") ||
                m.startsWith("AUTORUN siklus") ||
                m.contains("klaim") || m.startsWith("#") ||
                m.startsWith("cek saldo") || m.startsWith("cek voucher") ||
                m.startsWith("saldo:") || m.startsWith("voucher:") -> LogCategory.FAUCET

            else -> LogCategory.OTHER
        }
    }

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    /** v1.5.2: stream realtime entri log baru (untuk notifikasi live). */
    private val _events = MutableSharedFlow<LogEntry>(replay = 0, extraBufferCapacity = 64)
    val events: SharedFlow<LogEntry> = _events.asSharedFlow()

    private val buffer = ArrayDeque<LogEntry>()
    private const val MAX = 2000

    fun log(tag: Tag, message: String) {
        val e = LogEntry(System.currentTimeMillis(), tag, message)
        synchronized(buffer) {
            buffer.addLast(e)
            while (buffer.size > MAX) buffer.removeFirst()
            _logs.value = buffer.toList()
        }
        _events.tryEmit(e)
    }

    fun ok(msg: String) = log(Tag.OK, msg)
    fun fail(msg: String) = log(Tag.FAIL, msg)
    fun info(msg: String) = log(Tag.INFO, msg)
    fun warn(msg: String) = log(Tag.WARN, msg)
    fun busy(msg: String) = log(Tag.BUSY, msg)
    fun net(msg: String) = log(Tag.NET, msg)
    fun summary(msg: String) = log(Tag.SUMMARY, msg)

    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }
}
