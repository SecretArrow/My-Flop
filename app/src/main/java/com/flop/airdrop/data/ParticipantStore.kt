package com.flop.airdrop.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Profil partisipan airdrop per address (v1.4.0) — statistik akumulasi:
 * klaim faucet, spend, sesi yang dibeli, dan aktivitas terakhir.
 * File: participant_profiles.json (pola atomic JsonStore, Mutex).
 */
@Serializable
data class ParticipantProfile(
    val walletId: Int,
    val address: String,
    val firstSeenMs: Long,
    val faucetClaims: Int = 0,
    val faucetFails: Int = 0,
    val spendOk: Int = 0,
    val spendFail: Int = 0,
    val sessionsBought: Int = 0,
    val lastActiveMs: Long = 0,
    val totalFlopClaimed: Double = 0.0,
    val totalFlopSpent: Double = 0.0,
)

/**
 * Store profil partisipan — entries StateFlow + mutator applyClaim/applySpend/
 * applySession. Address = key; upsert membuat profil bila belum ada.
 */
class ParticipantStore(private val store: JsonStore) {

    companion object {
        const val FILE_NAME = "participant_profiles.json"

        /** v1.13 (permintaan R2): file kecil terpisah untuk cursor spend. */
        const val LAST_SPEND_FILE_NAME = "participant_last_spend.json"
    }

    private val file: File get() = File(store.dir, FILE_NAME)
    private val lastSpendFile: File get() = File(store.dir, LAST_SPEND_FILE_NAME)
    private val serializer = MapSerializer(String.serializer(), ParticipantProfile.serializer())
    private val mutex = Mutex()

    private val _entries = MutableStateFlow<Map<String, ParticipantProfile>>(emptyMap())
    val entries: MutableStateFlow<Map<String, ParticipantProfile>> = _entries

    // ============ v1.13: cursor spend ter-apply (permintaan R2) ============
    // API untuk ParticipantEngine (engine/ — milik R2): mereka memanggil
    // saveLastAppliedSpendId setelah selesai menerapkan entri SpendJournal,
    // dan lastAppliedSpendId saat startup untuk melanjutkan tanpa re-apply.
    // Persist di file sendiri (bukan di map profil) supaya penulisan cursor
    // tinggi-frekuensi tidak menulis ulang seluruh participant_profiles.json.

    @Volatile private var lastSpendId: String? = null
    @Volatile private var lastSpendLoaded = false

    /** Id entri spend terakhir yang sudah diterapkan ke profil (null = belum ada). */
    fun lastAppliedSpendId(): String? {
        if (!lastSpendLoaded) {
            lastSpendId = runCatching {
                if (lastSpendFile.exists())
                    Json { ignoreUnknownKeys = true }.decodeFromString(
                        LastSpendState.serializer(), lastSpendFile.readText()).lastAppliedSpendId
                else null
            }.getOrNull()
            lastSpendLoaded = true
        }
        return lastSpendId
    }

    /** Simpan cursor spend ter-apply — atomic via helper JsonStore (tmp+rename+fsync). */
    fun saveLastAppliedSpendId(id: String) {
        lastSpendId = id
        lastSpendLoaded = true
        runCatching {
            store.saveRawText(lastSpendFile,
                Json { ignoreUnknownKeys = true }.encodeToString(
                    LastSpendState.serializer(), LastSpendState(lastAppliedSpendId = id)))
        }
    }

    /** Wrapper serialisasi file cursor (bisa berevolusi tanpa pecah format). */
    @Serializable
    private data class LastSpendState(val lastAppliedSpendId: String? = null)

    /** Baca file ke memori (sekali saat startup / setelah file berubah). */
    suspend fun load() = mutex.withLock {
        _entries.value = store.load(file, serializer, emptyMap())
    }

    /** Profil address (null bila belum ada). */
    fun profileOf(address: String): ParticipantProfile? = _entries.value[address]

    /** Semua profil. */
    fun all(): List<ParticipantProfile> = _entries.value.values.toList()

    /** Insert/update penuh (match by address). */
    suspend fun upsert(p: ParticipantProfile) = mutex.withLock {
        val map = _entries.value.toMutableMap()
        map[p.address] = p
        persistLocked(map)
        _entries.value = map
    }

    /** Catat hasil klaim faucet (ok + jumlah FLOP didapat). */
    suspend fun applyClaim(address: String, walletId: Int, ok: Boolean, amountFlop: Double) =
        mutate(address, walletId) { p ->
            p.copy(
                faucetClaims = p.faucetClaims + if (ok) 1 else 0,
                faucetFails = p.faucetFails + if (ok) 0 else 1,
                totalFlopClaimed = p.totalFlopClaimed + if (ok) amountFlop else 0.0,
                lastActiveMs = System.currentTimeMillis(),
            )
        }

    /** Catat hasil belanja/spend. */
    suspend fun applySpend(address: String, walletId: Int, ok: Boolean, amountFlop: Double) =
        mutate(address, walletId) { p ->
            p.copy(
                spendOk = p.spendOk + if (ok) 1 else 0,
                spendFail = p.spendFail + if (ok) 0 else 1,
                totalFlopSpent = p.totalFlopSpent + if (ok) amountFlop else 0.0,
                lastActiveMs = System.currentTimeMillis(),
            )
        }

    /** Catat satu sesi compute yang dibeli. */
    suspend fun applySession(address: String, walletId: Int) =
        mutate(address, walletId) { p ->
            p.copy(
                sessionsBought = p.sessionsBought + 1,
                lastActiveMs = System.currentTimeMillis(),
            )
        }

    /** Mutasi aman: buat profil bila belum ada, terapkan [block], persist. */
    private suspend fun mutate(
        address: String,
        walletId: Int,
        block: (ParticipantProfile) -> ParticipantProfile,
    ) = mutex.withLock {
        val map = _entries.value.toMutableMap()
        val cur = map[address] ?: ParticipantProfile(
            walletId = walletId,
            address = address,
            firstSeenMs = System.currentTimeMillis(),
        )
        map[address] = block(cur)
        persistLocked(map)
        _entries.value = map
    }

    private fun persistLocked(map: Map<String, ParticipantProfile>) {
        try {
            store.save(file, serializer, map)
        } catch (_: Exception) {
            // gagal tulis file tidak boleh crash tracking; data tetap di memori.
        }
    }
}
