package moe.reimu.catshare.utils

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import moe.reimu.catshare.MainActivity
import moe.reimu.catshare.R
import moe.reimu.catshare.models.DiscoveredDevice

object DirectShareHelper {
    const val SHORTCUT_CATEGORY = "moe.reimu.catshare.category.DIRECT_SHARE"
    const val SHORTCUT_ID_PREFIX = "catshare_peer_"
    const val EXTRA_DIRECT_SEND_SENDER_ID = "extra_direct_send_sender_id"
    private const val MAX_DIRECT_SHARE_TARGETS = 4
    private const val ICON_SIZE_PX = 216

    @Volatile
    private var lastSnapshotKey: String = ""

    fun update(context: Context, devices: List<DiscoveredDevice>) {
        val top = devices.take(MAX_DIRECT_SHARE_TARGETS)
        val snapshotKey = "v2|" + top
            .sortedBy { it.id }
            .joinToString("|") { "${it.id}:${it.name}:${it.brand ?: ""}" }
        if (snapshotKey == lastSnapshotKey) {
            return
        }
        lastSnapshotKey = snapshotKey

        val shortcutManager = context.getSystemService(ShortcutManager::class.java) ?: return
        try {
            if (top.isEmpty()) {
                shortcutManager.removeAllDynamicShortcuts()
                Log.d(TAG, "Cleared DirectShare shortcuts")
                return
            }

            val categories = setOf(SHORTCUT_CATEGORY)
            val shortcuts = top.mapIndexed { index, device ->
                val displayName = device.name.ifBlank { device.id }
                // ShortcutInfo.setIntent is only used when launched from the home-screen
                // long-press menu (system Direct Share always invokes ShareActivity with
                // the shared payload + EXTRA_SHORTCUT_ID).
                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = "catshare://send/${device.id}".toUri()
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_DIRECT_SEND_SENDER_ID, device.id)
                }
                ShortcutInfo.Builder(context, "$SHORTCUT_ID_PREFIX${device.id}")
                    .setShortLabel(displayName)
                    .setLongLabel(displayName)
                    .setIcon(Icon.createWithAdaptiveBitmap(createBrandIcon(context, device.brand)))
                    .setCategories(categories)
                    .setRank(index)
                    .setIntent(launchIntent)
                    .build()
            }

            shortcutManager.setDynamicShortcuts(shortcuts)
            Log.d(TAG, "Published ${shortcuts.size} DirectShare shortcuts: ${top.map { "${it.name} [${it.brand}]" }}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update DirectShare shortcuts: ${e.message}")
        }
    }

    /**
     * Generates a full-bleed square adaptive icon bitmap filled with the brand's theme color
     * and a Material Design smartphone icon centered inside the adaptive safe zone (~42%).
     */
    fun createBrandIcon(context: Context, brand: String?): Bitmap {
        val style = when (brand?.lowercase()) {
            "oneplus" -> BrandStyle(Color.parseColor("#EB0028"), Color.WHITE)
            "oppo" -> BrandStyle(Color.parseColor("#00825B"), Color.WHITE)
            "realme" -> BrandStyle(Color.parseColor("#F5C400"), Color.parseColor("#1B1B1B"))
            "vivo" -> BrandStyle(Color.parseColor("#415FFF"), Color.WHITE)
            "xiaomi" -> BrandStyle(Color.parseColor("#FF6900"), Color.WHITE)
            "meizu" -> BrandStyle(Color.parseColor("#00A6E8"), Color.WHITE)
            "samsung" -> BrandStyle(Color.parseColor("#1428A0"), Color.WHITE)
            "lenovo" -> BrandStyle(Color.parseColor("#2B2E34"), Color.WHITE)
            else -> BrandStyle(Color.parseColor("#607D8B"), Color.WHITE)
        }

        val bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(style.bgColor)

        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_smartphone)?.mutate()
        if (drawable != null) {
            drawable.setTint(style.fgColor)
            val iconSize = (ICON_SIZE_PX * 0.42f).toInt()
            val inset = (ICON_SIZE_PX - iconSize) / 2
            drawable.setBounds(inset, inset, inset + iconSize, inset + iconSize)
            drawable.draw(canvas)
        }

        return bitmap
    }

    private data class BrandStyle(
        val bgColor: Int,
        val fgColor: Int
    )

    fun clear(context: Context) {
        lastSnapshotKey = ""
        val shortcutManager = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching {
            shortcutManager.removeAllDynamicShortcuts()
        }.onFailure {
            Log.w(TAG, "Failed to clear DirectShare shortcuts: ${it.message}")
        }
    }

    fun extractSenderId(shortcutId: String?): String? {
        if (shortcutId.isNullOrEmpty() || !shortcutId.startsWith(SHORTCUT_ID_PREFIX)) {
            return null
        }
        return shortcutId.removePrefix(SHORTCUT_ID_PREFIX).takeIf { it.isNotEmpty() }
    }
}
