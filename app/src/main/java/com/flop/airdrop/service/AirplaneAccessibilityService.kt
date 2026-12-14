package com.flop.airdrop.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.flop.airdrop.engine.A11yBridge
import com.flop.airdrop.engine.AirplaneState
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.engine.RootShellTransport
import com.flop.airdrop.engine.TileSpec

/**
 * AirplaneAccessibilityService (v1.9) — AccessibilityService NATIVE Android.
 *
 * Registrasi (AndroidManifest.xml): exported="true" + permission
 * BIND_ACCESSIBILITY_SERVICE + intent-filter android.accessibilityservice.
 * AccessibilityService + meta-data config @xml/airplane_accessibility_config.
 * Dengan declarasi ini sistem Android menampilkan service di
 * Settings → Accessibility → (Downloaded/Installed apps) → "My Flop
 * (Mode Pesawat)" dan user mengaktifkannya manual — app TIDAK PERNAH
 * mengaktifkan sendiri (tidak ada API publik untuk itu; mencoba diam-diam
 * = pelanggaran kebijakan Play & bisa dicabut aksesnya).
 *
 * v1.9 perubahan penting (akar masalah lama):
 *  - canRetrieveWindowContent kini TRUE — diperlukan untuk MENCARI node tile
 *    "Airplane mode" di panel Quick Settings (multi-bahasa). Tanpa itu tap
 *    hanya koordinat buta yang rapuh terhadap bahasa/layar/versi. Konsekuensi
 *    diungkap jujur di deskripsi service (string airplane_a11y_desc): service
 *    membaca HANYA saat mencari tile pesawat yang sedang dibutuhkan rotasi;
 *    tidak ada logging/penyimpanan isi layar.
 *  - Label "My Flop (Mode Pesawat)" — jelas di Settings Android.
 *  - isAccessibilityTool=true — menghindari "Restricted setting" Android 13+
 *    untuk service yang di-install lewat sideload.
 *  - settingsActivity dihapus dari config — nilai lama salah format (tanpa
 *    "/") sehingga parse null; gear shortcut tidak muncul. User membuka
 *    panduan dari dalam app (A11yGuidePane) — bukan dari gear Settings.
 *
 * Lifecycle: onServiceConnected → instance aktif (bridge tersedia);
 * onUnbind/onDestroy → instance dicabut; rotator mendeteksi via bridge==null
 * dan jatuh ke metode lain / gagal jujur. Tidak pernah dilaporkan "aktif"
 * padahal sistem belum meng-enable-nya: [isEnabled] membaca
 * ENABLED_ACCESSIBILITY_SERVICES + ACCESSIBILITY_ENABLED dari Settings.Secure
 * sistem (sumber kebenaran Android, bukan asumsi app).
 */
class AirplaneAccessibilityService : AccessibilityService(), A11yBridge {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogHub.ok("a11y: service terhubung — bridge pesawat siap (My Flop)")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Sengaja no-op: service hanya bertindak saat diminta (pull), tidak
        // pernah mengoreksi event masuk. Flag typeWindowStateChanged dipakai
        // hanya supaya sistem menganggap service hidup untuk window content.
    }

    override fun onInterrupt() {
        // Tidak ada feedback yang harus dihentikan (service tidak berbicara).
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        LogHub.warn("a11y: service di-unbind sistem — bridge pesawat tidak tersedia")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ================= A11yBridge implementation =================

    override fun openQuickSettings(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    } catch (e: Exception) {
        LogHub.fail("a11y quick-settings: ${e.message}")
        false
    }

    override fun findAirplaneTile(): TileSpec? = try {
        findAirplaneTileStatic(this)
    } catch (e: Exception) {
        LogHub.fail("a11y find tile: ${e.message}")
        null
    }

    override fun tapTile(tile: TileSpec): Boolean = try {
        tapTileStatic(this, tile)
    } catch (e: Exception) {
        LogHub.fail("a11y tap: ${e.message}")
        false
    }

    override fun closePanel(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_BACK)
    } catch (e: Exception) {
        false
    }

    companion object {
        @Volatile
        var instance: AirplaneAccessibilityService? = null

        /** Bridge aktif — null bila service tidak live (belum enable/restart). */
        fun instanceBridge(): A11yBridge? = instance

        /**
         * Label tile Mode Pesawat per bahasa (subset umum + fallback en).
         * Pencarian = substring case-insensitive di text ATAU contentDescription,
         * node harus clickable (atau leluhur klik-nya).
         */
        private val TILE_LABELS = listOf(
            "airplane mode", "airplane",      // en
            "mode pesawat", "pesawat",        // id
            "飞行模式",                        // zh
            "mode avion", "avion",            // fr
            "avión", "modo avión",            // es
            "flugmodus",                      // de
            "飛行機モード",                    // ja
            "비행기 모드",                      // ko
            "режим полета",                   // ru
            "uçuş modu",                      // tr
            "chế độ máy bay",                 // vi
            "เครื่องบิน",                     // th
            "modo aereo",                     // it/pt
        )

        /**
         * Cari node tile pesawat di quick settings: rootInActiveWindow dulu,
         * lalu semua window (panel QS kadang bukan active window). Fokus
         * cari: label di text/contentDescription + clickable (node sendiri
         * atau leluhur terdekat). Return TileSpec dengan pusat node; null
         * bila tidak ketemu (jujur — biar rotator fallback).
         */
        fun findAirplaneTileStatic(svc: AccessibilityService): TileSpec? {
            val candidates = ArrayList<AccessibilityNodeInfo>()
            val root = svc.rootInActiveWindow
            if (root != null) candidates.add(root)
            // v1.12.1 (temuan P2-15a): traversal lama membaca SEMUA window —
            // berat di layar ramai dan rawan false-positive node "airplane"
            // dari app lain. Panel Quick Settings selalu milik SystemUI:
            // persempit hanya ke window SystemUI (fallback ke semua window
            // bila tidak ada yang cocok — jangan sampai fitur rotasi pesawat
            // rusak, karena canRetrieveWindowContent memang diperlukan).
            try {
                svc.windows?.forEach { w ->
                    val r = w.root ?: return@forEach
                    if (r.packageName == "com.android.systemui") candidates.add(r)
                }
            } catch (_: Exception) {}
            if (candidates.size <= 1) {
                // Fallback defensif (rootInActiveWindow saja tanpa window
                // SystemUI) — keep behavior lama, tidak pernah lebih buruk.
                try {
                    svc.windows?.forEach { w -> w.root?.let { candidates.add(it) } }
                } catch (_: Exception) {}
            }
            for (r in candidates) {
                val node = findNodeByLabels(r) ?: continue
                return nodeToTile(node)
            }
            return null
        }

        private fun findNodeByLabels(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                val text = (n.text?.toString() ?: "").lowercase()
                val desc = (n.contentDescription?.toString() ?: "").lowercase()
                val hit = TILE_LABELS.any { lbl ->
                    text.contains(lbl) || desc.contains(lbl)
                }
                if (hit && (n.isClickable || n.parent?.isClickable == true)) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
            }
            return null
        }

        /**
         * Pusat node clickable terdekat: bila node sendiri tidak clickable,
         * pakai leluhur klik (di QS, label ada di dalam tile yang clickable).
         */
        private fun nodeToTile(node: AccessibilityNodeInfo): TileSpec? {
            var target = node
            var hops = 0
            while (!target.isClickable && hops < 4) {
                val p = target.parent ?: return null
                target = p
                hops++
            }
            val bounds = Rect()
            target.getBoundsInScreen(bounds)
            if (bounds.isEmpty) return null
            return TileSpec(
                centerX = bounds.centerX().toFloat(),
                centerY = bounds.centerY().toFloat(),
                label = node.text?.toString() ?: node.contentDescription?.toString(),
            )
        }

        /**
         * Tap via dispatchGesture: stroke kecil di pusat tile, durasi 50ms.
         * Return hasil sync dispatchGesture — verifikasi state nyata tetap
         * dilakukan transport (Settings.Global), bukan return ini.
         */
        fun tapTileStatic(svc: AccessibilityService, tile: TileSpec): Boolean = try {
            val path = Path().apply {
                moveTo(tile.centerX, tile.centerY)
                lineTo(tile.centerX + 2f, tile.centerY + 2f)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                .build()
            svc.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            LogHub.fail("a11y dispatchGesture: ${e.message}")
            false
        }

        /**
         * Apakah service enabled oleh user + oleh sistem Android.
         * Sumber: Settings.Secure sistem — TIDAK dari asumsi app. Cocokkan
         * flat & short ComponentName, case-insensitive. Menull-kan hasil hanya
         * bila Android benar-benar mencatatnya AKTIF.
         */
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, AirplaneAccessibilityService::class.java)
            val flat = expected.flattenToString()
            val short = expected.flattenToShortString()
            val enabled = try {
                Settings.Secure.getString(
                    context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (e: Exception) {
                null
            } ?: return false
            val accessibilityOn = try {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
            } catch (e: Exception) {
                false
            }
            if (!accessibilityOn) return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            for (s in splitter) {
                if (s.equals(flat, ignoreCase = true) || s.equals(short, ignoreCase = true)) {
                    return true
                }
            }
            return false
        }

        /** Diagnostik: state pesawat saat ini (dari Settings.Global). */
        fun currentAirplaneState(context: Context): AirplaneState =
            RootShellTransport.readGlobalAirplane(context)
    }
}
