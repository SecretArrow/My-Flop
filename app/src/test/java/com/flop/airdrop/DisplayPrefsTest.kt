package com.flop.airdrop

import com.flop.airdrop.ui.ThemePref
import com.flop.airdrop.ui.UiDensity
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DisplayPrefsTest (v1.8) — parsing preferensi tampilan dari string DataStore.
 * Nilai lama/tak dikenal harus jatuh ke default aman (SYSTEM / STANDARD) agar
 * upgrade dari v1.7 tidak mengubah tampilan pengguna lama.
 */
class DisplayPrefsTest {

    @Test
    fun `parse tema valid`() {
        assertEquals(ThemePref.DARK, ThemePref.fromRaw("dark"))
        assertEquals(ThemePref.LIGHT, ThemePref.fromRaw("light"))
        assertEquals(ThemePref.SYSTEM, ThemePref.fromRaw("system"))
    }

    @Test
    fun `parse tema toleran kapital & spasi`() {
        assertEquals(ThemePref.DARK, ThemePref.fromRaw(" Dark "))
        assertEquals(ThemePref.LIGHT, ThemePref.fromRaw("LIGHT"))
    }

    @Test
    fun `tema null kosong dan tak dikenal jatuh ke system`() {
        assertEquals(ThemePref.SYSTEM, ThemePref.fromRaw(null))
        assertEquals(ThemePref.SYSTEM, ThemePref.fromRaw(""))
        assertEquals(ThemePref.SYSTEM, ThemePref.fromRaw("mode-gelap"))
    }

    @Test
    fun `parse density valid`() {
        assertEquals(UiDensity.MINIMAL, UiDensity.fromRaw("minimal"))
        assertEquals(UiDensity.STANDARD, UiDensity.fromRaw("standard"))
        assertEquals(UiDensity.DETAIL, UiDensity.fromRaw("detail"))
    }

    @Test
    fun `density tak dikenal jatuh ke standard`() {
        assertEquals(UiDensity.STANDARD, UiDensity.fromRaw(null))
        assertEquals(UiDensity.STANDARD, UiDensity.fromRaw("compact"))
        assertEquals(UiDensity.STANDARD, UiDensity.fromRaw(""))
    }

    @Test
    fun `helper isCompact dan showRaw`() {
        assertTrue(UiDensity.MINIMAL.isCompact)
        assertFalse(UiDensity.STANDARD.isCompact)
        assertFalse(UiDensity.DETAIL.isCompact)
        assertTrue(UiDensity.DETAIL.showRaw)
        assertFalse(UiDensity.STANDARD.showRaw)
        assertFalse(UiDensity.MINIMAL.showRaw)
    }

    @Test
    fun `label indonesia lengkap`() {
        assertEquals("Gelap", ThemePref.DARK.label)
        assertEquals("Terang", ThemePref.LIGHT.label)
        assertEquals("Ikut Sistem", ThemePref.SYSTEM.label)
        assertEquals("Minimalis", UiDensity.MINIMAL.label)
        assertEquals("Standart", UiDensity.STANDARD.label)
        assertEquals("Detail", UiDensity.DETAIL.label)
    }
}
