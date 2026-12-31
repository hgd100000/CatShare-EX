package moe.reimu.catshare.utils

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.reimu.catshare.AppSettings
import java.net.NetworkInterface

enum class MacSource {
    MANUAL,
    ROOT,
    SYSTEM_PERMISSION,
    WIFI_P2P_MANAGER,
    SHIZUKU,
    NONE
}

data class MacResult(
    val address: String?,
    val source: MacSource
)

object MacAddressProvider {
    suspend fun getMacAddress(context: Context, name: String = "p2p0"): MacResult {
        val settings = AppSettings(context)

        // 1. Manual configuration always wins
        if (name == "p2p0") {
            val manualMac = settings.manualMacAddress
            if (manualMac.isNotEmpty()) {
                Log.d(TAG, "MAC [$name] resolved via MANUAL: $manualMac")
                return MacResult(manualMac, MacSource.MANUAL)
            }
        }

        // 2. Root mode (when explicitly enabled in settings)
        return getAutoMacAddress(context, name)
    }

    /**
     * Resolves MAC address from automatic sources only (Root / LOCAL_MAC_ADDRESS / Shizuku),
     * skipping any manually entered MAC address.
     */
    suspend fun getAutoMacAddress(context: Context, name: String = "p2p0"): MacResult {
        val settings = AppSettings(context)

        when (settings.macAccessMode) {
            AppSettings.MAC_MODE_ROOT -> {
                val rootMac = RootUtils.getMacAddressByName(name)
                if (rootMac != null) {
                    return MacResult(rootMac, MacSource.ROOT)
                }
            }

            AppSettings.MAC_MODE_SHIZUKU -> {
                val shizukuMac = withContext(Dispatchers.IO) {
                    ShizukuUtils.getMacAddressDirect(name)
                }
                if (shizukuMac != null && RootUtils.isUsableMac(shizukuMac)) {
                    Log.d(TAG, "MAC [$name] resolved via SHIZUKU: $shizukuMac")
                    return MacResult(shizukuMac, MacSource.SHIZUKU)
                }
            }
        }

        // System permission (LOCAL_MAC_ADDRESS) always works if granted
        if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") == PackageManager.PERMISSION_GRANTED) {
            val nativeMac = withContext(Dispatchers.IO) { nativeGetMacAddressByName(name) }
            if (nativeMac != null && RootUtils.isUsableMac(nativeMac)) {
                Log.d(TAG, "MAC [$name] resolved via SYSTEM_PERMISSION: $nativeMac")
                return MacResult(nativeMac, MacSource.SYSTEM_PERMISSION)
            }
        }

        return MacResult(null, MacSource.NONE)
    }

    suspend fun getP2pDeviceAddress(
        context: Context,
        p2pManager: WifiP2pManager,
        channel: WifiP2pManager.Channel
    ): MacResult {
        val primary = getMacAddress(context, "p2p0")
        if (primary.address != null) {
            return primary
        }

        if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") != PackageManager.PERMISSION_GRANTED) {
            return MacResult(null, MacSource.NONE)
        }

        Log.d(TAG, "Asking WifiP2pManager for the device address")
        val p2pMac = p2pManager.requestDeviceInfo(channel)?.deviceAddress
            ?.let { AppSettings.normalizeMacAddress(it) }
            ?.takeIf { RootUtils.isUsableMac(it) }

        return if (p2pMac != null) {
            MacResult(p2pMac, MacSource.WIFI_P2P_MANAGER)
        } else {
            MacResult(null, MacSource.NONE)
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun nativeGetMacAddressByName(name: String): String? {
        return try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in ifs) {
                if (intf.name == name) {
                    return intf.hardwareAddress?.toHexString(HexFormat {
                        bytes.byteSeparator = ":"
                    })
                }
            }
            null
        } catch (e: Exception) {
            Log.d(TAG, "nativeGetMacAddressByName($name) failed: ${e.message}")
            null
        }
    }
}
