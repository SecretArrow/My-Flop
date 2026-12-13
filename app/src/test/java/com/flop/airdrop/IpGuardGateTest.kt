package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.IpGuard
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit test IP-GUARD GUARD GATE (v1.7.1) — logika murni "guard aktif?" kini
 * menghormati setting airplane_only_for_guard yang sebelumnya tersimpan tapi
 * tidak pernah dibaca engine:
 *  - ipGuardEnabled = false → guard selalu NONAKTIF (perilaku lama).
 *  - ipGuardEnabled = true + airplaneOnlyForGuard = false → guard AKTIF
 *    selalu (perilaku lama saat rotasi pesawat dianggap selalu on).
 *  - ipGuardEnabled = true + airplaneOnlyForGuard = true → guard hanya AKTIF
 *    bila airplaneEnabled = true (permintaan asli user: "guard hanya berlaku
 *    saat mode pesawat aktif").
 *
 * Pure gate diekstrak ke companion IpGuard.guardActive supaya bisa diuji
 * tanpa Context/DataStore (pola WatchdogStateTest / WorkerPlannerTest).
 */
class IpGuardGateTest {

    private fun cfg(ipGuard: Boolean, onlyForGuard: Boolean, airplane: Boolean) =
        AppSettings.Snapshot(
            ipGuardEnabled = ipGuard,
            airplaneOnlyForGuard = onlyForGuard,
            airplaneEnabled = airplane,
        )

    @Test
    fun `guard off - ipGuardEnabled false selalu nonaktif apa pun flag pesawat`() {
        assertFalse(IpGuard.guardActive(cfg(ipGuard = false, onlyForGuard = true, airplane = true)))
        assertFalse(IpGuard.guardActive(cfg(ipGuard = false, onlyForGuard = false, airplane = false)))
    }

    @Test
    fun `guard on tanpa syarat pesawat - aktif selalu`() {
        assertTrue(IpGuard.guardActive(cfg(ipGuard = true, onlyForGuard = false, airplane = false)))
        assertTrue(IpGuard.guardActive(cfg(ipGuard = true, onlyForGuard = false, airplane = true)))
    }

    @Test
    fun `guard on hanya saat pesawat - mengikuti airplaneEnabled`() {
        assertTrue(IpGuard.guardActive(cfg(ipGuard = true, onlyForGuard = true, airplane = true)))
        assertFalse(IpGuard.guardActive(cfg(ipGuard = true, onlyForGuard = true, airplane = false)))
    }
}
