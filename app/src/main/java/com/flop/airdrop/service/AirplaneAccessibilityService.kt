package com.flop.airdrop.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import com.flop.airdrop.engine.LogHub

/**
 * AirplaneAccessibilityService (v1.7) — AccessibilityService khusus toggle
 * Mode Pesawat via gesture (fitur IP-Guard/rotasi IP).
 *
 * PENTING (perbaikan v1.7.0): sebelumnya service ini dideklarasikan dengan
 * android:exported="false" di manifest → sistem TIDAK BISA bind → toggle di
 * Settings > Accessibility tidak pernah bisa diaktifkan. Sekarang
 * exported="true" (wajib untuk service dengan intent-filter + permission
 * BIND_ACCESSIBILITY_SERVICE) sehingga muncul & bisa diaktifkan.
 *
 * Prinsip privasi: service TIDAK membaca isi layar/teks apa pun
 * (canRetrieveWindowContent="false"); hanya menjalankan gesture tap pada
 * koordinat ikon pesawat di quick settings yang user kalibrasi sendiri.
 */
class AirplaneAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogHub.ok("a11y service terhubung — toggle pesawat via gesture siap")
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: AirplaneAccessibilityService? = null

        /**
         * Cek service aktif dari daftar ENABLED_ACCESSIBILITY_SERVICES sistem.
         * Robust: cocokkan flat & short ComponentName, case-insensitive.
         */
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, AirplaneAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            for (s in splitter) {
                if (s.equals(expected.flattenToString(), ignoreCase = true) ||
                    s.equals(expected.flattenToShortString(), ignoreCase = true)) return true
            }
            return false
        }
    }
}
