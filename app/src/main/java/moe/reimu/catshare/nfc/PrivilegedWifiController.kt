package moe.reimu.catshare.nfc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.utils.RootUtils
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import java.net.Inet4Address
import kotlin.coroutines.resume

data class WifiConnectResult(
    val success: Boolean,
    val method: String,
    val network: Network? = null,
    val localIp: String? = null,
    val message: String = "",
    val disconnect: (() -> Unit)? = null,
)

/**
 * Connects to a peer's temporary Wi-Fi hotspot using the best available strategy:
 * 1. Root (`su -c "cmd wifi connect-network ..."`) when Root mode is enabled
 * 2. Shizuku (`cmd wifi connect-network ...`) when Shizuku is available & granted
 * 3. Android 10+ `WifiNetworkSpecifier` system confirmation dialog fallback
 */
class PrivilegedWifiController(private val context: Context) {

    suspend fun connect(
        ssid: String,
        psk: String,
        expectedGatewayIp: String? = null
    ): WifiConnectResult {
        require(ssid.isNotBlank()) { "SSID is blank" }
        require(psk.isNotBlank()) { "Passphrase is blank" }

        val settings = AppSettings(context)
        val previousIp = currentWifiIpv4()
        val cmd = buildConnectCommand(ssid, psk)

        // 1. Try Root first when Root mode is selected
        if (settings.isRootMode) {
            val rootRes = withContext(Dispatchers.IO) { RootUtils.exec(cmd, timeoutMs = 8_000L) }
            if (rootRes.isSuccess && !looksLikeFailure(rootRes.stdout + rootRes.stderr)) {
                val awaited = awaitHotspotDhcp(expectedGatewayIp, previousIp, timeoutMs = 15_000L)
                if (awaited != null) {
                    Log.i(TAG, "Joined hotspot $ssid via Root (localIp=${awaited.second}, gw=$expectedGatewayIp)")
                    return WifiConnectResult(
                        success = true,
                        method = "Root",
                        network = awaited.first,
                        localIp = awaited.second,
                        message = rootRes.stdout,
                        disconnect = {
                            Thread {
                                RootUtils.exec(buildForgetAndDisconnectScript(ssid), timeoutMs = 5_000L)
                            }.start()
                        }
                    )
                }
                Log.w(TAG, "Root hotspot command ran, but DHCP timed out for $ssid (gw=$expectedGatewayIp)")
                withContext(Dispatchers.IO) {
                    RootUtils.exec(buildForgetAndDisconnectScript(ssid), timeoutMs = 4_000L)
                }
            } else {
                Log.w(TAG, "Root hotspot connect failed: exit=${rootRes.exitCode}, err=${rootRes.stderr}")
            }
        }

        // 2. Try Shizuku if available & granted
        if (ShizukuUtils.isAvailableAndGranted()) {
            val out = withContext(Dispatchers.IO) { ShizukuUtils.execCommand(cmd) }
            if (out != null && out.contains("exit=0") && !looksLikeFailure(out)) {
                val awaited = awaitHotspotDhcp(expectedGatewayIp, previousIp, timeoutMs = 15_000L)
                if (awaited != null) {
                    Log.i(TAG, "Joined hotspot $ssid via Shizuku (localIp=${awaited.second}, gw=$expectedGatewayIp)")
                    return WifiConnectResult(
                        success = true,
                        method = "Shizuku",
                        network = awaited.first,
                        localIp = awaited.second,
                        message = out,
                        disconnect = {
                            Thread {
                                ShizukuUtils.execCommand(buildForgetAndDisconnectScript(ssid))
                            }.start()
                        }
                    )
                }
                Log.w(TAG, "Shizuku hotspot command ran, but DHCP timed out for $ssid")
                withContext(Dispatchers.IO) {
                    ShizukuUtils.execCommand(buildForgetAndDisconnectScript(ssid))
                }
            } else {
                Log.w(TAG, "Shizuku hotspot connect failed: $out")
            }
        }

        // 3. Fallback: Android 10+ WifiNetworkSpecifier (prompts system confirmation dialog)
        Log.i(TAG, "Falling back to WifiNetworkSpecifier for $ssid")
        return connectViaSpecifier(ssid, psk, expectedGatewayIp)
    }

    private suspend fun connectViaSpecifier(
        ssid: String,
        psk: String,
        expectedGatewayIp: String?
    ): WifiConnectResult {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return WifiConnectResult(false, "WifiNetworkSpecifier", message = "ConnectivityManager unavailable")

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(psk)
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val netRes = withTimeoutOrNull(30_000L) {
            suspendCancellableCoroutine<Pair<Network?, String>> { cont ->
                var registered = true
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) {
                            cont.resume(network to "")
                        }
                    }

                    override fun onUnavailable() {
                        if (registered) {
                            registered = false
                            runCatching { cm.unregisterNetworkCallback(this) }
                        }
                        if (cont.isActive) {
                            cont.resume(null to "User denied or hotspot unavailable")
                        }
                    }
                }

                try {
                    cm.requestNetwork(request, callback)
                } catch (e: Exception) {
                    if (cont.isActive) {
                        cont.resume(null to (e.message ?: e.javaClass.simpleName))
                    }
                }

                cont.invokeOnCancellation {
                    if (registered) {
                        registered = false
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                }
            }
        } ?: return WifiConnectResult(
            success = false,
            method = "WifiNetworkSpecifier",
            message = "Timed out connecting to $ssid"
        )

        val network = netRes.first ?: return WifiConnectResult(
            success = false,
            method = "WifiNetworkSpecifier",
            message = netRes.second
        )
        val ip = awaitIpv4OnNetwork(network, expectedGatewayIp, timeoutMs = 8_000L)
        return WifiConnectResult(
            success = true,
            method = "WifiNetworkSpecifier",
            network = network,
            localIp = ip,
        )
    }

    private suspend fun awaitHotspotDhcp(
        expectedGatewayIp: String?,
        previousIp: String?,
        timeoutMs: Long
    ): Pair<Network, String>? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val gwPrefix = expectedGatewayIp
            ?.takeIf { it.count { c -> c == '.' } == 3 }
            ?.substringBeforeLast('.')
        val deadline = System.currentTimeMillis() + timeoutMs
        // Give WifiService 350ms to start tearing down previous network first
        delay(350L)
        while (System.currentTimeMillis() < deadline) {
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val ipv4 = lp.linkAddresses
                    .map { it.address }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress ?: continue
                val hasGatewayRoute = expectedGatewayIp != null &&
                    lp.routes.any { it.gateway?.hostAddress == expectedGatewayIp }
                val sameSubnet = gwPrefix != null && ipv4.startsWith("$gwPrefix.")
                val changedFromPrev = gwPrefix == null && ipv4 != previousIp
                if (hasGatewayRoute || sameSubnet || changedFromPrev) {
                    return net to ipv4
                }
            }
            delay(250L)
        }
        return null
    }

    private suspend fun awaitIpv4OnNetwork(
        network: Network,
        expectedGatewayIp: String?,
        timeoutMs: Long
    ): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ipv4 = cm.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
            if (!ipv4.isNullOrBlank()) return ipv4
            delay(200L)
        }
        return expectedGatewayIp?.substringBeforeLast('.')?.let { "$it.2" }
    }

    private fun currentWifiIpv4(): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val ipv4 = cm.getLinkProperties(net)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
            if (!ipv4.isNullOrBlank()) return ipv4
        }
        return null
    }

    private fun looksLikeFailure(output: String): Boolean =
        output.contains("failed", ignoreCase = true) ||
            output.contains("error", ignoreCase = true) ||
            output.contains("exception", ignoreCase = true)

    companion object {
        internal fun buildConnectCommand(ssid: String, psk: String): String =
            "cmd wifi connect-network ${shellQuote(ssid)} wpa2 ${shellQuote(psk)} -m -h -d"

        internal fun buildForgetAndDisconnectScript(ssid: String): String {
            val escaped = ssid.replace("'", "")
            return "cmd wifi disconnect-network >/dev/null 2>&1; " +
                "for id in \$(cmd wifi list-networks 2>/dev/null | grep -F '$escaped' | awk '{print \$1}'); do " +
                "cmd wifi forget-network \"\$id\" >/dev/null 2>&1; done"
        }

        internal fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }
}
