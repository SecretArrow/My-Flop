package com.flop.airdrop.data

import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.SecretCipher
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/**
 * Mesin export/import wallet ke/dari file teks (dipakai WalletsScreen untuk
 * export ke Downloads & import dari file). Fungsi murni, tanpa Context — UI
 * memanggil dari Dispatchers.IO dan menulis/membaca file lewat FileGateway.
 *
 * Format export:
 *  - FULL_ENCRYPTED: JSON array identik wallets.json Node — mnemonic &
 *    didPrivateKey dienkripsi enc:v2 (via WalletCrypto.toStorage, password =
 *    keystorePassword wallet), keystorePassword tetap plaintext (by design,
 *    sama seperti Node). Kompatibel dua arah dengan main.js.
 *  - PLAINTEXT: layout JSON sama tapi mnemonic & didPrivateKey polos.
 *    HATI-HATI: mode ini menaruh seed phrase polos di file — hanya untuk
 *    migrasi antar device, hapus file-nya setelah pindah.
 *  - CSV: header id,address,derivation,mnemonic,createdAt lalu satu baris
 *    per wallet (mnemonic di kolom terakhir).
 *
 * Format import (deteksi berurutan):
 *  1. JSON — teks diawali '[' atau '{'; array di root atau di field root.
 *  2. CSV — baris berkoma: layout export kita, address,mnemonic, atau
 *     mnemonic,address (header dilewati).
 *  3. Baris mnemonic polos tidak didukung — address WAJIB dan derive keypair
 *     tidak dilakukan saat import; baris tsb di-skip dengan petunjuk error.
 */
object WalletIo {

    enum class ExportMode { FULL_ENCRYPTED, PLAINTEXT, CSV }

    data class ImportResult(
        val imported: Int,
        val skipped: Int,
        val errors: List<String>,
    )

    private val random = SecureRandom()
    private val jsonLoose = Json { ignoreUnknownKeys = true }

    /** Jumlah kata mnemonic BIP39 yang dianggap valid. */
    private val MNEMONIC_WORD_COUNTS = setOf(12, 15, 18, 21, 24)
    private const val MAX_ERRORS = 10

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    /** Nama file untuk FileGateway.writePublicFile. */
    fun exportFileName(mode: ExportMode, timestampMs: Long): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(timestampMs))
        return when (mode) {
            ExportMode.FULL_ENCRYPTED -> "wallets-encrypted-$ts.json"
            ExportMode.PLAINTEXT -> "wallets-plain-$ts.json"
            ExportMode.CSV -> "wallets-$ts.csv"
        }
    }

    /** Render isi file export dari daftar wallet. Wallet input tidak dimutasi. */
    fun export(wallets: List<Wallet>, mode: ExportMode): String = when (mode) {
        // copy() per wallet — toStorage memutasi objeknya, jangan sentuh daftar asli.
        ExportMode.FULL_ENCRYPTED -> flopJson.encodeToString(
            ListSerializer(Wallet.serializer()),
            wallets.map { WalletCrypto.toStorage(it.copy()) },
        )
        ExportMode.PLAINTEXT -> flopJson.encodeToString(
            ListSerializer(Wallet.serializer()),
            wallets.map { it.copy() },
        )
        ExportMode.CSV -> buildString {
            append("id,address,derivation,mnemonic,createdAt\n")
            for (w in wallets) {
                csvField(w.id.toString()); append(',')
                csvField(w.address); append(',')
                csvField(w.derivation?.toString() ?: ""); append(',')
                csvField(w.mnemonic ?: ""); append(',')
                csvField(w.createdAt); append('\n')
            }
        }
    }

    /** Tulis satu kolom CSV — dikutip hanya bila valuenya bisa memecah baris (defensif). */
    private fun StringBuilder.csvField(value: String) {
        if (!value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            append(value)
            return
        }
        append('"')
        for (c in value) {
            if (c == '"') append('"')
            append(c)
        }
        append('"')
    }

    // ------------------------------------------------------------------
    // Import
    // ------------------------------------------------------------------

    /**
     * Parse teks import. Return daftar wallet BARU (hasil gabungan existing +
     * yang berhasil diimpor) plus ImportResult. JANGAN derive keypair (terlalu
     * berat) — dedup cukup lewat teks address/mnemonic.
     */
    fun importFromText(text: String, existing: List<Wallet>): Pair<List<Wallet>, ImportResult> {
        val ctx = ImportCtx(existing)
        val trimmed = text.trim()
        when {
            trimmed.isEmpty() -> ctx.error("teks import kosong")
            trimmed.startsWith("[") || trimmed.startsWith("{") -> importJson(trimmed, ctx)
            else -> importLines(text, ctx)
        }
        return ctx.result()
    }

    /** JSON: root array, atau object yang salah satu field-nya array wallet. */
    private fun importJson(text: String, ctx: ImportCtx) {
        val root = try {
            jsonLoose.parseToJsonElement(text)
        } catch (e: Exception) {
            ctx.error("JSON tidak valid: ${e.message}")
            return
        }
        val arrays: List<JsonArray> = when (root) {
            is JsonArray -> listOf(root)
            is JsonObject -> root.values.filterIsInstance<JsonArray>()
            else -> emptyList()
        }
        if (arrays.isEmpty()) {
            ctx.error("JSON root bukan array dan tidak punya field array wallet")
            return
        }
        for (arr in arrays) {
            arr.forEachIndexed { idx, el ->
                val obj = el as? JsonObject
                if (obj == null) {
                    ctx.skip("JSON elemen #$idx bukan object, dilewati")
                } else {
                    importJsonWallet(obj, "JSON #$idx", ctx)
                }
            }
        }
    }

    /** Import satu object wallet dari JSON — field dibaca longgar, unknown keys diabaikan. */
    private fun importJsonWallet(obj: JsonObject, label: String, ctx: ImportCtx) {
        val password = obj.str("keystorePassword")
        val (mnemonic, errMn) = decodeSecret(obj.str("mnemonic"), password, "$label: mnemonic")
        if (errMn != null) {
            ctx.skip(errMn)
            return
        }
        val (didPrivateKey, errDid) = decodeSecret(obj.str("didPrivateKey"), password, "$label: didPrivateKey")
        if (errDid != null) {
            ctx.skip(errDid)
            return
        }
        val address = obj.str("address")
        if (address == null || !isAddress(address)) {
            ctx.skip("$label: address wajib, harus mulai '5' & panjang >= 40 (dapat: ${address?.take(12) ?: "kosong"})")
            return
        }
        if (mnemonic != null && !isValidMnemonic(mnemonic)) {
            ctx.skip("$label: mnemonic tidak valid (${wordCount(mnemonic)} kata, harus 12/15/18/21/24)")
            return
        }
        if (isDuplicate(address, mnemonic, ctx)) {
            ctx.skip()
            return
        }
        ctx.accept(
            Wallet(
                id = ctx.allocateId(obj.int("id")),
                mnemonic = mnemonic,
                derivation = obj.int("derivation"),
                address = address,
                createdAt = obj.str("createdAt") ?: Instant.now().toString(),
                userAgent = obj.str("userAgent"),
                keystorePassword = password ?: randomHex64(),
                did = obj.str("did"),
                didPublicKey = obj.str("didPublicKey"),
                didAddress = obj.str("didAddress"),
                didPrivateKey = didPrivateKey,
                didCreatedAt = obj.str("didCreatedAt"),
                faucetStatus = obj.str("faucetStatus"),
                faucetTxHash = obj.str("faucetTxHash"),
                faucetHttp = obj.int("faucetHttp"),
                faucetReason = obj.str("faucetReason"),
                faucetAttempts = obj.int("faucetAttempts"),
                faucetRequests = obj.int("faucetRequests"),
                faucetLastAt = obj.str("faucetLastAt"),
            )
        )
    }

    /**
     * Dekripsi field rahasia bila berformat enc:v1:/enc:v2:. Null bila field
     * absen. Return (value, null) bila sukses, (null, pesan) bila wallet harus
     * di-skip (terenkripsi tanpa password, atau gagal dekripsi).
     */
    private fun decodeSecret(raw: String?, password: String?, label: String): Pair<String?, String?> {
        if (raw == null) return null to null
        if (!SecretCipher.isEncrypted(raw)) return raw to null
        if (password == null) return null to "$label terenkripsi tapi keystorePassword tidak ada di file"
        return try {
            SecretCipher.decrypt(raw, password) to null
        } catch (e: Exception) {
            null to "$label gagal dekripsi: ${e.message}"
        }
    }

    /** Non-JSON: CSV per baris + baris mnemonic polos. Pemisah baris CRLF aman (tiap baris di-trim). */
    private fun importLines(text: String, ctx: ImportCtx) {
        text.lines().forEachIndexed { n, raw ->
            val line = raw.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                isCsvHeader(line) -> Unit
                line.contains(",") -> importCsvLine(line, "baris ${n + 1}", ctx)
                else -> importPlainLine(line, "baris ${n + 1}", ctx)
            }
        }
    }

    /** Baris header CSV export (mengandung kata "address" dan "mnemonic") — dilewati. */
    private fun isCsvHeader(line: String): Boolean =
        line.contains("address", true) && line.contains("mnemonic", true)

    /**
     * Satu baris CSV. Layout yang dikenali:
     *  - id,address,derivation,mnemonic,createdAt (export kita, >= 5 kolom,
     *    kolom kedua address);
     *  - address,mnemonic / mnemonic,address (deteksi: field yang mulai '5'
     *    berpasangan dengan field >= 12 kata).
     */
    private fun importCsvLine(line: String, label: String, ctx: ImportCtx) {
        val fields = splitCsvLine(line)
        if (fields.size >= 5 && isAddress(fields[1].trim())) {
            importCsvExportRow(fields, label, ctx)
            return
        }
        val first = fields[0].trim()
        val second = fields.getOrNull(1)?.trim() ?: ""
        when {
            first.startsWith("5") && wordCount(second) >= 12 -> importPair(first, second, label, ctx)
            second.startsWith("5") && wordCount(first) >= 12 -> importPair(second, first, label, ctx)
            fields.size <= 2 && wordCount(first) >= 12 && wordCount(second) >= 12 ->
                ctx.skip("$label: dua kolom sama-sama mirip mnemonic, address tidak ditemukan")
            else -> ctx.skip("$label: format CSV tidak dikenali — butuh address (mulai '5', >= 40 karakter) dan mnemonic")
        }
    }

    /** Baris layout export CSV kita: id,address,derivation,mnemonic,createdAt. */
    private fun importCsvExportRow(fields: List<String>, label: String, ctx: ImportCtx) {
        val address = fields[1].trim()
        val mnemonicRaw = fields[3].trim()
        if (!isAddress(address)) {
            ctx.skip("$label: address tidak valid (harus mulai '5', panjang >= 40)")
            return
        }
        val mnemonic = mnemonicRaw.ifEmpty { null }
        if (mnemonic != null && !isValidMnemonic(mnemonic)) {
            ctx.skip("$label: mnemonic tidak valid (${wordCount(mnemonic)} kata, harus 12/15/18/21/24)")
            return
        }
        if (isDuplicate(address, mnemonic, ctx)) {
            ctx.skip()
            return
        }
        ctx.accept(
            Wallet(
                id = ctx.allocateId(fields[0].trim().toIntOrNull()),
                mnemonic = mnemonic,
                derivation = fields[2].trim().toIntOrNull(),
                address = address,
                createdAt = fields.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() } ?: Instant.now().toString(),
                keystorePassword = randomHex64(),
            )
        )
    }

    /** Dua kolom (address, mnemonic) — urutan bebas, keduanya divalidasi. */
    private fun importPair(address: String, mnemonic: String, label: String, ctx: ImportCtx) {
        if (!isAddress(address)) {
            ctx.skip("$label: address tidak valid (harus mulai '5', panjang >= 40)")
            return
        }
        if (!isValidMnemonic(mnemonic)) {
            ctx.skip("$label: mnemonic tidak valid (${wordCount(mnemonic)} kata, harus 12/15/18/21/24)")
            return
        }
        if (isDuplicate(address, mnemonic, ctx)) {
            ctx.skip()
            return
        }
        ctx.accept(
            Wallet(
                id = ctx.allocateId(null),
                mnemonic = mnemonic,
                address = address,
                createdAt = Instant.now().toString(),
                keystorePassword = randomHex64(),
            )
        )
    }

    /** Baris tunggal tanpa koma: mnemonic polos tidak bisa diimpor (address WAJIB). */
    private fun importPlainLine(line: String, label: String, ctx: ImportCtx) {
        if (isValidMnemonic(line)) {
            ctx.skip("$label: baris mnemonic tanpa address: kalau mau import dari mnemonic, gunakan format mnemonic,address")
        } else {
            ctx.skip("$label: baris tidak dikenali (bukan JSON/CSV/mnemonic)")
        }
    }

    /** Split satu baris CSV — koma di dalam kutip ganda dipertahankan (kutipnya dibuang). */
    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var quoted = false
        for (c in line) {
            when {
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
        }
        out.add(sb.toString())
        return out
    }

    // ------------------------------------------------------------------
    // Helper umum
    // ------------------------------------------------------------------

    /** Address FLOP (SS58): mulai '5' dan panjang minimal 40. */
    private fun isAddress(v: String): Boolean = v.startsWith("5") && v.length >= 40

    /** Jumlah kata mnemonic (split whitespace). */
    private fun wordCount(m: String): Int = m.trim().split(Regex("\\s+")).size

    private fun isValidMnemonic(m: String): Boolean = wordCount(m) in MNEMONIC_WORD_COUNTS

    /** Duplikat bila address sama, atau mnemonic sama dengan existing / baris sebelumnya. */
    private fun isDuplicate(address: String, mnemonic: String?, ctx: ImportCtx): Boolean =
        address in ctx.seenAddress || (mnemonic != null && mnemonic in ctx.seenMnemonic)

    /** Baca field string longgar: primitive apa pun diterima; absen/null/kosong -> null. */
    private fun JsonObject.str(key: String): String? {
        val p = this[key] as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.content.trim().ifEmpty { null }
    }

    /** Baca field int longgar (angka JSON maupun string numerik); selain itu -> null. */
    private fun JsonObject.int(key: String): Int? = str(key)?.toIntOrNull()

    /** 32 byte random -> hex 64 lowercase (untuk wallet import tanpa keystorePassword). */
    fun randomHex64(): String = Hashing.toHex(ByteArray(32).also { random.nextBytes(it) })

    /** State satu sesi import: daftar hasil, counter, kumpulan dedup & id. */
    private class ImportCtx(existing: List<Wallet>) {
        val out = existing.toMutableList()
        val seenAddress: MutableSet<String> = existing.map { it.address }.toMutableSet()
        val seenMnemonic: MutableSet<String> = existing.mapNotNull { it.mnemonic }.toMutableSet()
        private val usedIds: MutableSet<Int> = existing.map { it.id }.toMutableSet()
        private var nextSeq = (existing.maxOfOrNull { it.id } ?: -1) + 1
        private val errors = mutableListOf<String>()
        var imported = 0
            private set
        var skipped = 0
            private set

        /** ID wallet baru: pakai id dari file bila bebas bentrok, selain itu sequence. */
        fun allocateId(requested: Int?): Int {
            if (requested != null && requested !in usedIds) {
                usedIds.add(requested)
                return requested
            }
            while (nextSeq in usedIds) nextSeq++
            usedIds.add(nextSeq)
            return nextSeq
        }

        fun accept(wallet: Wallet) {
            out.add(wallet)
            imported++
            seenAddress.add(wallet.address)
            wallet.mnemonic?.let { seenMnemonic.add(it) }
        }

        /** Lewati satu entri; msg null = duplikat biasa (skipped++ tanpa error terpisah). */
        fun skip(msg: String? = null) {
            skipped++
            if (msg != null) error(msg)
        }

        fun error(msg: String) {
            errors.add(msg)
        }

        fun result(): Pair<List<Wallet>, ImportResult> {
            val shown =
                if (errors.size > MAX_ERRORS) errors.take(MAX_ERRORS) + listOf("…(+${errors.size - MAX_ERRORS} lain)")
                else errors.toList()
            return out.toList() to ImportResult(imported, skipped, shown)
        }
    }
}
