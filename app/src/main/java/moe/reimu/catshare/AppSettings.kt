package moe.reimu.catshare

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit

class AppSettings(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("app", Context.MODE_PRIVATE)

    var deviceName: String
        get() = prefs.getString(
            "deviceName",
            context.getString(R.string.device_name_default_value)
        )!!
        set(value) {
            prefs.edit { putString("deviceName", value) }
        }

    var manualMacAddress: String
        get() = prefs.getString("manualMacAddress", "")?.takeIf { it.isNotBlank() } ?: ""
        set(value) {
            val normalized = normalizeMacAddress(value)
            prefs.edit { putString("manualMacAddress", normalized ?: "") }
        }

    var autoAccept: Boolean
        get() = prefs.getBoolean("autoAccept", false)
        set(value) {
            prefs.edit { putBoolean("autoAccept", value) }
        }

    var macAccessMode: String
        get() {
            val saved = prefs.getString("macAccessMode", null)
            if (saved != null) return saved
            return if (prefs.getBoolean("rootMode", false)) MAC_MODE_ROOT else MAC_MODE_DEFAULT
        }
        set(value) {
            prefs.edit {
                putString("macAccessMode", value)
                putBoolean("rootMode", value == MAC_MODE_ROOT)
            }
        }

    val isRootMode: Boolean
        get() = macAccessMode == MAC_MODE_ROOT

    val isShizukuMode: Boolean
        get() = macAccessMode == MAC_MODE_SHIZUKU

    var discoverableEnabled: Boolean
        get() = prefs.getBoolean("discoverableEnabled", false)
        set(value) {
            prefs.edit { putBoolean("discoverableEnabled", value) }
        }

    var directShareEnabled: Boolean
        get() = prefs.getBoolean("directShareEnabled", true)
        set(value) {
            prefs.edit { putBoolean("directShareEnabled", value) }
        }

    var nfcEnabled: Boolean
        get() = prefs.getBoolean("nfcEnabled", false)
        set(value) {
            prefs.edit { putBoolean("nfcEnabled", value) }
        }

    var broadcastBrandPreset: String
        get() = prefs.getString("broadcastBrandPreset", BRAND_AUTO) ?: BRAND_AUTO
        set(value) {
            prefs.edit { putString("broadcastBrandPreset", value) }
        }

    var customBroadcastBrandId: Int
        get() = prefs.getInt("customBroadcastBrandId", 0xFF).coerceIn(0, 0xFF)
        set(value) {
            prefs.edit { putInt("customBroadcastBrandId", value.coerceIn(0, 0xFF)) }
        }

    val effectiveBroadcastBrandId: Int
        get() = when (broadcastBrandPreset) {
            BRAND_AUTO -> detectDeviceBrand().id
            BRAND_CUSTOM -> customBroadcastBrandId
            BRAND_OPPO -> 10
            BRAND_REALME -> 11
            BRAND_VIVO -> 20
            BRAND_XIAOMI -> 30
            BRAND_ONEPLUS -> 42
            BRAND_MEIZU -> 50
            BRAND_SAMSUNG -> 70
            BRAND_LENOVO -> 100
            else -> 0xFF
        }

    data class DetectedBrand(val label: String?, val id: Int)

    companion object {
        const val MAC_MODE_DEFAULT = "default"
        const val MAC_MODE_SHIZUKU = "shizuku"
        const val MAC_MODE_ROOT = "root"

        const val BRAND_AUTO = "auto"
        const val BRAND_UNKNOWN = "unknown"
        const val BRAND_ONEPLUS = "oneplus"
        const val BRAND_OPPO = "oppo"
        const val BRAND_REALME = "realme"
        const val BRAND_VIVO = "vivo"
        const val BRAND_XIAOMI = "xiaomi"
        const val BRAND_MEIZU = "meizu"
        const val BRAND_SAMSUNG = "samsung"
        const val BRAND_LENOVO = "lenovo"
        const val BRAND_CUSTOM = "custom"

        fun detectDeviceBrand(): DetectedBrand {
            val combined = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
            return when {
                "oneplus" in combined -> DetectedBrand("OnePlus", 42)
                "realme" in combined -> DetectedBrand("realme", 11)
                "oppo" in combined -> DetectedBrand("OPPO", 10)
                "vivo" in combined || "iqoo" in combined -> DetectedBrand("vivo", 20)
                "xiaomi" in combined || "redmi" in combined || "poco" in combined -> DetectedBrand("Xiaomi", 30)
                "meizu" in combined -> DetectedBrand("Meizu", 50)
                "samsung" in combined -> DetectedBrand("Samsung", 70)
                "lenovo" in combined || "motorola" in combined -> DetectedBrand("Lenovo", 100)
                else -> DetectedBrand(null, 0xFF)
            }
        }

        fun parseBrandId(input: String?): Int? {
            if (input == null) return null
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            val value = if (trimmed.startsWith("0x", ignoreCase = true)) {
                trimmed.substring(2).toIntOrNull(16)
            } else {
                trimmed.toIntOrNull(10)
            }
            return value?.takeIf { it in 0..255 }
        }

        fun normalizeMacAddress(value: String?): String? {
            if (value == null) {
                return null
            }

            val cleaned = value.trim().replace(Regex("[\\s:.-]"), "")
            if (cleaned.length != 12) {
                return null
            }

            if (!cleaned.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) {
                return null
            }

            return cleaned.chunked(2).joinToString(":") { it.lowercase() }
        }
    }
}