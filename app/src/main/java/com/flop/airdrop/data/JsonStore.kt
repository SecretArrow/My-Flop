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

    fun <T> load(file: File, serializer: KSerializer<T>, fallback: T): T {
        if (!file.exists()) return fallback
        return try {
            json.decodeFromString(serializer, file.readText())
        } catch (e: Exception) {
            fallback
        }
    }

    fun <T> save(file: File, serializer: KSerializer<T>, value: T) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(serializer, value))
        if (file.exists()) {
            val bak = File(file.parentFile, file.name + ".bak")
            bak.delete()
            file.copyTo(bak, overwrite = true)
        }
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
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

    fun loadProxyLines(): List<String> =
        if (proxyFile.exists()) proxyFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        else emptyList()

    fun saveProxyLines(lines: List<String>) {
        saveRawText(proxyFile, lines.joinToString("\n") + "\n")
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

    fun loadProxyLinesFor(activity: String): List<String> {
        val f = proxyFileFor(activity)
        return if (f.exists()) f.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        else emptyList()
    }

    fun saveProxyLinesFor(activity: String, lines: List<String>) {
        saveRawText(proxyFileFor(activity), lines.joinToString("\n") + "\n")
    }

    fun saveRawText(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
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
