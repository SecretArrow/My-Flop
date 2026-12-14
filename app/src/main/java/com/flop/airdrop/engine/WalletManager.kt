package com.flop.airdrop.engine

import com.flop.airdrop.crypto.DidKey
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.crypto.KeyPairFlop
import com.flop.airdrop.crypto.Sr25519Keyring
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.Wallet
import kotlinx.serialization.builtins.ListSerializer
import java.security.SecureRandom
import java.time.Instant

/**
 * Manajemen wallet — port ensureWallets/importWallets/main menu 1/2/3 (spec 01 §2).
 * Termasuk: generate (mnemonic unik atau master//N), DID autogen, user-agent
 * assignment, keystorePassword backfill, backup, pair cache.
 */
class WalletManager(
    private val store: JsonStore,
    private val settings: AppSettings,
) {
    private val keyring = Sr25519Keyring()
    private val random = SecureRandom()
    // v1.11.1 (audit 02 P2): ConcurrentHashMap — pairOf dipanggil dari banyak
    // thread (faucet worker Dispatchers paralel, singleClaim autorun, recovery,
    // manual ops). HashMap biasa race korupsi under concurrent put.
    private val pairCache = java.util.concurrent.ConcurrentHashMap<String, KeyPairFlop>()

    /** Pair sr25519 wallet (cache per address). */
    fun pairOf(wallet: Wallet): KeyPairFlop {
        pairCache[wallet.address]?.let { return it }
        val junctions = wallet.derivation?.let { listOf(it.toString()) } ?: emptyList()
        val pair = keyring.keyPairFromMnemonic(wallet.mnemonic ?: "", junctions)
        check(pair.address == wallet.address) {
            "alamat derive tidak cocok dengan wallets: ${pair.address} != ${wallet.address}"
        }
        pairCache[wallet.address] = pair
        return pair
    }

    /** MiniSecret (seed DID ed25519 & keystore). */
    fun miniSecretOf(wallet: Wallet): ByteArray =
        keyring.mnemonicToMiniSecret(wallet.mnemonic ?: throw IllegalStateException("wallet tanpa mnemonic"))

    fun randomHex64(): String = Hashing.toHex(ByteArray(32).also { random.nextBytes(it) })

    /**
     * Generate wallet baru — mode one-seed: mnemonic unik; mode master: mnemonic
     * sama + derivation //N. DID dibuat bila didAutogen. UA di-assign dari pool
     * useragents.txt (atau synthetis Chrome mobile).
     */
    fun createWallet(id: Int, masterMnemonic: String?, oneSeedPerWallet: Boolean, derivationIndex: Int?, userAgents: List<String>, usedUa: MutableSet<String>): Wallet {
        val mnemonic: String
        val derivation: Int?
        if (!oneSeedPerWallet && masterMnemonic != null) {
            mnemonic = masterMnemonic
            derivation = derivationIndex ?: id
        } else {
            mnemonic = keyring.generateMnemonic()
            derivation = null
        }
        val junctions = derivation?.let { listOf(it.toString()) } ?: emptyList()
        val pair = keyring.keyPairFromMnemonic(mnemonic, junctions)
        val ua = pickUserAgent(userAgents, usedUa)
        val w = Wallet(
            id = id,
            mnemonic = mnemonic,
            derivation = derivation,
            address = pair.address,
            createdAt = Instant.now().toString(),
            userAgent = ua,
            keystorePassword = randomHex64(),
        )
        return w
    }

    fun attachDid(wallet: Wallet, storePrivateKey: Boolean): Wallet {
        val fields = DidKey.buildDidFields(
            walletAddress = wallet.address,
            miniSecret = miniSecretOf(wallet),
            derivation = wallet.derivation?.toString(),
            storePrivateKey = storePrivateKey,
            nowMs = System.currentTimeMillis(),
        )
        wallet.did = fields["did"]
        wallet.didPublicKey = fields["didPublicKey"]
        wallet.didAddress = fields["didAddress"]
        wallet.didPrivateKey = fields["didPrivateKey"]
        wallet.didCreatedAt = fields["didCreatedAt"]
        return wallet
    }

    fun pickUserAgent(pool: List<String>, used: MutableSet<String>): String {
        val available = pool.filter { it !in used }
        if (available.isNotEmpty()) {
            val ua = available[random.nextInt(available.size)]
            used.add(ua)
            return ua
        }
        // synthetis Chrome mobile Android
        val major = 120 + random.nextInt(22)
        val build = 5000 + random.nextInt(4000)
        val ua = "Mozilla/5.0 (Linux; Android 14; SM-S9${random.nextInt(10)}B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major}.0.0.0 Mobile Safari/537.36"
        used.add(ua)
        return ua
    }

    /** ensureWallets: isi sampai walletCount (backup bila overwrite). */
    fun ensureWallets(
        targetCount: Int,
        oneSeedPerWallet: Boolean,
        masterMnemonic: String?,
        didAutogen: Boolean,
        didStorePrivateKey: Boolean,
        backup: Boolean,
    ): List<Wallet> {
        val wallets = store.loadWallets()
        // v1.13 (audit 03 NEEDS-INTEGRATOR): wallets.json korup terdeteksi —
        // seed lama masih bisa diselamatkan dari file .corrupt-*. JANGAN
        // regen diam-diam (akan mengganti seed lama); gagal jujur supaya
        // user pulihkan/import dulu.
        if (store.lastCorruptFile == store.walletsFile.name) {
            throw IllegalStateException(
                "wallets.json korup terdeteksi — pemulihan manual diperlukan " +
                    "(lihat ${store.lastCorruptFile}.corrupt-*); generate ulang akan " +
                    "mengganti seed lama. Pulihkan/import dulu, lalu coba lagi."
            )
        }
        if (wallets.size > 0 && backup) store.backupTimestamped(store.walletsFile)
        if (wallets.size >= targetCount) return wallets

        val userAgents = if (store.userAgentsFile.exists())
            store.userAgentsFile.readLines().filter { it.isNotBlank() }.take(1000)
        else emptyList()
        val usedUa: MutableSet<String> = wallets.mapNotNull { it.userAgent }.toMutableSet()

        var nextId = (wallets.maxOfOrNull { it.id } ?: -1) + 1
        while (wallets.size < targetCount) {
            val w = createWallet(nextId, masterMnemonic, oneSeedPerWallet, null, userAgents, usedUa)
            if (didAutogen) attachDid(w, didStorePrivateKey)
            wallets.add(w)
            nextId++
        }
        store.saveWallets(wallets)
        LogHub.ok("wallet siap: ${wallets.size} total")
        return wallets
    }

    /** Import dari teks: mendukung mnemonic per baris, JSON array, CSV mnemonic,address. */
    fun importFromText(
        text: String,
        existing: MutableList<Wallet>,
        didAutogen: Boolean,
        didStorePrivateKey: Boolean,
    ): Pair<Int, Int> { // (imported, skipped)
        var imported = 0
        var skipped = 0
        val existingAddr = existing.map { it.address }.toMutableSet()
        val existingMn: MutableSet<String> =
            existing.mapNotNull { it.mnemonic }.toMutableSet()
        var nextId = (existing.maxOfOrNull { it.id } ?: -1) + 1
        val usedUa: MutableSet<String> = existing.mapNotNull { it.userAgent }.toMutableSet()

        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        for (line in lines) {
            var mnemonic = line
            var addressOverride: String? = null
            if (line.startsWith("[") || line.startsWith("{")) {
                // JSON — ambil elemen mnemonic
                try {
                    val els = kotlinx.serialization.json.Json.parseToJsonElement(
                        if (line.startsWith("[")) line else "[$line]"
                    )
                    val items = els as? kotlinx.serialization.json.JsonArray ?: continue
                    for (el in items) {
                        val obj = el as? kotlinx.serialization.json.JsonObject ?: continue
                        val m = obj["mnemonic"]?.toString()?.trim('"') ?: continue
                        doImport(m, obj["address"]?.toString()?.trim('"'), nextId, existingAddr, existingMn, usedUa, didAutogen, didStorePrivateKey)?.let {
                            existing.add(it.first); nextId = it.second; imported++
                        } ?: skipped++
                    }
                    continue
                } catch (e: Exception) { skipped++; continue }
            }
            // CSV: mnemonic,address?
            if (line.contains(',')) {
                val parts = line.split(',')
                mnemonic = parts[0].trim()
                addressOverride = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            }
            val res = doImport(mnemonic, addressOverride, nextId, existingAddr, existingMn, usedUa, didAutogen, didStorePrivateKey)
            if (res != null) { existing.add(res.first); nextId = res.second; imported++ }
            else skipped++
        }
        if (imported > 0) store.saveWallets(existing)
        return imported to skipped
    }

    private fun doImport(
        mnemonic: String,
        addressOverride: String?,
        nextId: Int,
        existingAddr: MutableSet<String>,
        existingMn: MutableSet<String>,
        usedUa: MutableSet<String>,
        didAutogen: Boolean,
        didStorePrivateKey: Boolean,
    ): Pair<Wallet, Int>? {
        val words = mnemonic.split(Regex("\\s+"))
        if (words.size !in setOf(12, 15, 18, 21, 24)) return null
        try {
            val pair = keyring.keyPairFromMnemonic(mnemonic)
            if (addressOverride != null && addressOverride != pair.address) return null
            if (pair.address in existingAddr || mnemonic in existingMn) return null
            val w = Wallet(
                id = nextId,
                mnemonic = mnemonic,
                derivation = null,
                address = pair.address,
                createdAt = Instant.now().toString(),
                userAgent = pickUserAgent(emptyList(), usedUa),
                keystorePassword = randomHex64(),
            )
            if (didAutogen) attachDid(w, didStorePrivateKey)
            existingAddr.add(pair.address)
            existingMn.add(mnemonic)
            return w to (nextId + 1)
        } catch (e: Exception) {
            return null
        }
    }

    /** Generate DID untuk wallet yang belum punya (menu 3). */
    fun generateMissingDids(wallets: MutableList<Wallet>, storePrivateKey: Boolean): Triple<Int, Int, Int> {
        var generated = 0; var already = 0; var failed = 0
        for (w in wallets) {
            if (w.did != null) { already++; continue }
            try {
                attachDid(w, storePrivateKey)
                generated++
            } catch (e: Exception) {
                failed++
                LogHub.fail("DID #${w.id}: ${e.message}")
            }
        }
        if (generated > 0) store.saveWallets(wallets)
        return Triple(generated, already, failed)
    }
}
