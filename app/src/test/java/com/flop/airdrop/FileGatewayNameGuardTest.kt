package com.flop.airdrop

import android.content.Context
import com.flop.airdrop.data.FileGateway
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test GERBANG NAMA FILE FileGateway.writePublicFile — penolakan nama
 * file yang mengandung path separator ('/' atau '\') SEBELUM operasi I/O
 * apapun dijalankan. Ini guard ZIP-SLIP / path-traversal untuk seluruh file
 * yang app tulis ke Downloads/FLOP-Airdrop (export wallet berisi seed phrase,
 * list proxy): nama dengan separator bisa keluar dari folder tujuan.
 * Temuan audit 06 lapisan A: FileGateway (226 LOC) sama sekali tidak punya
 * test; cabang penyimpanan per versi OS (MediaStore vs File API) membutuhkan
 * instrumented test — dicatat sebagai gap di laporan.
 *
 * Catatan lingkungan: Build.VERSION.SDK_INT di JVM unit test = 0 (< API 30,
 * konsekuensi testOptions.isReturnDefaultValues) → dua helper terakhir
 * mengambil cabang legacy secara deterministik; jalur validasi nama file
 * tidak menyentuh API Android sama sekali sehingga aman di-mock relaxed.
 */
class FileGatewayNameGuardTest {

    private val ctx = mockk<Context>(relaxed = true)

    @Test
    fun `writePublicFile menolak nama file dengan path separator - guard zip-slip`() {
        val bad = listOf(
            "../wallets-plain.json",   // traversal naik direktori
            "sub/wallets.json",        // sub-path lewat slash
            "Download\\wallets.json",  // separator windows
            "",                        // kosong
            "   ",                     // blank
        )
        for (name in bad) {
            val res = FileGateway.writePublicFile(ctx, name, "{}")
            assertTrue("nama '$name' harus ditolak", res.isFailure)
            val e = res.exceptionOrNull()
            assertTrue("penolakan berupa IllegalArgumentException: $e", e is IllegalArgumentException)
            assertTrue(
                "pesan menjelaskan nama tidak valid: ${e?.message}",
                e?.message?.contains("nama file tidak valid") == true,
            )
        }
    }

    @Test
    fun `manageStorageIntent null di bawah API 30 - permission runtime biasa`() {
        // JVM unit test: SDK_INT = 0 → cabang < R → null (tidak ada halaman
        // all-files per-app di API 26-29).
        assertNull(FileGateway.manageStorageIntent(ctx))
    }

    @Test
    fun `publicStorageSummary legacy di bawah API 30`() {
        assertEquals("Legacy (Android 9-)", FileGateway.publicStorageSummary(ctx))
    }
}
