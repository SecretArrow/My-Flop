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
 *    sama seperti Node). Kompatibel dua arah dengan main.js. (v1.13: wrapper
 *    checksum flop-wallets/2 DITOLAK di export — WalletIoTest integrator
 *    mengunci array-root + paritas main.js; wrapper tetap DITERIMA import.)
 *  - PLAINTEXT: layout JSON sama tapi mnemonic & didPrivateKey polos.
 *    HATI-HATI: mode ini menaruh seed phrase polos di file — hanya untuk
 *    migrasi antar device, hapus file-nya setelah pindah.
 *  - CSV: header id,address,derivation,mnemonic,createdAt lalu satu baris
 *    per wallet (mnemonic di kolom terakhir) + baris terakhir
 *    `# checksum: <sha256>` (v1.13, audit 03 P1 #7 — integritas terdeteksi
 *    saat import; file lama tanpa checksum tetap diterima).
 *  - WITH_BALANCE (v1.14.3): layout JSON identik PLAINTEXT (array root,
 *    kompatibel main.js) tapi isinya SUBSET — hanya wallet bersaldo FLOP > 0
 *    menurut cache balances.json (filter lihat filterForMode). Peringatan
 *    PLAINTEXT berlaku sama: seed phrase polos di file — hanya untuk
 *    migrasi antar device, hapus file-nya setelah pindah.
 *  - MINER_SPEND_FLOP (v1.14.3): layout identik PLAINTEXT, isinya SUBSET —
 *    hanya wallet yang pernah berhasil belanja miner pakai FLOP (alamat
 *    pengirim termuat di set hasil minerSpentAddresses, disusun UI/engine
 *    dari SpendJournal + daftar offers miner). Peringatan seed polos sama
 *    seperti PLAINTEXT. Subset hasil filter kosong TIDAK melempar exception
 *    — file tetap valid ("[]"; CSV: header saja); UI menampilkan pesan
 *    "tidak ada wallet yang cocok" lewat filterForMode SEBELUM file ditulis.
 *
 * Format import (deteksi berurutan — backward compatible):
 *  1. JSON — teks diawali '[' atau '{'; array di root atau di field root
 *     (termasuk wrapper flop-wallets/2 bila ada). Bila wrapper membawa
 *     sha256 yang TIDAK cocok → semua wallet ditolak dengan error checksum.
 *  2. CSV — baris berkoma: layout export kita, address,mnemonic, atau
 *     mnemonic,address (header + baris `# checksum:` dilewati; checksum
 *     salah → error).
 *  3. Baris mnemonic polos tidak didukung — address WAJIB dan derive keypair
 *     tidak dilakukan saat import; baris tsb di-skip dengan petunjuk error.
 */
object WalletIo {

    /**
     * Mode export. Empat pertama perilaku lama; dua terakhir (v1.14.3) mode
     * SUBSET: file berisikan hanya sebagian wallet (lihat filterForMode),
     * layout JSON identik PLAINTEXT — seed phrase TETAP polos di file, ikut
     * peringatan "khusus migrasi antar device, hapus setelah pindah".
     */
    enum class ExportMode {
        FULL_ENCRYPTED,
        PLAINTEXT,
        CSV,
        /** v1.14.3: hanya wallet dengan saldo FLOP > 0 (cache balances.json). */
        WITH_BALANCE,
        /**
         * v1.14.3: hanya wallet yang pernah berhasil belanja miner pakai FLOP
         * (alamat pengirim masuk set minerSpentAddresses — status jurnal
         * confirmed/submitted). Lihat KDoc minerSpentAddresses untuk definisi
         * "belanja miner" yang dipilih dan alasannya.
         */
        MINER_SPEND_FLOP,
    }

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

    /** v1.13 (audit 03 P1 #7): format wrapper export + baris checksum CSV. */
    const val EXPORT_FORMAT = "flop-wallets/2"
    private const val CSV_CHECKSUM_PREFIX = "# checksum: "

    /** SHA-256 hex dari payload (digunakan untuk integritas file export). */
    fun checksumOf(payload: String): String = Hashing.toHex(Hashing.sha256(payload.toByteArray(Charsets.UTF_8)))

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
            // v1.14.3: mode subset — nama file tetap .json (layout PLAINTEXT).
            ExportMode.WITH_BALANCE -> "wallets-balance-$ts.json"
            ExportMode.MINER_SPEND_FLOP -> "wallets-minerspend-$ts.json"
        }
    }

    /**
     * v1.14.3: subset wallet untuk mode SUBSET — dipisah dari export supaya
     * UI bisa menghitung jumlah & menampilkan ringkasan SEBELUM file ditulis
     * (pesan "tidak ada wallet yang cocok" tidak perlu menulis file dulu).
     * Mode lama mengembalikan daftar apa adanya (tidak difilter).
     *
     * - WITH_BALANCE: [balances] = cache balances.json (JsonStore.loadBalances);
     *   wallet lolos bila saldo FLOP-nya ter-parse > 0.0 (null/error/rusak = 0).
     * - MINER_SPEND_FLOP: [minerSpentAddresses] = alamat wallet pengirim yang
     *   pernah berhasil belanja miner (lihat minerSpentAddresses).
     */
    fun filterForMode(
        wallets: List<Wallet>,
        mode: ExportMode,
        balances: Map<String, BalanceEntry> = emptyMap(),
        minerSpentAddresses: Set<String> = emptySet(),
    ): List<Wallet> = when (mode) {
        ExportMode.WITH_BALANCE ->
            wallets.filter { (balances[it.address]?.flop?.toDoubleOrNull() ?: 0.0) > 0.0 }
        ExportMode.MINER_SPEND_FLOP ->
            wallets.filter { it.address in minerSpentAddresses }
        else -> wallets
    }

    /**
     * v1.14.3: alamat wallet yang pernah berhasil belanja miner pakai FLOP —
     * helper murni; UI/engine menyusun argumen dari SpendJournal + daftar
     * offers miner yang dikenal app saat itu.
     *
     * DEFINISI "belanja miner" yang dipilih: entri jurnal dengan status
     * confirmed ATAU submitted (belum gagal/needs_review) — bukan dest
     * wallet internal kita (transfer antar-dompet sendiri bukan belanja
     * miner) — dan amountFlop > 0.
     *
     * ALASAN (diputuskan di data-layer, bukan network-layer): app TIDAK
     * punya daftar alamat miner yang persisten — katalog /api/miners dan
     * offers /api/session-offers di-fetch live oleh MinerWatchEngine/
     * AgentEngine dan hanya hidup di memori (tidak pernah disimpan ke file
     * json, lihat JsonStore), jadi "dest = alamat offer miner" tidak bisa
     * diverifikasi dari data yang tersedia saat export. Pemanggil yang tahu
     * daftar offers segar boleh memfilter entries lebih dulu; helper ini
     * memakai fallback deterministik: dest eksternal + amount positif +
     * status sukses. Status submitted ikut dihitung: tx app memakai era
     * IMMORTAL (guard RecoveryEngine v1.8.1 — tx lama bisa mendarat kapan
     * saja), membuang submitted berisiko menyembunyikan wallet yang
     * sebenarnya sudah belanja.
     */
    fun minerSpentAddresses(entries: List<SpendEntry>): Set<String> = entries
        .filter { it.amountFlop > 0.0 }
        .filter { it.status == SpendJournal.STATUS_CONFIRMED || it.status == SpendJournal.STATUS_SUBMITTED }
        .map { it.address }
        .toSet()

    /**
     * Render isi file export dari daftar wallet. Wallet input tidak dimutasi.
     * v1.13: CSV diakhiri baris `# checksum: …` — integritas file terdeteksi
     * saat import (sebelumnya setengah-tulis → baris rusak di-skip senyap).
     * JSON tetap array-root murni (paritas main.js + dikunci WalletIoTest;
     * wrapper flop-wallets/2 tetap DITERIMA saat import bila ditemukan).
     *
     * v1.14.3: [balances] & [minerSpentAddresses] dipakai HANYA mode subset
     * (WITH_BALANCE / MINER_SPEND_FLOP — filter via filterForMode); mode lama
     * mengabaikan keduanya (default kosong → perilaku lama tidak berubah).
     * Subset kosong TIDAK melempar exception: return tetap string valid
     * (array "[]" / header CSV saja) — UI menampilkan pesan "tidak ada wallet
     * yang cocok" lewat filterForMode sebelum menulis file.
     */
    fun export(
        wallets: List<Wallet>,
        mode: ExportMode,
        balances: Map<String, BalanceEntry> = emptyMap(),
        minerSpentAddresses: Set<String> = emptySet(),
    ): String {
        // v1.14.3: mode subset difilter dulu (copy() per wallet tetap di tiap
        // cabang — toStorage memutasi objeknya, jangan sentuh daftar asli).
        val subset = filterForMode(wallets, mode, balances, minerSpentAddresses)
        return when (mode) {
            ExportMode.FULL_ENCRYPTED -> flopJson.encodeToString(
                ListSerializer(Wallet.serializer()),
                wallets.map { WalletCrypto.toStorage(it.copy()) },
            )
            // Mode subset: layout & serializer PERSIS PLAINTEXT — hanya daftar
            // walletnya yang sudah difilter (kompatibel main.js / importFromText).
            ExportMode.PLAINTEXT,
            ExportMode.WITH_BALANCE,
            ExportMode.MINER_SPEND_FLOP -> flopJson.encodeToString(
                ListSerializer(Wallet.serializer()),
                subset.map { it.copy() },
            )
            ExportMode.CSV -> buildString {
                append("id,address,derivation,mnemonic,createdAt\n")
                for (w in subset) {
                    csvField(w.id.toString()); append(',')
                    csvField(w.address); append(',')
                    csvField(w.derivation?.toString() ?: ""); append(',')
                    csvField(w.mnemonic ?: ""); append(',')
                    csvField(w.createdAt); append('\n')
                }
                // checksum dihitung atas semua baris SEBELUM baris ini, join "\n"
                // (tanpa trailing newline — simetris dengan recompute di import).
                append("$CSV_CHECKSUM_PREFIX${checksumOf(toString().trimEnd('\n'))}\n")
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
     *
     * [legacyMasterKey] = FLOP_SECRETS_KEY untuk file Node LAMA yang field
     * rahasianya masih enc:v1 (key = master key env, bukan keystorePassword).
     * Null bila file tidak punya entri v1.
     */
    fun importFromText(
        text: String,
        existing: List<Wallet>,
        legacyMasterKey: String? = null,
    ): Pair<List<Wallet>, ImportResult> {
        val ctx = ImportCtx(existing)
        val trimmed = text.trim()
        when {
            trimmed.isEmpty() -> ctx.error("teks import kosong")
            trimmed.startsWith("[") || trimmed.startsWith("{") -> importJson(trimmed, ctx, legacyMasterKey)
            else -> importLines(text, ctx)
        }
        return ctx.result()
    }

    /** JSON: root array, object wrapper flop-wallets/2, atau object yang
     *  salah satu field-nya array wallet. Checksum wrapper (bila ada)
     *  divalidasi dulu — file setengah-tulis ditolak utuh dengan pesan jelas. */
    private fun importJson(text: String, ctx: ImportCtx, legacyMasterKey: String?) {
        val root = try {
            jsonLoose.parseToJsonElement(text)
        } catch (e: Exception) {
            ctx.error("JSON tidak valid: ${e.message}")
            return
        }
        // v1.13: wrapper {"format","count","sha256","wallets":[…]} — validasi
        // integritas SEBELUM wallet dibaca (backward compat: tanpa sha256
        // wrapper diterima apa adanya; array root lama juga tetap jalan).
        if (root is JsonObject && root.keys.containsAll(listOf("format", "wallets"))) {
            val sha = (root["sha256"] as? JsonPrimitive)?.content
            if (sha != null) {
                val actual = checksumOf(jsonLoose.parseToJsonElement(root["wallets"].toString()).toString())
                if (!sha.equals(actual, ignoreCase = true)) {
                    ctx.error("checksum export tidak cocok — file rusak/tidak utuh (SHA-256 beda). " +
                        "Ekspor ulang dari sumber aslinya.")
                    return
                }
            }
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
                    importJsonWallet(obj, "JSON #$idx", ctx, legacyMasterKey)
                }
            }
        }
    }

    /** Import satu object wallet dari JSON — field dibaca longgar, unknown keys diabaikan. */
    private fun importJsonWallet(obj: JsonObject, label: String, ctx: ImportCtx, legacyMasterKey: String?) {
        // v1.14 (spec main.js §3 walletFromStorage): keystorePassword file Node
        // disimpan PLAINTEXT, tapi file lama bisa membawa keystorePassword yang
        // masih enc:v1 (didekripsi dengan FLOP_SECRETS_KEY, bukan dirinya).
        val rawPw = obj.str("keystorePassword")
        val (password, errPw) = resolveKeystorePassword(rawPw, legacyMasterKey, "$label: keystorePassword")
        if (errPw != null) {
            ctx.skip(errPw)
            return
        }
        val (mnemonic, errMn) = decodeSecret(obj.str("mnemonic"), password, legacyMasterKey, "$label: mnemonic")
        if (errMn != null) {
            ctx.skip(errMn)
            return
        }
        val (didPrivateKey, errDid) = decodeSecret(obj.str("didPrivateKey"), password, legacyMasterKey, "$label: didPrivateKey")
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
        val derivation = obj.int("derivation")
        if (isDuplicate(address, mnemonic, derivation, ctx)) {
            ctx.skip()
            return
        }
        ctx.accept(
            Wallet(
                id = ctx.allocateId(obj.int("id")),
                mnemonic = mnemonic,
                derivation = derivation,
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
     * keystorePassword dari file: plaintext dipakai apa adanya; enc:v1 didekripsi
     * dengan kunci legacy FLOP_SECRETS_KEY (spec main.js §3 walletFromStorage);
     * enc:v2 tidak bisa didekripsi (key v2 diturunkan dari password itu sendiri)
     * → error jelas. Return (password, null) bila sukses, (null, pesan) bila
     * wallet harus di-skip. Password memang absen → (null, null).
     */
    private fun resolveKeystorePassword(
        raw: String?,
        masterKey: String?,
        label: String,
    ): Pair<String?, String?> {
        if (raw == null) return null to null
        if (SecretCipher.isEncryptedV1(raw)) {
            if (masterKey.isNullOrBlank()) {
                return null to "$label terenkripsi enc:v1 (skema lama) — isi kunci legacy FLOP_SECRETS_KEY untuk impor"
            }
            return try {
                SecretCipher.decryptV1(raw, masterKey) to null
            } catch (e: IllegalArgumentException) {
                // Format kunci legacy invalid — pesan kunci dibawa apa adanya.
                null to (e.message ?: "$label kunci legacy tidak valid")
            } catch (e: Exception) {
                null to "$label gagal dekripsi enc:v1 (kunci legacy salah atau file rusak)"
            }
        }
        if (SecretCipher.isEncryptedV2(raw)) {
            return null to "$label terenkripsi enc:v2 tidak didukung — keystorePassword harus plaintext (hex-64) di file"
        }
        return raw to null
    }

    /**
     * Dekripsi field rahasia bila berformat terenkripsi. enc:v2 → key dari
     * keystorePassword (paritas main.js §3); enc:v1 → key dari MASTER KEY
     * FLOP_SECRETS_KEY (main.js: v1 "BUKAN dari keystorePassword"). Null bila
     * field absen. Return (value, null) bila sukses, (null, pesan) bila wallet
     * harus di-skip (terenkripsi tanpa password/kunci, atau gagal dekripsi).
     */
    private fun decodeSecret(
        raw: String?,
        password: String?,
        masterKey: String?,
        label: String,
    ): Pair<String?, String?> {
        if (raw == null) return null to null
        if (!SecretCipher.isEncrypted(raw)) return raw to null
        if (SecretCipher.isEncryptedV1(raw)) {
            if (masterKey.isNullOrBlank()) {
                return null to "$label terenkripsi enc:v1 (skema lama) — isi kunci legacy FLOP_SECRETS_KEY untuk impor"
            }
            return try {
                SecretCipher.decryptV1(raw, masterKey) to null
            } catch (e: IllegalArgumentException) {
                // Format kunci legacy invalid — pesan kunci (mis. "FLOP_SECRETS_KEY
                // harus hex-64 …") dibawa apa adanya ke UI, bukan disamarkan.
                null to (e.message ?: "$label kunci legacy tidak valid")
            } catch (e: Exception) {
                null to "$label gagal dekripsi enc:v1 (kunci legacy salah atau file rusak)"
            }
        }
        if (password == null) return null to "$label terenkripsi tapi keystorePassword tidak ada di file"
        return try {
            SecretCipher.decrypt(raw, password) to null
        } catch (e: Exception) {
            // v1.13 (audit 05 P1-3): pesan generik — raw AEADException.message
            // (detail internal GCM) tidak dibawa ke UI (bisa jadi oracle format).
            null to "$label gagal dekripsi (password salah atau file rusak)"
        }
    }

    /** Non-JSON: CSV per baris + baris mnemonic polos. Pemisah baris CRLF aman
     *  (tiap baris di-trim). Baris `# checksum: …` (v1.13) divalidasi terhadap
     *  isi baris lainnya; salah → file ditolak utuh (bukan per-baris senyap). */
    private fun importLines(text: String, ctx: ImportCtx) {
        // Pisahkan baris checksum (bila ada) dan validasi isinya dulu.
        // Reccompute = semua baris lain join "\n" tanpa trailing newline —
        // persis rumus export (toString().trimEnd('\n')).
        val allLines = text.lines()
        val checksumLineIdx = allLines.indexOfFirst { it.trim().startsWith(CSV_CHECKSUM_PREFIX) }
        if (checksumLineIdx >= 0) {
            val expected = allLines[checksumLineIdx].trim()
                .removePrefix(CSV_CHECKSUM_PREFIX).trim()
            // dropLastWhile blank: lines() pada file ber-trailing-newline
            // menghasilkan elemen "" di akhir — tanpa ini body berbeda dari
            // payload export (yang di-trimEnd '\n') → checksum SELALU dianggap
            // tak cocok pada file hasil export sendiri (roundtrip gagal).
            val body = allLines.filterIndexed { i, _ -> i != checksumLineIdx }
                .dropLastWhile { it.isBlank() }
                .joinToString("\n")
            val actual = checksumOf(body)
            if (!expected.equals(actual, ignoreCase = true)) {
                ctx.error("checksum export tidak cocok — file rusak/tidak utuh (SHA-256 beda). " +
                    "Ekspor ulang dari sumber aslinya.")
                return
            }
        }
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
        val derivation = fields[2].trim().toIntOrNull()
        if (isDuplicate(address, mnemonic, derivation, ctx)) {
            ctx.skip()
            return
        }
        ctx.accept(
            Wallet(
                id = ctx.allocateId(fields[0].trim().toIntOrNull()),
                mnemonic = mnemonic,
                derivation = derivation,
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
        if (isDuplicate(address, mnemonic, null, ctx)) {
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

    /**
     * Duplikat bila address sama, ATAU pasangan (mnemonic, derivation) sudah ada.
     * Mnemonic SAJA tidak cukup menandai duplikat: file master/derivasi Node
     * memakai satu master mnemonic untuk banyak wallet dengan derivation
     * berbeda (spec main.js §4/§5) dan semuanya wallet sah yang harus diimpor.
     * Derivation null adalah kunci yang sah (mode one-seed: mnemonic = wallet
     * itu sendiri). Dua entri ber-mnemonic sama dengan derivation sama pun
     * tentu address-nya sama, jadi tetap tertangkap dedup address.
     */
    private fun isDuplicate(address: String, mnemonic: String?, derivation: Int?, ctx: ImportCtx): Boolean =
        address in ctx.seenAddress ||
            (mnemonic != null && ctx.seenMnDeriv.containsKey(mnemonic) && ctx.seenMnDeriv[mnemonic] == derivation)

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
        // v1.14: (mnemonic → derivation) — mnemonic saja tidak menandai duplikat
        // (file master/derivasi Node: satu master mnemonic, derivation beda).
        // Derivation null adalah kunci sah (mode one-seed).
        val seenMnDeriv: MutableMap<String, Int?> = mutableMapOf<String, Int?>().apply {
            existing.filter { it.mnemonic != null }.forEach { put(it.mnemonic!!, it.derivation) }
        }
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
            wallet.mnemonic?.let { seenMnDeriv[it] = wallet.derivation }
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
