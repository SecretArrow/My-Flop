package com.flop.airdrop.ui

import androidx.compose.runtime.compositionLocalOf
import com.flop.airdrop.data.AppSettings

/**
 * DisplayPrefs (v1.8) — preferensi tampilan app.
 *
 *  - [ThemePref]: DARK / LIGHT / SYSTEM — pilihan tema di pane Tampilan.
 *  - [UiDensity]: MINIMAL / STANDARD / DETAIL — tingkat kepadatan info di UI.
 *
 * Keduanya disimpan di DataStore (AppSettings keys themePref / uiDensity);
 * FlopTheme membaca snapshotFlow agar perubahan langsung diterapkan live
 * tanpa restart app.
 */

/** Pilihan tema — disimpan sebagai string ("dark"/"light"/"system"). */
enum class ThemePref(val label: String) {
    DARK("Gelap"),
    LIGHT("Terang"),
    SYSTEM("Ikut Sistem");

    companion object {
        fun fromRaw(raw: String?): ThemePref =
            when (raw?.lowercase()?.trim()) {
                "dark" -> DARK
                "light" -> LIGHT
                "system", "", null -> SYSTEM
                else -> SYSTEM
            }
    }
}

/**
 * Tingkat kepadatan UI — disimpan sebagai string ("minimal"/"standard"/"detail").
 * STANDARD = tampilan default app selama ini (perilaku lama dipertahankan).
 */
enum class UiDensity(val label: String) {
    /** Paling ringkas: sembunyikan subjudul, hint, statistik sekunder;
     *  fokus pada status utama & aksi. */
    MINIMAL("Minimalis"),

    /** Default — tampilan lengkap seperti versi sebelumnya. */
    STANDARD("Standart"),

    /** Semua info + nilai mentah (hash panjang, URL penuh, angka presisi). */
    DETAIL("Detail");

    companion object {
        fun fromRaw(raw: String?): UiDensity =
            when (raw?.lowercase()?.trim()) {
                "minimal" -> MINIMAL
                "detail" -> DETAIL
                "standard", "", null -> STANDARD
                else -> STANDARD
            }
    }
}

/**
 * Density aktif — di-set FlopTheme dari snapshotFlow, dibaca layar via
 * `LocalUiDensity.current`. Default STANDARD agar preview/test tanpa
 * provider tetap melihat tampilan lama.
 */
val LocalUiDensity = compositionLocalOf { UiDensity.STANDARD }

/** Helper ringkas: apakah mode Detail aktif (tampilkan nilai mentah). */
val UiDensity.showRaw: Boolean get() = this == UiDensity.DETAIL

/** Helper ringkas: apakah mode Minimalis aktif (sembunyikan detail sekunder). */
val UiDensity.isCompact: Boolean get() = this == UiDensity.MINIMAL

/** Parse gabungan dari snapshot (dipakai FlopTheme sekali baca). */
fun themePrefOf(cfg: AppSettings.Snapshot): ThemePref = ThemePref.fromRaw(cfg.themePref)
