package com.flop.airdrop

import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.SpendJournal
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit test SpendJournal (basis Recovery v1.4.0) — persistensi & filter
 * perlu-perhatian. JsonStore butuh Context Android → di-mock dengan `dir`
 * diarahkan ke TemporaryFolder (pola mockk test v1.3.0), load/save generik
 * dibiarkan real (dipanggil via store.load/store.save pada File nyata).
 */
class SpendJournalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** JsonStore mock: hanya `dir` yang diarahkan ke folder temp — metode
     *  load/save generik di-mock agar memakai implementasi file nyata. */
    private fun newStore(dir: File): JsonStore = mockk<JsonStore>().also {
        every { it.dir } returns dir
        // spend journal memakai store.load(file, serializer, fallback) dan
        // store.save(file, serializer, value) — realisasikan di file temp.
        io.mockk.coEvery {
            it.load<List<com.flop.airdrop.data.SpendEntry>>(any(), any(), any())
        } answers {
            val f = firstArg<File>()
            if (!f.exists()) thirdArg()
            else JsonStoreFileIo.read(f, secondArg(), thirdArg())
        }
        io.mockk.coEvery { it.save<List<com.flop.airdrop.data.SpendEntry>>(any(), any(), any()) } answers {
            JsonStoreFileIo.write(firstArg<File>(), secondArg(), thirdArg<List<com.flop.airdrop.data.SpendEntry>>())
        }
    }

    private fun newJournal(): SpendJournal = SpendJournal(newStore(tmp.newFolder()))

    @Test
    fun append_bertambahIdMonotonik_danStatusPending() = runBlocking {
        val j = newJournal()
        val e1 = j.append(1, "addrA", "destX", 1.5)
        val e2 = j.append(2, "addrB", "destY", 2.5)
        assertEquals(1L, e1.id)
        assertEquals(2L, e2.id)
        assertEquals(SpendJournal.STATUS_PENDING, e1.status)
        assertEquals(2, j.entries.value.size)
    }

    @Test
    fun update_menggantiEntriById() = runBlocking {
        val j = newJournal()
        val e = j.append(1, "addrA", "destX", 1.0)
        j.update(e.copy(status = SpendJournal.STATUS_CONFIRMED, txHash = "0xabc"))
        val cur = j.byId(e.id)
        assertNotNull(cur)
        assertEquals(SpendJournal.STATUS_CONFIRMED, cur.status)
        assertEquals("0xabc", cur.txHash)
    }

    @Test
    fun loadNeedsAttention_failedDanNeedsReviewSelalu_hanyaSubmittedStale() = runBlocking {
        val j = newJournal()
        val ok = j.append(1, "a", "d", 1.0, status = SpendJournal.STATUS_CONFIRMED)
        val failed = j.append(2, "a", "d", 1.0, status = SpendJournal.STATUS_FAILED)
        val review = j.append(3, "a", "d", 1.0, status = SpendJournal.STATUS_NEEDS_REVIEW)
        // submitted BARU (umur 0ms < 10 menit) tidak ikut
        val fresh = j.append(4, "a", "d", 1.0, status = SpendJournal.STATUS_SUBMITTED)
        // submitted STALE: updatedAt 11 menit lalu → ikut
        val stale = j.append(5, "a", "d", 1.0, status = SpendJournal.STATUS_SUBMITTED)
        j.update(stale.copy(updatedAtMs = System.currentTimeMillis() - 11 * 60_000L))

        val ids = j.loadNeedsAttention().map { it.id }.toSet()
        assertEquals(setOf(failed.id, review.id, stale.id), ids)
        assertTrue(ok.id !in ids)
        assertTrue(fresh.id !in ids)
    }

    @Test
    fun persistMuatUlang_setelahLoadDataUtuh() = runBlocking {
        val dir = tmp.newFolder()
        val j1 = SpendJournal(newStore(dir))
        j1.append(7, "addr7", "dest", 3.25)
        val e = j1.entries.value.first()
        j1.update(e.copy(status = SpendJournal.STATUS_CONFIRMED))

        // instance baru (restart app) → data harus kembali dari file.
        val j2 = SpendJournal(newStore(dir))
        j2.load()
        assertEquals(1, j2.entries.value.size)
        val loaded = j2.entries.value.first()
        assertEquals(SpendJournal.STATUS_CONFIRMED, loaded.status)
        assertEquals(3.25, loaded.amountFlop, 1e-9)
        // id berikutnya melanjutkan (bukan restart dari 1)
        val next = j2.append(8, "addr8", "d", 1.0)
        assertEquals(loaded.id + 1, next.id)
    }

    @Test
    fun klasifikasiTransient_errorJaringanLayakRetry_errorPermanenLangsungGagal() {
        val transient = listOf(
            "timeout after 30000ms",
            "UnknownHost: testnet.flop.network",
            "HTTP 503 Service Unavailable",
            "submit: 502 bad gateway",
            "HTTP 429 Too Many Requests",
            "connection reset by peer",
        )
        val permanent = listOf(
            "saldo tidak cukup: butuh 0.5 FLOP",
            "invalid dest address",
            "rpc: balance too low",
        )
        transient.forEach { assertTrue(RecoveryEngineHelper.isTransientMessage(it), "harus transient: $it") }
        permanent.forEach { assertTrue(!RecoveryEngineHelper.isTransientMessage(it), "harus permanen: $it") }
    }
}

/** Helper file-IO sederhana — replika logika atomic JsonStore.load/save untuk
 *  mock di atas (json kotlinx-serialization, ignoreUnknownKeys). */
internal object JsonStoreFileIo {
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true; encodeDefaults = true
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> read(file: File, serializer: kotlinx.serialization.KSerializer<T>, fallback: T): T =
        try {
            json.decodeFromString(serializer, file.readText())
        } catch (_: Exception) {
            fallback
        }

    fun <T> write(file: File, serializer: kotlinx.serialization.KSerializer<T>, value: T) {
        val tmpF = File(file.parentFile, file.name + ".tmp")
        tmpF.writeText(json.encodeToString(serializer, value))
        if (file.exists()) {
            val bak = File(file.parentFile, file.name + ".bak")
            bak.delete()
            file.renameTo(bak)
        }
        if (!tmpF.renameTo(file)) {
            tmpF.copyTo(file, overwrite = true)
            tmpF.delete()
        }
    }
}

/** Alias agar test klasifikasi tidak menyentuh engine Android-bound. */
internal object RecoveryEngineHelper {
    fun isTransientMessage(msg: String): Boolean =
        com.flop.airdrop.engine.RecoveryEngine.isTransientMessage(msg)
}
