package com.flop.airdrop.data

import com.flop.airdrop.crypto.SecretCipher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Entitas wallet — kompatibel dengan wallets.json Node (spec 01 §1).
 * Field runtime nullable; null eksplisit ditulis (explicitNulls) agar
 * file tetap kompatibel dua arah dengan main.js.
 */
@Serializable
data class Wallet(
    val id: Int,
    var mnemonic: String? = null,
    val derivation: Int? = null,
    val address: String,
    val createdAt: String,
    var userAgent: String? = null,
    var keystorePassword: String = "",
    // DID fields
    var did: String? = null,
    var didPublicKey: String? = null,
    var didAddress: String? = null,
    var didPrivateKey: String? = null,
    var didCreatedAt: String? = null,
    // faucet runtime state
    var faucetStatus: String? = null,
    var faucetTxHash: String? = null,
    var faucetHttp: Int? = null,
    var faucetReason: String? = null,
    var faucetAttempts: Int? = null,
    var faucetRequests: Int? = null,
    var faucetLastAt: String? = null,
)

/** state.json — klaim faucet per address. */
@Serializable
data class WalletClaimState(
    var success: Boolean = false,
    var failed: Boolean = false,
    var pending: Boolean = false,
    var attempts: Int = 0,
    var requests: Int = 0,
    var txHash: String? = null,
    var http: Int? = null,
    var reason: String? = null,
    var lastAt: String? = null,
    var lastSignatureError: String? = null,
)

/** run_state.json — checkpoint worker faucet (spec 02 §7). */
@Serializable
data class RunState(
    var status: String = "stopped", // running | paused | stopped | completed
    var cursor: Int = 0,
    var processed: Int = 0,
    var total: Int = 0,
    var cycle: Int = 1,
    var batch: Int = 0,
    var lastAddress: String? = null,
    var updatedAt: String? = null,
    var startedAt: String? = null,
    var interrupted: Boolean = false,
    var note: String? = null,
)

/** balances.json entry. */
@Serializable
data class BalanceEntry(
    val address: String,
    val raw: String? = null,
    val flop: String? = null,
    val error: String? = null,
)

/** Satu run sesi agent / faucet untuk agent_runs.jsonl + agent_sessions.json. */
@Serializable
data class AgentRunRecord(
    val id: Int,
    val runId: String,
    val address: String,
    val startedAt: String,
    var endedAt: String? = null,
    var kind: String = "session", // session | starter | refill
    var status: String = "running",
    var miner: String? = null,
    var spendFlop: Double? = null,
    var voucherDelta: Double? = null,
    var error: String? = null,
)

/** vouchers.json per-address (merge, error tidak menghapus data sukses). */
@Serializable
data class VoucherWalletEntry(
    var id: Int? = null,
    var voucherFlop: Double? = null,
    var checkedAt: String? = null,
    var lastGoodAt: String? = null,
    var lastError: String? = null,
    var streams: Int? = null,
    var head: String? = null,
)

/** Format JSON kompatibel Node: null eksplisit, pretty print. */
val flopJson: Json = Json {
    explicitNulls = true
    ignoreUnknownKeys = true
    encodeDefaults = false
    prettyPrint = true
    prettyPrintIndent = "  "
}

/**
 * Helper mapping storage <-> memory: encrypt/decrypt field rahasia.
 */
object WalletCrypto {
    val SECRET_FIELDS = listOf("mnemonic", "didPrivateKey")

    fun toStorage(wallet: Wallet): Wallet {
        for (f in SECRET_FIELDS) {
            when (f) {
                "mnemonic" -> wallet.mnemonic = wallet.mnemonic?.let { enc(it, wallet.keystorePassword) }
                "didPrivateKey" -> wallet.didPrivateKey = wallet.didPrivateKey?.let { enc(it, wallet.keystorePassword) }
            }
        }
        return wallet
    }

    fun fromStorage(wallet: Wallet): Wallet {
        for (f in SECRET_FIELDS) {
            when (f) {
                "mnemonic" -> wallet.mnemonic = wallet.mnemonic?.let { dec(it, wallet.keystorePassword) }
                "didPrivateKey" -> wallet.didPrivateKey = wallet.didPrivateKey?.let { dec(it, wallet.keystorePassword) }
            }
        }
        return wallet
    }

    private fun enc(value: String, password: String): String =
        if (SecretCipher.isEncrypted(value)) value
        else SecretCipher.encrypt(value, password)

    private fun dec(value: String, password: String): String {
        // v1.14 (spec main.js §3): field enc:v1 (file Node lama yang di-copy
        // manual ke filesDir) tidak bisa didekripsi dengan keystorePassword —
        // key v1 = FLOP_SECRETS_KEY. Gagal JUJUR dengan petunjuk perbaikan
        // (impor ulang via tab Wallets mengisi kolom kunci legacy → migrasi
        // otomatis ke enc:v2), jangan senyap-senyap dianggap rusak.
        if (SecretCipher.isEncryptedV1(value)) {
            throw IllegalStateException(
                "field wallets.json masih enc:v1 (skema lama Node) — key v1 = " +
                    "FLOP_SECRETS_KEY, bukan keystorePassword. Impor ulang file lewat " +
                    "tab Wallets (isi kolom 'FLOP_SECRETS_KEY legacy') untuk migrasi " +
                    "otomatis ke enc:v2."
            )
        }
        return if (SecretCipher.isEncrypted(value)) SecretCipher.decrypt(value, password)
        else value
    }
}
