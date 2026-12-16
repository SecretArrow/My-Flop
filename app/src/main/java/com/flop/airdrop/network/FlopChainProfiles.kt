package com.flop.airdrop.network

/**
 * FlopChainProfiles (v1.8) — sumber kebenaran tunggal konstanta chain FLOP di
 * app, MIRROR dari `@flop-labs/sdk` 0.17.2 (`dist/chain.js` — di-diff vs
 * 0.17.1: profil IDENTIK, tidak ada perubahan RPC/gateway/genesis):
 * FLOP_NETWORK_PROFILES, FLOP_SS58_FORMAT=42, FLOP_DECIMALS=18,
 * FLOP_TOKEN_SYMBOL="FLOP", expectedGenesisHash testnet dipin
 * "pin-before-live" (0x918abd…d800).
 *
 * Catatan runtime (v1.17.6): testnet & devnet live kini spec 1014057
 * (transactionVersion 2) — extrinsic signing kini MENUNTUT CheckMetadataHash
 * + compact length-prefix saat submit (lihat TransferEngine). Runtime lama
 * 1014049 (golden lama) tidak lagi dipakai node live.
 *
 * Workflow pembaruan SDK (README "Pembaruan SDK flop-labs"):
 *  1. `npm view @flop-labs/sdk version` → bila beda dari [PINNED_SDK_VERSION],
 *     unduh tarball & bandingkan dist/chain.js dengan file ini.
 *  2. Sesuaikan profil/SS58/decimals/genesis + naikkan [PINNED_SDK_VERSION].
 *  3. CI sentinel (sdk-compat.yml) mengecek npm tiap Senin & buka issue bila
 *     ada versi baru — jangan sampai app tertinggal dari SDK resmi.
 */
object FlopChainProfiles {

    /** Versi @flop-labs/sdk yang profil di bawah ini MIRROR-kan (dist/chain.js). */
    const val PINNED_SDK_VERSION = "0.17.2"

    /** SS58 address prefix untuk akun FLOP (substrate generic) — SDK: FLOP_SS58_FORMAT. */
    const val SS58_FORMAT = 42

    /** Decimals token: 1 FLOP = 10^18 raw — SDK: FLOP_DECIMALS. */
    const val DECIMALS = 18

    /** Simbol token — SDK: FLOP_TOKEN_SYMBOL. */
    const val TOKEN_SYMBOL = "FLOP"

    /** SLIP-44 coin type (derivation hardware wallet) — SDK: FLOP_SLIP44. */
    const val SLIP44 = 354

    /**
     * Genesis hash testnet resmi (blok nol rilis enam-founder) — dipakai app
     * sebagai default `genesisHash` (SDK: D10_FAUCET_GENESIS_HASH / faucet.js).
     */
    const val TESTNET_GENESIS_HASH =
        "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800"

    /** Jaringan FLOP yang dikenali — SDK: FLOP_NETWORK_PROFILES keys. */
    enum class Network { LOCAL, DEVNET, TESTNET, MAINNET }

    /** Profil jaringan — mirror SDK FLOP_NETWORK_PROFILES per jaringan. */
    data class Profile(
        val network: Network,
        /** "live" | "planned" — status di SDK. */
        val status: String,
        val rpc: String,
        val gateway: String,
        val broker: String?,
        val faucet: String?,
        /** Kebijakan pin genesis di SDK ("pin-before-live" / "compare-services"). */
        val genesisPolicy: String,
        /** Genesis hash yang diharapkan (hanya testnet meminnya saat SDK 0.17.1). */
        val expectedGenesisHash: String? = null,
    )

    /** RPC default app — SDK profil testnet (app berjalan di testnet FLOP). */
    val DEFAULT_RPC_URL get() = TESTNET.rpc

    /** Faucet default app — SDK profil testnet. */
    val DEFAULT_FAUCET_URL get() = TESTNET.faucet!!

    /** Gateway devnet/testnet utk info tambahan. */
    val DEVNET = Profile(
        network = Network.DEVNET,
        status = "live",
        rpc = "wss://rpc.devnet.flop.network",
        gateway = "https://gateway.devnet.flop.network",
        broker = "https://broker.devnet.flop.network",
        faucet = "https://faucet.devnet.flop.network",
        genesisPolicy = "compare-services",
    )

    val TESTNET = Profile(
        network = Network.TESTNET,
        status = "live",
        rpc = "https://testnet.flop.network",
        gateway = "https://gateway.testnet.flop.network",
        broker = "https://broker.testnet.flop.network",
        faucet = "https://faucet.flop.network",
        genesisPolicy = "pin-before-live",
        expectedGenesisHash = TESTNET_GENESIS_HASH,
    )

    val MAINNET = Profile(
        network = Network.MAINNET,
        status = "planned",
        rpc = "wss://mainnet.flop.network",
        gateway = "https://gateway.mainnet.flop.network",
        broker = null,
        faucet = null,
        genesisPolicy = "pin-before-live",
    )

    val LOCAL = Profile(
        network = Network.LOCAL,
        status = "live",
        rpc = "ws://127.0.0.1:9944",
        gateway = "http://127.0.0.1:3200",
        broker = "http://127.0.0.1:3200",
        faucet = "http://127.0.0.1:3000",
        genesisPolicy = "compare-services",
    )

    /** Semua profil — urutan tampil di preset EndpointPane. */
    val ALL: List<Profile> = listOf(LOCAL, DEVNET, TESTNET, MAINNET)

    /**
     * Infer jaringan dari URL RPC — padanan SDK inferFlopNetwork: localhost →
     * LOCAL; host mengandung devnet/testnet/mainnet → jaringan tsb; selain itu null.
     */
    fun inferNetwork(rpc: String): Network? {
        val host = runCatching {
            java.net.URI(rpc.trim()).host?.lowercase()
        }.getOrNull() ?: return null
        return when {
            host == "127.0.0.1" || host == "localhost" || host == "::1" -> Network.LOCAL
            host == "node.ts.flop.network" || host.contains("devnet") -> Network.DEVNET
            host.contains("testnet") -> Network.TESTNET
            host.contains("mainnet") -> Network.MAINNET
            else -> null
        }
    }
}
