package com.flop.airdrop

import com.flop.airdrop.engine.WatchdogState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit test WatchdogState (v1.4.1) — siklus notify → restart → give-up,
 * anti loop restart (noteRestarted tidak reset counter), reset penuh
 * lewat markProgress, jendela digeser saat pause, gate restarting, dan
 * perilaku setting off (kembali ke v1.4.0: notifikasi saja).
 *
 * Threshold dipendekkan ke 1000ms dan tick 2000ms supaya tiap tick
 * berikutnya pasti melewati threshold (episode → episode).
 */
class WatchdogStateTest {

    private fun new() = WatchdogState(thresholdMs = 1000, maxRestarts = 3)

    @Test
    fun `normal running dengan progress tidak pernah memicu`() {
        val wd = new()
        var t = 0L
        // masuk RUNNING (transisi → NONE), lalu progress terus bergerak.
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        repeat(10) {
            t += 500
            wd.markProgress(t) // kemajuan faucet nyata tiap 0.5s
            assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        }
        assertEquals(0, wd.restartCount)
        assertFalse(wd.isRestarting)
    }

    @Test
    fun `macet - notify sekali per episode lalu restart hingga give up`() {
        val wd = new()
        var t = 0L
        val seen = mutableListOf<WatchdogState.Action>()
        seen += wd.evaluate(t, true, true) // transisi masuk RUNNING → NONE
        // 3 episode penuh: NOTIFY → RESTART → (korutin selesai) noteRestarted.
        repeat(3) {
            t += 2000
            seen += wd.evaluate(t, true, true) // NOTIFY (notified direset episode baru)
            t += 2000
            seen += wd.evaluate(t, true, true) // RESTART
            wd.noteRestarted(t)
        }
        // episode ke-4: cap tercapai → NOTIFY lalu GAVE_UP.
        t += 2000
        seen += wd.evaluate(t, true, true)
        t += 2000
        seen += wd.evaluate(t, true, true)
        assertEquals(
            listOf(
                WatchdogState.Action.NONE,
                WatchdogState.Action.NOTIFY, WatchdogState.Action.RESTART,
                WatchdogState.Action.NOTIFY, WatchdogState.Action.RESTART,
                WatchdogState.Action.NOTIFY, WatchdogState.Action.RESTART,
                WatchdogState.Action.NOTIFY, WatchdogState.Action.GAVE_UP,
            ),
            seen,
        )
        assertEquals(3, wd.restartCount)
        // setelah give-up: NONE selamanya tanpa intervensi (markProgress/start user).
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
    }

    @Test
    fun `noteRestarted membuka jendela baru TAPI tidak reset counter anti-loop`() {
        val wd = new()
        var t = 0L
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true)) // transisi
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertEquals(1, wd.restartCount)
        // korutin restart selesai → jendela baru, counter TETAP 1 (anti-loop).
        wd.noteRestarted(t)
        assertEquals(1, wd.restartCount)
        // macet lagi: urutan benar NOTIFY dulu (notified direset), lalu RESTART #2.
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertEquals(2, wd.restartCount)
    }

    @Test
    fun `markProgress reset penuh - episode baru dari nol`() {
        val wd = new()
        var t = 0L
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertEquals(1, wd.restartCount)
        // faucet bergerak lagi (kemajuan nyata) → reset penuh.
        wd.markProgress(t)
        assertEquals(0, wd.restartCount)
        // macet lagi: mulai dari NOTIFY, bukan langsung RESTART.
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertEquals(1, wd.restartCount, "counter restart kembali dari 0")
    }

    @Test
    fun `pause dan stop tidak dihitung sebagai macet`() {
        val wd = new()
        var t = 0L
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true)) // masuk RUNNING
        // lama PAUSED: jendela bergeser, tidak pernah dihitung.
        t += 60_000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, false, true))
        t += 60_000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, false, true))
        // resume: jendela baru — butuh threshold penuh lagi sebelum NOTIFY.
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        assertEquals(0, wd.restartCount, "pause lama tidak memicu restart")
    }

    @Test
    fun `autoRestart off - hanya notify tanpa restart (perilaku v1_4_0)`() {
        val wd = new()
        var t = 0L
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, false))
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, false))
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, false))
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, false))
        assertEquals(0, wd.restartCount)
    }

    @Test
    fun `gate restarting - tidak ada restart paralel`() {
        val wd = new()
        var t = 0L
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertTrue(wd.isRestarting, "korutin restart masih berjalan")
        // restart belum selesai: tick berikutnya TIDAK boleh RESTART lagi.
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.NONE, wd.evaluate(t, true, true))
        // korutin selesai → gate terbuka; macet lagi → NOTIFY → RESTART #2.
        wd.noteRestarted(t)
        assertFalse(wd.isRestarting)
        t += 2000
        assertEquals(WatchdogState.Action.NOTIFY, wd.evaluate(t, true, true))
        t += 2000
        assertEquals(WatchdogState.Action.RESTART, wd.evaluate(t, true, true))
        assertEquals(2, wd.restartCount)
    }

    @Test
    fun `stuckMillis melaporkan durasi macet untuk log`() {
        val wd = new()
        var t = 0L
        wd.evaluate(t, true, true) // transisi, lastProgressMs = 0
        t += 90_000
        assertEquals(90_000, wd.stuckMillis(t))
        // tidak pernah negatif.
        assertEquals(0, wd.stuckMillis(0))
    }
}
