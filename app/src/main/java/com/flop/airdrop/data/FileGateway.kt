package com.flop.airdrop.data

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/**
 * Gerbang tunggal baca/tulis file ke penyimpanan lokal publik ponsel
 * (folder Downloads/FLOP-Airdrop) — dipakai fitur export/import wallet
 * & proxy.
 *
 * Strategi per versi Android:
 *  - API 30+ DENGAN "All files access" (Environment.isExternalStorageManager):
 *    tulis langsung via File API, atomic (tmp + rename), timpa file lama,
 *    return Result.success(absolutePath).
 *  - API 30+ TANPA all-files: tulis via MediaStore.Downloads dengan
 *    RELATIVE_PATH "Download/FLOP-Airdrop" — entri bernama sama di-update,
 *    belum ada di-insert baru. Return Result.success(uri.toString()).
 *  - API 26-29 (MediaStore.Downloads belum dipakai di sini): tulis
 *    langsung via File API ke Downloads publik, butuh izin runtime
 *    WRITE_EXTERNAL_STORAGE.
 *
 * Semua operasi berjalan SINKRON — caller memanggil dari Dispatchers.IO.
 * Semua IOException/SecurityException ditangkap dan dikembalikan sebagai
 * Result.failure dengan pesan bahasa Indonesia.
 */
object FileGateway {

    const val PUBLIC_DIR_NAME = "FLOP-Airdrop"

    /** RELATIVE_PATH MediaStore untuk folder tujuan (tanpa leading slash). */
    private const val RELATIVE_DIR = "Download/$PUBLIC_DIR_NAME"

    // ---------------------------------------------------------------------
    // Status izin & navigasi setting
    // ---------------------------------------------------------------------

    /** API 30+: Environment.isExternalStorageManager(); API 26-29: WRITE_EXTERNAL_STORAGE granted. */
    fun isFullStorageAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    /**
     * Intent ke setting "All files access" untuk app ini (API 30+);
     * null untuk API <30 (caller pakai permission runtime biasa).
     * Beberapa OEM tidak punya halaman per-app → fallback ke daftar semua app.
     */
    fun manageStorageIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val appSpecific = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null),
        )
        return if (appSpecific.resolveActivity(context.packageManager) != null) {
            appSpecific
        } else {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }
    }

    // ---------------------------------------------------------------------
    // Tulis
    // ---------------------------------------------------------------------

    /**
     * Tulis file ke Downloads/FLOP-Airdrop/<fileName>. File yang sudah ada
     * DITIMPA (overwrite). Return Result.success(absolutePath) bila tulis
     * via File API, Result.success(uri.toString()) bila via MediaStore.
     */
    fun writePublicFile(context: Context, fileName: String, content: String): Result<String> {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\')) {
            return Result.failure(IllegalArgumentException("nama file tidak valid: '$fileName'"))
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Environment.isExternalStorageManager()) writeDirect(fileName, content)
                else writeViaMediaStore(context, fileName, content)
            } else {
                // API 26-29: tulis langsung via File, wajib izin runtime dulu.
                if (!isFullStorageAccess(context)) {
                    return Result.failure(IllegalStateException("izin penyimpanan belum diberikan"))
                }
                writeDirect(fileName, content)
            }
        } catch (e: IOException) {
            Result.failure(IOException("Gagal menulis '$fileName' ke penyimpanan: ${e.message}", e))
        } catch (e: SecurityException) {
            Result.failure(SecurityException("Akses penyimpanan ditolak saat menulis '$fileName': ${e.message}"))
        }
    }

    /**
     * Tulis langsung via File API ke Downloads/FLOP-Airdrop. Atomic:
     * tulis ke <fileName>.tmp dulu lalu renameTo; bila rename gagal
     * (filesystem aneh) fallback tulis langsung. Jalur ini hanya aman
     * dengan all-files access (API 30+) atau izin legacy (API 26-29).
     */
    @Suppress("DEPRECATION") // satu-satunya cara tulis langsung ke Downloads publik
    private fun writeDirect(fileName: String, content: String): Result<String> {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            PUBLIC_DIR_NAME,
        )
        if (!dir.exists() && !dir.mkdirs()) {
            return Result.failure(IOException("gagal membuat folder ${dir.absolutePath}"))
        }
        val target = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        tmp.writeText(content)
        // renameTo menimpa target lama di sebagian besar filesystem;
        // kalau gagal, hapus target dulu lalu coba lagi (atomic best-effort).
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete() // TIMPA file lama
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        }
        return Result.success(target.absolutePath)
    }

    /**
     * Tulis via MediaStore.Downloads (API 30+ tanpa all-files): cari entri
     * bernama fileName di folder FLOP-Airdrop — ada → update isi via
     * openOutputStream("wt"); tidak ada → insert baru (DISPLAY_NAME,
     * MIME_TYPE, RELATIVE_PATH). App hanya melihat entri miliknya sendiri,
     * jadi update selalu menimpa file buatan app ini.
     */
    @RequiresApi(Build.VERSION_CODES.Q) // MediaStore.Downloads = API 29; caller sudah gate SDK_INT >= R (API 30+)
    private fun writeViaMediaStore(context: Context, fileName: String, content: String): Result<String> {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = findExistingId(resolver, fileName)
            ?.let { ContentUris.withAppendedId(collection, it) }
            ?: run {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(fileName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
                }
                resolver.insert(collection, values)
                    ?: return Result.failure(IOException("MediaStore gagal membuat entri untuk '$fileName'"))
            }
        resolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        } ?: return Result.failure(IOException("gagal membuka stream tulis untuk $uri"))
        return Result.success(uri.toString())
    }

    /**
     * Cari id entri Downloads bernama fileName di folder FLOP-Airdrop.
     * RELATIVE_PATH tersimpan kadang dengan trailing slash — kedua varian
     * dicocokkan supaya update tidak membuat file duplikat.
     */
    @RequiresApi(Build.VERSION_CODES.Q) // query MediaStore.Downloads = API 29; hanya dari jalur R+ (30+)
    private fun findExistingId(resolver: ContentResolver, fileName: String): Long? {
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            selection,
            arrayOf(fileName, RELATIVE_DIR, "$RELATIVE_DIR/"),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return null
    }

    /** MIME sesuai ekstensi: .json → application/json, sisanya text/plain. */
    private fun mimeFor(fileName: String): String =
        if (fileName.endsWith(".json", ignoreCase = true)) "application/json" else "text/plain"

    // ---------------------------------------------------------------------
    // Baca
    // ---------------------------------------------------------------------

    /** Baca teks penuh (UTF-8) dari uri hasil SAF picker (OpenDocument). */
    fun readTextFromUri(context: Context, uri: Uri): Result<String> = try {
        val text = context.contentResolver.openInputStream(uri)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: return Result.failure(IOException("tidak dapat membuka file $uri"))
        Result.success(text)
    } catch (e: SecurityException) {
        Result.failure(SecurityException("Akses ditolak saat membaca $uri: ${e.message}"))
    } catch (e: IOException) {
        Result.failure(IOException("Gagal membaca file $uri: ${e.message}", e))
    } catch (e: Exception) {
        Result.failure(IllegalStateException("Gagal membaca file $uri: ${e.message}", e))
    }

    // ---------------------------------------------------------------------
    // Ringkasan UI
    // ---------------------------------------------------------------------

    /**
     * Ringkasan status penyimpanan untuk kartu UI:
     * "Akses penuh (All files access)" / "MediaStore (tanpa izin penuh)" /
     * "Legacy (Android 9-)".
     */
    fun publicStorageSummary(context: Context): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            if (Environment.isExternalStorageManager()) "Akses penuh (All files access)"
            else "MediaStore (tanpa izin penuh)"
        else -> "Legacy (Android 9-)"
    }
}
