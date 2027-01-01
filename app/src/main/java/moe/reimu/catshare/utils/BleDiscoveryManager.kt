package moe.reimu.catshare.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.reimu.catshare.models.DiscoveredDevice
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object BleDiscoveryManager {
    private data class CachedPeer(
        val device: DiscoveredDevice,
        val rssi: Int,
        val firstSeenOrder: Long,
        val lastSeenElapsedMs: Long
    )

    private data class ScanConfig(
        val mode: Int,
        val reportDelayMs: Long
    )

    private const val STALE_TIMEOUT_MS = 45_000L
    private const val PRUNE_INTERVAL_MS = 15_000L
    private const val BG_REPORT_DELAY_MS = 10_000L

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = Any()
    private val discoveryOrder = AtomicLong(0L)
    private val peers = ConcurrentHashMap<String, CachedPeer>()

    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()

    private var appContext: Context? = null
    private var wantForeground = false
    private var wantBackground = false
    private var activeConfig: ScanConfig? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var pruneJob: Job? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "BLE scan failed with errorCode=$errorCode")
            synchronized(lock) {
                activeScanner = null
                activeConfig = null
                pruneJob?.cancel()
                pruneJob = null
            }
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (processScanResult(result)) {
                synchronized(lock) {
                    ensurePruneLoopLocked()
                }
                publishSnapshot()
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            var changed = false
            for (result in results) {
                if (processScanResult(result)) {
                    changed = true
                }
            }
            if (changed) {
                synchronized(lock) {
                    ensurePruneLoopLocked()
                }
                publishSnapshot()
            }
        }
    }

    private fun processScanResult(result: ScanResult): Boolean {
        val record = result.scanRecord ?: return false
        var supports5Ghz = false
        var deviceName: String? = null
        var brandId: Byte? = null
        var senderId: String? = null

        for ((uuid, data) in record.serviceData.entries) {
            when (data.size) {
                6 -> {
                    val buf = ByteBuffer.allocate(16)
                    buf.putLong(uuid.uuid.mostSignificantBits)
                    buf.putLong(uuid.uuid.leastSignificantBits)
                    val arr = buf.array()
                    supports5Ghz = arr[2].toInt() == 1
                    brandId = arr[3]
                }

                27 -> {
                    val nameBuf = mutableListOf<Byte>()
                    for (i in 10..25) {
                        if (data[i].toInt() != 0) {
                            nameBuf.add(data[i])
                        } else {
                            break
                        }
                    }

                    val senderIdRaw = ((data[8].toInt() and 0xFF) shl 8) or (data[9].toInt() and 0xFF)
                    senderId = String.format("%04x", senderIdRaw)

                    var name = nameBuf.toByteArray().decodeToString()
                    if (name.endsWith('\t')) {
                        name = name.removeSuffix("\t") + "..."
                    }
                    deviceName = name
                }
            }
        }

        if (deviceName == null || senderId == null) {
            return false
        }

        val brand = brandId?.let { DeviceUtils.deviceNameById(it) }
        val newDevice = DiscoveredDevice(
            result.device, senderId, deviceName, brand, supports5Ghz
        )
        val now = SystemClock.elapsedRealtime()
        val prev = peers[senderId]
        val order = prev?.firstSeenOrder ?: discoveryOrder.getAndIncrement()
        peers[senderId] = CachedPeer(
            device = newDevice,
            rssi = result.rssi,
            firstSeenOrder = order,
            lastSeenElapsedMs = now
        )
        return prev == null || prev.device != newDevice
    }

    fun setForegroundScanning(context: Context, enabled: Boolean) {
        synchronized(lock) {
            appContext = context.applicationContext
            wantForeground = enabled
            reconcileLocked()
        }
    }

    fun setBackgroundScanning(context: Context, enabled: Boolean, clearOnDisable: Boolean = false) {
        synchronized(lock) {
            appContext = context.applicationContext
            wantBackground = enabled
            if (!enabled && !wantForeground && clearOnDisable) {
                clearPeersLocked(context.applicationContext)
            }
            reconcileLocked()
        }
    }

    fun onBluetoothStateChanged(context: Context, enabled: Boolean) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (!enabled) {
                stopScanLocked()
                pruneJob?.cancel()
                pruneJob = null
                clearPeersLocked(context.applicationContext)
            } else {
                reconcileLocked()
            }
        }
    }

    fun reconcile(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            reconcileLocked()
        }
    }

    private fun clearPeersLocked(context: Context) {
        peers.clear()
        _devices.value = emptyList()
        DirectShareHelper.clear(context)
    }

    fun findById(senderId: String): DiscoveredDevice? {
        val now = SystemClock.elapsedRealtime()
        val cached = peers[senderId] ?: return null
        return if (now - cached.lastSeenElapsedMs <= STALE_TIMEOUT_MS) {
            cached.device
        } else {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun reconcileLocked() {
        val ctx = appContext ?: return
        val desiredConfig = when {
            wantForeground -> ScanConfig(ScanSettings.SCAN_MODE_LOW_LATENCY, reportDelayMs = 0L)
            wantBackground -> ScanConfig(ScanSettings.SCAN_MODE_LOW_POWER, reportDelayMs = BG_REPORT_DELAY_MS)
            else -> null
        }

        if (desiredConfig == null) {
            stopScanLocked()
            pruneJob?.cancel()
            pruneJob = null
            return
        }

        if (!ctx.checkBluetoothPermissions()) {
            Log.w(TAG, "Missing Bluetooth permissions for BLE scan")
            stopScanLocked()
            pruneJob?.cancel()
            pruneJob = null
            return
        }

        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.d(TAG, "Bluetooth unavailable or disabled, pausing BLE scan")
            stopScanLocked()
            pruneJob?.cancel()
            pruneJob = null
            return
        }

        if (desiredConfig == activeConfig && activeScanner != null) {
            return
        }

        stopScanLocked()

        val scanner = adapter.bluetoothLeScanner ?: return
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(desiredConfig.mode)
            .setReportDelay(desiredConfig.reportDelayMs)
            .build()

        try {
            scanner.startScan(filters, settings, scanCallback)
            activeScanner = scanner
            activeConfig = desiredConfig
            Log.d(
                TAG,
                "Started BLE scan (mode=${desiredConfig.mode}, reportDelayMs=${desiredConfig.reportDelayMs})"
            )
            ensurePruneLoopLocked()
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed to start BLE scan", e)
            activeScanner = null
            activeConfig = null
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error starting BLE scan", e)
            activeScanner = null
            activeConfig = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanLocked() {
        val scanner = activeScanner ?: run {
            activeConfig = null
            return
        }
        try {
            scanner.stopScan(scanCallback)
            Log.d(TAG, "Stopped BLE scan (prevConfig=$activeConfig)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop BLE scan", e)
        } finally {
            activeScanner = null
            activeConfig = null
        }
    }

    private fun ensurePruneLoopLocked() {
        if (peers.isEmpty()) return
        if (pruneJob?.isActive == true) return
        pruneJob = scope.launch {
            while (isActive) {
                delay(PRUNE_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                var removed = false
                val it = peers.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (now - entry.value.lastSeenElapsedMs > STALE_TIMEOUT_MS) {
                        it.remove()
                        removed = true
                    }
                }
                if (removed) {
                    publishSnapshot()
                }
                if (peers.isEmpty()) {
                    synchronized(lock) {
                        pruneJob = null
                    }
                    break
                }
            }
        }
    }

    private fun publishSnapshot() {
        val sorted = peers.values
            .sortedBy { it.firstSeenOrder }
            .map { it.device }
        _devices.value = sorted
        appContext?.let { ctx ->
            if (wantBackground || wantForeground) {
                DirectShareHelper.update(ctx, sorted)
            }
        }
    }
}
