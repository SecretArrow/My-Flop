package com.flop.airdrop

import android.content.Context
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.IpGuard
import com.flop.airdrop.network.FlopNetwork
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit test SEMANTIK INTI IpGuard — acquire/release/onIpRotated (fitur
 * "1 IP = 1 wallet"). Sebelum audit ini hanya IpGuard.guardActive (gate murni)
 * yang teruji di IpGuardGateTest; jalur pemblokiran yang benar-benar mem-SKIP
 * wallet kedua pada IP sama TIDAK pernah teruji — padahal inilah proteksi
 * anti multi-account/ratelimit faucet (terkait audit 03: risiko flag server).
 *
 * Strategi (pola SpendJournalTest + IpGuardGateTest):
 *  - Context mockk relaxed dengan filesDir → TemporaryFolder (persistence
 *    ip_guard.json nyata, tanpa Android framework).
 *  - AppSettings mockk snapshot() → Snapshot(ipGuardEnabled=…).
 *  - FlopNetwork mockk fetchPublicIp → IP deterministik (tanpa request nyata).
 *  - IpGuard ASLI (bukan mock) supaya mutex + persistensi benar-benar teruji.
 */
class IpGuardAcquireTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val ipA = "203.0.113.7"
    private val addrA = "5GuardWalletAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val addrB = "5GuardWalletBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"

    private fun settings(ipGuard: Boolean): AppSettings {
        val m = mockk<AppSettings>()
        coEvery { m.snapshot() } returns AppSettings.Snapshot(
            ipGuardEnabled = ipGuard,
            airplaneOnlyForGuard = false,
            airplaneEnabled = false,
        )
        return m
    }

    private fun network(ip: String?): FlopNetwork = mockk<FlopNetwork>().also {
        coEvery { it.fetchPublicIp() } returns ip
    }

    private fun guard(dir: File, ip: String?, ipGuardEnabled: Boolean = true): IpGuard {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.filesDir } returns dir
        return IpGuard(ctx, settings(ipGuardEnabled), network(ip))
    }

    @Test
    fun `wallet pertama boleh acquire IP - wallet kedua IP sama di-SKIP`() = runBlocking {
        val g = guard(tmp.newFolder(), ipA)

        assertTrue("wallet A acquire pertama → boleh", g.acquire(addrA, "faucet"))
        assertFalse("wallet B IP sama → SKIP (1 IP = 1 wallet)", g.acquire(addrB, "faucet"))

        val s = g.state.value
        assertTrue("state enabled", s.enabled)
        assertEquals(ipA, s.currentIp)
        assertEquals("IP masih tercatat milik A", addrA, s.currentWallet)
        assertEquals("wallet B tercatat sebagai terblokir", 1, s.blocked.size)
        assertEquals(addrB, s.blocked.first().address)
        assertTrue("reason menyebut SKIP: ${s.lastBlockedReason}", s.lastBlockedReason!!.contains("SKIP"))
    }

    @Test
    fun `wallet pemilik IP boleh acquire ulang - refresh bukan blokir`() = runBlocking {
        val g = guard(tmp.newFolder(), ipA)
        assertTrue(g.acquire(addrA, "faucet"))
        assertTrue("wallet sama dengan pemilik → tetap boleh", g.acquire(addrA, "spend"))
    }

    @Test
    fun `release melepas IP - wallet lain bisa acquire setelahnya`() = runBlocking {
        val g = guard(tmp.newFolder(), ipA)
        assertTrue(g.acquire(addrA, "faucet"))

        g.release(addrA)

        assertNull("pemilik dilepas dari state", g.state.value.currentWallet)
        assertTrue("wallet B bebas setelah release", g.acquire(addrB, "faucet"))
    }

    @Test
    fun `onIpRotated reset assignment - wallet lain langsung boleh`() = runBlocking {
        val g = guard(tmp.newFolder(), ipA)
        assertTrue(g.acquire(addrA, "faucet"))
        assertFalse(g.acquire(addrB, "faucet"))

        g.onIpRotated()

        assertTrue("setelah rotasi IP, mapping bersih", g.acquire(addrB, "faucet"))
    }

    @Test
    fun `IP tidak diketahui offline - guard tidak memblokir`() = runBlocking {
        val g = guard(tmp.newFolder(), null)

        assertTrue("IP null → engine yang memutuskan, guard jangan blokir", g.acquire(addrA, "faucet"))
        assertTrue(g.state.value.enabled)
    }

    @Test
    fun `guard nonaktif via setting - acquire selalu boleh`() = runBlocking {
        val g = guard(tmp.newFolder(), ipA, ipGuardEnabled = false)

        assertTrue(g.acquire(addrA, "faucet"))
        assertTrue("guard OFF → wallet B juga boleh", g.acquire(addrB, "faucet"))
        assertFalse("state menandakan guard nonaktif", g.state.value.enabled)
    }
}
