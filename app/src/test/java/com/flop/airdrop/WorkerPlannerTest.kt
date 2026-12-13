package com.flop.airdrop

import com.flop.airdrop.engine.WorkerPlanner
import com.flop.airdrop.engine.WorkerPlanner.ClaimDecision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit test WORKER PLANNER (v1.6.0) — planner MURNI worker state-driven:
 * keputusan klaim per wallet ([WorkerPlanner.claimDecision]) dan jeda
 * siklus ([WorkerPlanner.nextCycleDelayMs]) diuji langsung TANPA mock /
 * coroutine (planner tanpa side-effect — pola WatchdogStateTest).
 *
 * Yang dibuktikan:
 *  1. Urutan evaluasi keputusan: saldo >= min → SKIP_BALANCE_OK
 *     (boundary 0.5 vs 0.5 ikut skip); claimedToday → SKIP_CLAIMED_TODAY;
 *     status terminal harian → SKIP_TERMINAL; backoff belum lewat →
 *     SKIP_BACKOFF; selain itu CLAIM.
 *  2. isTerminalStatus hanya true untuk daily_cap & spend_required
 *     ("ip_blocked" BUKAN terminal — layak retry, IP bisa berotasi).
 *  3. Jeda siklus: siklus dengan aksi → poll reaktif 5s (dibatasi
 *     interval bila interval setting lebih pendek); tanpa aksi →
 *     interval penuh; interval <= 0 di-coerce ke 1s.
 */
class WorkerPlannerTest {

    // ===== (1) saldo >= min → SKIP_BALANCE_OK =====

    @Test
    fun `saldo di atas minimum - skip karena saldo cukup`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 1.0, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_BALANCE_OK, d)
    }

    @Test
    fun `boundary saldo tepat sama dengan minimum 0_5 vs 0_5 - skip balance ok`() {
        // boundary: 0.5 >= 0.5 → saldo dianggap cukup, tidak klaim
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.5, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_BALANCE_OK, d)
    }

    @Test
    fun `saldo cukup menang atas semua kondisi lain - urutan evaluasi pertama`() {
        // saldo OK + sudah klaim + terminal + backoff belum lewat:
        // cek saldo dievaluasi duluan → SKIP_BALANCE_OK
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 9.9, minFlop = 0.5,
            claimedToday = true, status = "daily_cap", backoffElapsed = false,
        )
        assertEquals(ClaimDecision.SKIP_BALANCE_OK, d)
    }

    // ===== (2) saldo rendah & semua lolos → CLAIM =====

    @Test
    fun `saldo nol belum klaim tanpa status backoff lewat - claim`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.CLAIM, d)
    }

    @Test
    fun `saldo di bawah minimum walau masih ada sisa - claim`() {
        // 0.1 FLOP < 0.5 → tetap dianggap butuh klaim
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.1, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.CLAIM, d)
    }

    // ===== (3) claimedToday → SKIP_CLAIMED_TODAY =====

    @Test
    fun `sudah klaim hari ini - skip claimed today`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = true, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_CLAIMED_TODAY, d)
    }

    @Test
    fun `claimedToday menang atas terminal dan backoff - urutan kedua`() {
        // sudah klaim + status terminal + backoff belum lewat → claimedToday
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = true, status = "daily_cap", backoffElapsed = false,
        )
        assertEquals(ClaimDecision.SKIP_CLAIMED_TODAY, d)
    }

    // ===== (4) status terminal vs non-terminal =====

    @Test
    fun `status daily_cap - skip terminal`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = "daily_cap", backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_TERMINAL, d)
    }

    @Test
    fun `status spend_required - skip terminal`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = "spend_required", backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_TERMINAL, d)
    }

    @Test
    fun `status failed tidak terminal - tetap claim saat kondisi lain lolos`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = "failed", backoffElapsed = true,
        )
        assertEquals(ClaimDecision.CLAIM, d)
    }

    @Test
    fun `status ip_blocked tidak terminal - layak retry claim`() {
        // ip_blocked BUKAN terminal: IP bisa berotasi, retry tetap boleh
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = "ip_blocked", backoffElapsed = true,
        )
        assertEquals(ClaimDecision.CLAIM, d)
    }

    @Test
    fun `status null tidak terminal - lanjut ke keputusan lain`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = true,
        )
        assertEquals(ClaimDecision.CLAIM, d)
    }

    @Test
    fun `status success dengan claimedToday true - skip claimed today`() {
        // "success" tidak terminal, tapi wallet sudah klaim hari ini →
        // keputusan berhenti di claimedToday (bukan terminal).
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = true, status = "success", backoffElapsed = true,
        )
        assertEquals(ClaimDecision.SKIP_CLAIMED_TODAY, d)
    }

    // ===== (5) backoff belum lewat → SKIP_BACKOFF =====

    @Test
    fun `backoff belum lewat - skip backoff`() {
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = null, backoffElapsed = false,
        )
        assertEquals(ClaimDecision.SKIP_BACKOFF, d)
    }

    @Test
    fun `backoff dievaluasi setelah terminal - status terminal tetap menang`() {
        // backoff belum lewat + status terminal → terminal dicek duluan
        val d = WorkerPlanner.claimDecision(
            balanceFlop = 0.0, minFlop = 0.5,
            claimedToday = false, status = "spend_required", backoffElapsed = false,
        )
        assertEquals(ClaimDecision.SKIP_TERMINAL, d)
    }

    // ===== (6) isTerminalStatus =====

    @Test
    fun `isTerminalStatus hanya daily_cap dan spend_required`() {
        assertTrue(WorkerPlanner.isTerminalStatus("daily_cap"))
        assertTrue(WorkerPlanner.isTerminalStatus("spend_required"))
        // segala status lain TIDAK terminal
        assertFalse(WorkerPlanner.isTerminalStatus("failed"))
        assertFalse(WorkerPlanner.isTerminalStatus("success"))
        assertFalse(WorkerPlanner.isTerminalStatus("ip_blocked"))
        assertFalse(WorkerPlanner.isTerminalStatus("paused"))
        assertFalse(WorkerPlanner.isTerminalStatus("stopped"))
        assertFalse(WorkerPlanner.isTerminalStatus(""))
        assertFalse(WorkerPlanner.isTerminalStatus(null))
    }

    // ===== (7) nextCycleDelayMs =====

    @Test
    fun `nextCycleDelayMs - ada aksi dan interval 60s → poll reaktif 5s`() {
        assertEquals(5_000L, WorkerPlanner.nextCycleDelayMs(anyActionDone = true, autorunIntervalSec = 60))
    }

    @Test
    fun `nextCycleDelayMs - ada aksi dan interval 3s → dibatasi interval 3s`() {
        // poll reaktif 5s dibatasi interval yang lebih pendek → 3s
        assertEquals(3_000L, WorkerPlanner.nextCycleDelayMs(anyActionDone = true, autorunIntervalSec = 3))
    }

    @Test
    fun `nextCycleDelayMs - tanpa aksi interval 60s → interval penuh 60s`() {
        assertEquals(60_000L, WorkerPlanner.nextCycleDelayMs(anyActionDone = false, autorunIntervalSec = 60))
    }

    @Test
    fun `nextCycleDelayMs - interval 0 di-coerce ke 1s`() {
        assertEquals(1_000L, WorkerPlanner.nextCycleDelayMs(anyActionDone = false, autorunIntervalSec = 0))
        assertEquals(1_000L, WorkerPlanner.nextCycleDelayMs(anyActionDone = true, autorunIntervalSec = 0))
    }

    @Test
    fun `nextCycleDelayMs - konstanta poll reaktif 5 detik`() {
        assertEquals(5_000L, WorkerPlanner.REACTIVE_POLL_MS)
    }
}
