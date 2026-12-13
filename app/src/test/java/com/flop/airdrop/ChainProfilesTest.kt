package com.flop.airdrop

import com.flop.airdrop.network.FlopChainProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ChainProfilesTest (v1.8) — mengunci mirror @flop-labs/sdk 0.17.1:
 * dist/chain.js FLOP_NETWORK_PROFILES + FLOP_SS58_FORMAT/DECIMALS/SYMBOL/SLIP44
 * + faucet.js D10_FAUCET_GENESIS_HASH. Bila test ini gagal setelah memperbarui
 * PINNED_SDK_VERSION tanpa menyesuaikan profil, berarti mirror tidak lengkap.
 */
class ChainProfilesTest {

    @Test
    fun `profil testnet cocok SDK`() {
        val t = FlopChainProfiles.TESTNET
        assertEquals("https://testnet.flop.network", t.rpc)
        assertEquals("https://faucet.flop.network", t.faucet)
        assertEquals("https://gateway.testnet.flop.network", t.gateway)
        assertEquals("live", t.status)
        assertEquals("pin-before-live", t.genesisPolicy)
        assertEquals(FlopChainProfiles.TESTNET_GENESIS_HASH, t.expectedGenesisHash)
    }

    @Test
    fun `profil devnet cocok SDK`() {
        val d = FlopChainProfiles.DEVNET
        assertEquals("wss://rpc.devnet.flop.network", d.rpc)
        assertEquals("https://faucet.devnet.flop.network", d.faucet)
        assertEquals("compare-services", d.genesisPolicy)
        assertNull(d.expectedGenesisHash)
    }

    @Test
    fun `mainnet planned tanpa faucet`() {
        val m = FlopChainProfiles.MAINNET
        assertEquals("planned", m.status)
        assertNull(m.faucet)
        assertEquals("wss://mainnet.flop.network", m.rpc)
    }

    @Test
    fun `konstanta token cocok SDK`() {
        assertEquals(42, FlopChainProfiles.SS58_FORMAT)
        assertEquals(18, FlopChainProfiles.DECIMALS)
        assertEquals("FLOP", FlopChainProfiles.TOKEN_SYMBOL)
        assertEquals(354, FlopChainProfiles.SLIP44)
    }

    @Test
    fun `genesis testnet dipin 0x918abd`() {
        assertEquals(
            "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
            FlopChainProfiles.TESTNET_GENESIS_HASH,
        )
    }

    @Test
    fun `infer jaringan padanan inferFlopNetwork SDK`() {
        assertEquals(
            FlopChainProfiles.Network.DEVNET,
            FlopChainProfiles.inferNetwork("wss://rpc.devnet.flop.network"),
        )
        assertEquals(
            FlopChainProfiles.Network.TESTNET,
            FlopChainProfiles.inferNetwork("https://testnet.flop.network"),
        )
        assertEquals(
            FlopChainProfiles.Network.MAINNET,
            FlopChainProfiles.inferNetwork("wss://mainnet.flop.network"),
        )
        assertEquals(
            FlopChainProfiles.Network.LOCAL,
            FlopChainProfiles.inferNetwork("ws://127.0.0.1:9944"),
        )
        // node.ts.flop.network → devnet (alias CLI di SDK).
        assertEquals(
            FlopChainProfiles.Network.DEVNET,
            FlopChainProfiles.inferNetwork("wss://node.ts.flop.network"),
        )
        assertNull(FlopChainProfiles.inferNetwork("https://example.com"))
        assertNull(FlopChainProfiles.inferNetwork("bukan-url"))
    }

    @Test
    fun `semua profil unik RPC dan network lengkap`() {
        assertEquals(4, FlopChainProfiles.ALL.size)
        assertEquals(4, FlopChainProfiles.ALL.map { it.network }.toSet().size)
        assertEquals(4, FlopChainProfiles.ALL.map { it.rpc }.toSet().size)
    }

    @Test
    fun `default app dari profil testnet SDK`() {
        assertEquals(FlopChainProfiles.TESTNET.rpc, FlopChainProfiles.DEFAULT_RPC_URL)
        assertEquals(FlopChainProfiles.TESTNET.faucet, FlopChainProfiles.DEFAULT_FAUCET_URL)
    }

    @Test
    fun `pin versi SDK wajib format semver`() {
        // Format x.y.z — sentinel CI membaca nilai ini & bandingkan dengan npm.
        assertTrue(
            FlopChainProfiles.PINNED_SDK_VERSION.matches(Regex("""\d+\.\d+\.\d+""")),
        )
    }
}
