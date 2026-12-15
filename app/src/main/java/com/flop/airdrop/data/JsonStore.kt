package com.flop.airdrop.data

import android.content.Context
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Penyimpanan file JSON kompatibel Node — atomic write (tmp + rename),
 * backup timestamped, semua di context.filesDir.
 */
class JsonStore(private val context: Context) {

    companion object {
        /** Prefix ciphertext SecretCipher (enc:v2) — deteksi file proxy terenkripsi. */
        const val ENC_PREFIX = "enc:v2:"
    }

    val dir: File get() = context.filesDir

    val walletsFile: File get() = File(dir, "wallets.json")
    val walletsBackupFile: File get() = File(dir, "wallets_backup.json")
    val stateFile: File get() = File(dir, "state.json")
    val runStateFile: File get() = File(dir, "run_state.json")
    val balancesFile: File get() = File(dir, "balances.json")
    val vouchersFile: File get() = File(dir, "vouchers.json")
    val agentSessionsFile: File get() = File(dir, "agent_sessions.json")
    val agentRunsFile: File get() = File(dir, "agent_runs.jsonl")
    val proxyFile: File get() = File(dir, "proxy.txt")
    val userAgentsFile: File get() = File(dir, "useragents.txt")

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * v1.13 (audit 03 P0 #3): nama file terakhir yang gagal di-decode —
     * file ADA tapi isinya korup (bukan sekadar absen). WalletManager /
     * startup bisa membaca flag ini untuk menahan regenerasi diam-diam
     * (seed lama masih bisa diselamatkan dari file .corrupt-<ts>/`.bak`).
     */
    @Volatile var lastCorruptFile: String? = null
        private set

    fun <T> load(file: File, serializer: KSerializer<T>, fallback: T): T {
        if (!file.exists()) return fallback
        val text = runCatching { file.readText() }.getOrNull()
        if (text != null) {
            runCatching { json.decodeFromString(serializer, text) }
                .onSuccess { return it }
        }
        // File ADA tapi korup (setengah-tulis / power loss) ≠ kosong:
        // 1) coba .bak dulu (backup tulis valid terakhir),
        // 2) pindahkan file korup ke <name>.corrupt-<ts> SEBELUM return
        //    fallback supaya tidak langsung ditimpa save() berikutnya
        //    (window regenerasi-butak seed wallet),
        // 3) log keras — korupsi tidak pernah boleh senyap.
        val bak = File(file.parentFile, file.name + ".bak")
        if (bak.exists()) {
            runCatching { json.decodeFromString(serializer, bak.readText()) }
                .onSuccess {
                    quarantineCorrupt(file)
                    logCorrupt(file, "dipulihkan dari .bak")
                    return it
                }
        }
        quarantineCorrupt(file)
        logCorrupt(file, "dan .bak tidak tersedia — data fallback (file korup dipertahankan sbg .corrupt-*)")
        lastCorruptFile = file.name
        return fallback
    }

    /** Pindahkan file korup ke <name>.corrupt-<ts> (best-effort, jangan lempar). */
    private fun quarantineCorrupt(file: File) {
        runCatching {
            val q = File(file.parentFile,
                file.name + ".corrupt-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()))
            if (!file.renameTo(q)) file.copyTo(q, overwrite = true)
        }
    }

    private fun logCorrupt(file: File, detail: String) {
        // returnDefaultValues=true → Log.e jadi no-op di JVM unit test, aman.
        android.util.Log.e("JsonStore", "file ${file.name} KORUP — $detail")
    }

    fun <T> save(file: File, serializer: KSerializer<T>, value: T) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        // Tulis + fsync SEBELUM rename supaya isi tmp benar-benar sampai disk
        // (writeText tidak menjaminnya; power-loss → rename menempelkan file kosong).
        // v1.14.2 (worker-error fix): save kini best-effort — IOException (disk
        // penuh, direktori hilang) tidak meledak ke loop worker sebagai
        // "worker error (percobaan ke-N)" berulang; log keras + data .bak tetap.
        try {
            java.io.RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0)
                raf.write(json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8))
                raf.fd.sync()
            }
            if (tmp.renameTo(file)) {
                // .bak dibuat SETELAH rename sukses — window "tanpa backup" hilang:
                // file lama valid barusan ter-rename; salin dari file baru itu.
                runCatching {
                    val prevBak = File(file.parentFile, file.name + ".bak")
                    file.copyTo(prevBak, overwrite = true)
                }
                return
            }
            // rename gagal (filesystem aneh): fallback byte-copy + fsync (bukan
            // writeText polos) — tetap durable, lalu bersihkan tmp.
            java.io.FileOutputStream(file).use { fos ->
                fos.write(tmp.readBytes())
                fos.fd.sync()
            }
            tmp.delete()
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            logCorrupt(file, "save GAGAL — ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun appendLine(file: File, line: String) {
        file.appendText(line + "\n")
    }

    fun backupTimestamped(file: File): File? {
        if (!file.exists()) return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val bak = File(file.parentFile, file.nameWithoutExtension + "_backup_$stamp.${file.extension}")
        file.copyTo(bak, overwrite = true)
        // v1.13 (audit 05 P2-7): prune — simpan hanya 5 backup terbaru.
        // Sebelumnya unbounded: 100 eksekusi = 100 file backup bermnemonic
        // terenkripsi memenuhi filesDir.
        runCatching {
            file.parentFile?.listFiles { f ->
                f.name.startsWith(file.nameWithoutExtension + "_backup_")
            }?.sortedBy { it.lastModified() }
                ?.dropLast(5)
                ?.forEach { it.delete() }
        }
        return bak
    }

    /** Load wallets.json (array), decrypt field rahasia. */
    fun loadWallets(): MutableList<Wallet> {
        val raw = load(walletsFile, ListSerializer(Wallet.serializer()), emptyList<Wallet>())
        return raw.map { WalletCrypto.fromStorage(it) }.toMutableList()
    }

    /** Save wallets.json (encrypt field rahasia), backup opsional. */
    fun saveWallets(wallets: List<Wallet>, backup: Boolean = false) {
        val toWrite = wallets.map { WalletCrypto.toStorage(it.copy()) }
        if (backup && walletsFile.exists()) backupTimestamped(walletsFile)
        save(walletsFile, ListSerializer(Wallet.serializer()), toWrite)
    }

    /** state.json: map address -> WalletClaimState. */
    fun loadClaimStates(): MutableMap<String, WalletClaimState> =
        load(stateFile, MapSerializer(String.serializer(), WalletClaimState.serializer()), emptyMap())
            .toMutableMap()

    fun saveClaimStates(states: Map<String, WalletClaimState>) =
        save(stateFile, MapSerializer(String.serializer(), WalletClaimState.serializer()), states)

    fun loadRunState(): RunState = load(runStateFile, RunState.serializer(), RunState())
    fun saveRunState(rs: RunState) = save(runStateFile, RunState.serializer(), rs)

    fun loadBalances(): Map<String, BalanceEntry> =
        load(balancesFile, MapSerializer(String.serializer(), BalanceEntry.serializer()), emptyMap())

    fun saveBalances(b: Map<String, BalanceEntry>) =
        save(balancesFile, MapSerializer(String.serializer(), BalanceEntry.serializer()), b)

    // v1.14.3: pembaca vouchers.json (per-address map) — sebelumnya file
    // dideklarasikan (vouchersFile) TAPI tidak ada loader/saver-nya di Android,
    // jadi cache voucher dari Node/worker tidak pernah tampil di UI.
    // Pola identik loadBalances/saveBalances (merge di pemanggil: error tidak
    // menghapus data sukses lama — kontrak komentar Entities.VoucherWalletEntry).
    fun loadVouchers(): Map<String, VoucherWalletEntry> =
        load(vouchersFile, MapSerializer(String.serializer(), VoucherWalletEntry.serializer()), emptyMap())

    fun saveVouchers(v: Map<String, VoucherWalletEntry>) =
        save(vouchersFile, MapSerializer(String.serializer(), VoucherWalletEntry.serializer()), v)

    fun loadProxyLines(): List<String> =
        loadProxyText(proxyFile).lines().filter { it.isNotBlank() && !it.startsWith("#") }

    fun saveProxyLines(lines: List<String>) {
        saveProxyText(proxyFile, lines.joinToString("\n") + "\n")
    }

    // ============ v1.10: proxy list per-aktivitas ============
    // File terpisah per aktivitas (proxy_faucet.txt, proxy_spend.txt, …) —
    // perubahan list satu aktivitas tidak pernah menyentuh file lain.
    // Aktivitas lama (Faucet) tetap di proxy.txt demi kompatibilitas:
    // loadProxyLinesFor(FAUCET) membaca proxy.txt (list Faucet lama user
    // tidak hilang saat upgrade). List aktivitas lain file sendiri.

    fun proxyFileFor(activity: String): File = when (activity.lowercase()) {
        "faucet" -> proxyFile
        else -> File(dir, "proxy_${activity.lowercase()}.txt")
    }

    fun loadProxyLinesFor(activity: String): List<String> =
        loadProxyText(proxyFileFor(activity)).lines().filter { it.isNotBlank() && !it.startsWith("#") }

    fun saveProxyLinesFor(activity: String, lines: List<String>) {
        saveProxyText(proxyFileFor(activity), lines.joinToString("\n") + "\n")
    }

    // ============ v1.13 (audit 05 P0-2): enkripsi at-rest file proxy ============
    // Baris proxy berkredensial (user:pass@host:port / host:port:user:pass)
    // tidak lagi ditulis plaintext ke filesDir. Bila SALAH SATU baris
    // berkredensial, SELURUH file dibungkus enc:v2 dengan kunci SecretBox
    // (hex-64 per-install) — file proxy*.txt yang tercopy/ter-export
    // sendirian tidak bisa dibaca. File tanpa kredensial tetap plaintext
    // (tanpa biaya enkripsi). load mendeteksi prefix enc:v2: → dekripsi
    // (migrasi transparan: file plaintext lama tetap terbaca, dan
    // terenkripsi lagi pada save berikutnya bila berkredensial).

    private fun hasCredentials(lines: List<String>): Boolean =
        lines.any { it.contains("@") || it.split(':').size >= 4 }

    private fun loadProxyText(file: File): String {
        val raw = if (file.exists()) runCatching { file.readText() }.getOrNull() ?: "" else ""
        if (raw.startsWith(ENC_PREFIX)) {
            return try {
                com.flop.airdrop.crypto.SecretCipher.decrypt(raw, secretBoxKey())
            } catch (e: Exception) {
                // Kunci hilang/ganti ( reinstall bersih filesDir berbeda) —
                // jangan crash proxy manager; anggap kosong, user paste ulang.
                android.util.Log.e("JsonStore",
                    "file proxy ${file.name} gagal dekripsi (kunci SecretBox berubah?) — diabaikan")
                ""
            }
        }
        return raw
    }

    private fun saveProxyText(file: File, plain: String) {
        val lines = plain.lines().filter { it.isNotBlank() }
        val content =
            if (hasCredentials(lines))
                com.flop.airdrop.crypto.SecretCipher.encrypt(plain, secretBoxKey())
            else plain
        saveRawText(file, content)
    }

    private fun secretBoxKey(): String = secretBoxKeyRef.get() ?: SecretBox(dir).key().also { secretBoxKeyRef.set(it) }
    private val secretBoxKeyRef = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun saveRawText(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        java.io.RandomAccessFile(tmp, "rw").use { raf ->
            raf.setLength(0)
            raf.write(content.toByteArray(Charsets.UTF_8))
            raf.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            java.io.FileOutputStream(file).use { fos ->
                fos.write(tmp.readBytes())
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    /** Cek objek JSON generik (untuk migrasi/inspect). */
    fun readRawJson(file: File): JsonObject? = try {
        if (file.exists()) json.parseToJsonElement(file.readText()) as? JsonObject else null
    } catch (e: Exception) {
        null
    }
}
