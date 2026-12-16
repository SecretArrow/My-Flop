package com.flop.airdrop

import com.flop.airdrop.engine.RootShellTransport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.17 — cache DENIED probe root ber-TTL:
 *  - DENIED + belum lewat TTL → jangan probe ulang (hindari spam `su`).
 *  - DENIED + melewati TTL (30s) → probe ulang (grant Magisk belakangan
 *    terdeteksi tanpa restart app; dulu DENIED tercache selamanya).
 *  - AVAILABLE / UNKNOWN → tidak pernah "kedaluwarsa" (AVAILABLE stabil;
 *    UNKNOWN berarti belum pernah di-probe — jalan probe).
 *
 * Keputusan diuji lewat fungsi murni [RootShellTransport.deniedCacheExpired]
 * (waktu & TTL di-inject) — `su` nyata tidak bisa dijalankan di JVM test.
 */
class RootProbeTtlTest {

    @Test
    fun `DENIED sebelum TTL tidak di-probe ulang`() {
        assertFalse(
            RootShellTransport.deniedCacheExpired(
                state = "DENIED", lastProbeAtMs = 100_000, nowMs = 100_000 + 29_999))
    }

    @Test
    fun `DENIED setelah TTL di-probe ulang`() {
        assertTrue(
            RootShellTransport.deniedCacheExpired(
                state = "DENIED", lastProbeAtMs = 100_000, nowMs = 100_000 + 30_000))
    }

    @Test
    fun `AVAILABLE tidak pernah kedaluwarsa`() {
        assertFalse(
            RootShellTransport.deniedCacheExpired(
                state = "AVAILABLE", lastProbeAtMs = 0, nowMs = Long.MAX_VALUE / 2))
    }

    @Test
    fun `UNKNOWN tidak dianggap kedaluwarsa (belum pernah di-probe)`() {
        assertFalse(
            RootShellTransport.deniedCacheExpired(
                state = "UNKNOWN", lastProbeAtMs = 0, nowMs = 1_000_000))
    }

    @Test
    fun `TTL custom dihormati (0 = langsung kedaluwarsa)`() {
        assertTrue(
            RootShellTransport.deniedCacheExpired(
                state = "DENIED", lastProbeAtMs = 500, nowMs = 500, ttlMs = 0))
        assertFalse(
            RootShellTransport.deniedCacheExpired(
                state = "DENIED", lastProbeAtMs = 500, nowMs = 500 + 60_000, ttlMs = 120_000))
    }

    @Test
    fun `konstanta v1_17 - timeout probe 15 detik dan TTL 30 detik`() {
        assertTrue(
            "popup Magisk butuh waktu dijawab — timeout lama 5s terlalu pendek",
            RootShellTransport.PROBE_TIMEOUT_MS == 15_000L)
        assertTrue(
            "cache DENIED tidak boleh permanen — TTL 30s",
            RootShellTransport.DENIED_TTL_MS == 30_000L)
    }
}
