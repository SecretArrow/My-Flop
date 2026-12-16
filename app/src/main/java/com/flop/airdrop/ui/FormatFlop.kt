package com.flop.airdrop.ui

/**
 * Format nilai FLOP adaptif (v1.17) — murni Kotlin tanpa dependensi Android
 * supaya bisa diuji JVM unit test.
 *
 * Aturan: >= 1000 → 2 desimal; >= 1 → 4 desimal; >= 0.0001 → 6 desimal;
 * else → 8 desimal. 0.0 → "0.00" (kasus khusus pertama). Ambang dipakai
 * pada nilai ABSOLUTE supaya saldo negatif (jarang) tetap berpresisi wajar.
 * "-" hanya dipakai pemanggil untuk nilai null / belum ada (bukan tanggung
 * jawab fungsi ini).
 */
fun formatFlopShort(v: Double): String {
    val a = java.lang.Math.abs(v)
    return when {
        a == 0.0 -> String.format(java.util.Locale.ROOT, "%.2f", v)
        a >= 1000.0 -> String.format(java.util.Locale.ROOT, "%.2f", v)
        a >= 1.0 -> String.format(java.util.Locale.ROOT, "%.4f", v)
        a >= 0.0001 -> String.format(java.util.Locale.ROOT, "%.6f", v)
        else -> String.format(java.util.Locale.ROOT, "%.8f", v)
    }
}
