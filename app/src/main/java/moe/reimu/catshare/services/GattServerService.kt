package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BleSecurity
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.R
import moe.reimu.catshare.models.DeviceInfo
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.JsonWithUnknownKeys
import moe.reimu.catshare.utils.MacAddressProvider
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.RootUtils
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import java.io.ByteArrayOutputStream
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

class GattServerService : Service() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var advRetryJob: Job? = null
    private var advRetryAttempt = 0
    private var macRefreshInFlight = false
    @Volatile
    private var intentionalAdvStop = false

    private lateinit var btManager: BluetoothManager
    private var btAdvertiser: BluetoothLeAdvertiser? = null
    private val activeAdvCallbacks = mutableListOf<AdvertisingSetCallback>()
    private var gattServer: BluetoothGattServer? = null
    @Volatile
    private var isScreenInteractive = true

    private val localDeviceInfoLock = Any()
    private var localDeviceInfo = DeviceInfo(
        0, BleSecurity.getEncodedPublicKey(), "02:00:00:00:00:00", BuildConfig.VERSION_CODE
    )
    private var localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()

    private fun isBtEnabled(): Boolean = btManager.adapter?.isEnabled == true

    private fun isWifiEnabled(): Boolean =
        getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun isRadioReady(): Boolean = isBtEnabled() && isWifiEnabled()

    private fun pauseRadioComponents(clearPeers: Boolean) {
        advRetryJob?.cancel()
        stopBleComponents()
        BleDiscoveryManager.onBluetoothStateChanged(this, false)
        ServiceState.setReceiverRunning(this, false)
        if (!AppSettings(this).discoverableEnabled) {
            stopSelf()
        }
    }

    private fun resumeRadioComponentsIfReady() {
        if (!isRadioReady()) return
        if (!checkBluetoothPermissions()) {
            Log.w(TAG, "Missing Bluetooth permissions on radio resume")
            return
        }
        btAdvertiser = btManager.adapter?.bluetoothLeAdvertiser
        advRetryAttempt = 0
        stopBleComponents()
        startAdv()
        syncBackgroundScan(clearOnDisable = false)
        ServiceState.setReceiverRunning(this, true)
    }

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ServiceState.ACTION_QUERY_RECEIVER_STATE -> {
                    ServiceState.setReceiverRunning(context, isRadioReady())
                }

                ServiceState.ACTION_STOP_SERVICE -> {
                    Log.i(TAG, "Received ACTION_STOP_SERVICE")
                    AppSettings(context).discoverableEnabled = false
                    ServiceState.setDiscoverableIntent(false)
                    BootStartJobService.cancel(context)
                    stopSelf()
                }

                ServiceState.ACTION_REFRESH_ADV -> {
                    Log.i(TAG, "Refreshing discovery service (brand/name/MAC)")
                    refreshMacAddressAsync()
                    if (isRadioReady()) {
                        advRetryJob?.cancel()
                        advRetryAttempt = 0
                        stopBleComponents()
                        btAdvertiser = btManager.adapter?.bluetoothLeAdvertiser
                        startAdv()
                    }
                }

                ServiceState.ACTION_REFRESH_DISCOVERY -> {
                    syncBackgroundScan(clearOnDisable = !AppSettings(this@GattServerService).directShareEnabled)
                }
            }
        }
    }
    private var internalReceiverRegistered = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    Log.d(TAG, "Screen ON: restoring BLE advertising interval & syncing discovery")
                    updateAdvertisingInterval()
                    syncBackgroundScan(clearOnDisable = false)
                }

                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    Log.d(TAG, "Screen OFF: lowering BLE advertising interval & pausing discovery")
                    updateAdvertisingInterval()
                    syncBackgroundScan(clearOnDisable = false)
                }

                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    isPowerSaveMode = getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false
                    Log.d(TAG, "Power save mode changed: $isPowerSaveMode")
                    updateAdvertisingInterval()
                    syncBackgroundScan(clearOnDisable = false)
                }
            }
        }
    }
    private var screenStateReceiverRegistered = false
    private var isPowerSaveMode = false
    private var primaryAdvSet: AdvertisingSet? = null

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    Log.i(TAG, "Bluetooth turned ON, checking Wi-Fi readiness")
                    resumeRadioComponentsIfReady()
                }

                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    Log.i(TAG, "Bluetooth turned OFF, pausing BLE components")
                    pauseRadioComponents(clearPeers = true)
                }
            }
        }
    }
    private var btStateReceiverRegistered = false

    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
            when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)) {
                WifiManager.WIFI_STATE_ENABLED -> {
                    Log.i(TAG, "Wi-Fi turned ON, checking Bluetooth readiness")
                    resumeRadioComponentsIfReady()
                }

                WifiManager.WIFI_STATE_DISABLING, WifiManager.WIFI_STATE_DISABLED -> {
                    Log.i(TAG, "Wi-Fi turned OFF, pausing BLE components")
                    pauseRadioComponents(clearPeers = true)
                }
            }
        }
    }
    private var wifiStateReceiverRegistered = false

    private fun syncBackgroundScan(clearOnDisable: Boolean) {
        val settings = AppSettings(this)
        val radioReady = isRadioReady()
        val hasPerm = checkBluetoothPermissions()
        val shouldScan = hasPerm && radioReady && settings.directShareEnabled && isScreenInteractive && !isPowerSaveMode
        BleDiscoveryManager.setBackgroundScanning(
            this,
            shouldScan,
            clearOnDisable = clearOnDisable || !settings.directShareEnabled || !radioReady
        )
    }

    private fun createAdvSetCallback(label: String, isPrimary: Boolean) = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(
            advertisingSet: AdvertisingSet?, txPower: Int, status: Int
        ) {
            if (status == ADVERTISE_SUCCESS) {
                if (isPrimary) {
                    primaryAdvSet = advertisingSet
                    advRetryAttempt = 0
                }
                Log.i(TAG, "BLE advertising [$label] started (txPower=$txPower, interval=${desiredAdvInterval()})")
            } else {
                Log.e(TAG, "Advertising [$label] failed with status=$status")
                if (isPrimary) {
                    primaryAdvSet = null
                    scheduleAdvRetry()
                }
            }
        }

        override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
            if (isPrimary && primaryAdvSet === advertisingSet) {
                primaryAdvSet = null
            }
            Log.w(TAG, "BLE advertising [$label] stopped (intentional=$intentionalAdvStop)")
            if (!intentionalAdvStop && isPrimary && btManager.adapter?.isEnabled == true) {
                scheduleAdvRetry()
            }
        }

        override fun onAdvertisingEnabled(
            advertisingSet: AdvertisingSet?, enable: Boolean, status: Int
        ) {
            if (!enable && status != ADVERTISE_SUCCESS) {
                Log.w(TAG, "BLE advertising [$label] disabled with status=$status")
                if (isPrimary) {
                    scheduleAdvRetry()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private val gattServerCallback = object : BluetoothGattServerCallback() {
        private val writeRequests = ConcurrentHashMap<String, ByteArrayOutputStream>()

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.i(TAG, "GATT connection state: device=${device.address}, status=$status, newState=$newState")
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                writeRequests.keys.removeAll { it.startsWith("${device.address}:") }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            Log.i(TAG, "GATT READ: device=${device.address}, uuid=${characteristic.uuid}, offset=$offset")
            if (characteristic.uuid != BleUtils.CHAR_STATUS_UUID) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                return
            }

            // Lazy refresh if MAC is still placeholder
            val currentMac = synchronized(localDeviceInfoLock) { localDeviceInfo.mac }
            if (!RootUtils.isUsableMac(currentMac)) {
                refreshMacAddressAsync()
            }

            val data = synchronized(localDeviceInfoLock) {
                if (offset < localDeviceStatusBytes.size) {
                    localDeviceStatusBytes.copyOfRange(offset, localDeviceStatusBytes.size)
                } else {
                    ByteArray(0)
                }
            }

            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, data)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            Log.i(TAG, "GATT WRITE: device=${device.address}, uuid=${characteristic.uuid}, offset=$offset, len=${value.size}, prepared=$preparedWrite")
            if (characteristic.uuid != BleUtils.CHAR_P2P_UUID) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
                return
            }

            if (value.size > MAX_WRITE_BYTES) {
                Log.w(TAG, "Rejected oversized BLE write chunk: ${value.size}")
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                }
                return
            }

            val key = "${device.address}:$requestId"
            val stream = writeRequests.getOrPut(key) { ByteArrayOutputStream(256) }
            if (stream.size() + value.size > MAX_WRITE_BYTES) {
                writeRequests.remove(key)
                Log.w(TAG, "Rejected oversized BLE write payload from ${device.address}")
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                }
                return
            }
            stream.write(value)

            if (preparedWrite) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                }
                return
            }

            val data = writeRequests.remove(key)?.toByteArray() ?: value
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            try {
                var p2pInfo: P2pInfo = JsonWithUnknownKeys.decodeFromString(data.decodeToString())
                val ecKey = p2pInfo.key
                if (ecKey != null) {
                    val cipher = BleSecurity.deriveSessionKey(ecKey)
                    p2pInfo = P2pInfo(
                        id = BleUtils.getSenderId(),
                        ssid = cipher.decrypt(p2pInfo.ssid),
                        psk = cipher.decrypt(p2pInfo.psk),
                        mac = cipher.decrypt(p2pInfo.mac),
                        port = p2pInfo.port,
                        key = null,
                        catShare = BuildConfig.VERSION_CODE,
                    )
                }
                ContextCompat.startForegroundService(
                    this@GattServerService,
                    P2pReceiverService.getIntent(this@GattServerService, p2pInfo)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process incoming BLE P2P info from ${device.address}", e)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            if (!execute) {
                writeRequests.keys.removeAll { it.startsWith("${device.address}:") }
            }
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
    }

    override fun onCreate() {
        super.onCreate()

        if (!checkBluetoothPermissions()) {
            stopSelf()
            return
        }

        btManager = getSystemService(BluetoothManager::class.java)
        val btAdapter = btManager.adapter
        val keepAlive = AppSettings(this).discoverableEnabled

        if (btAdapter == null || (!btAdapter.isEnabled && !keepAlive)) {
            Log.e(TAG, "Bluetooth not enabled and keep-alive disabled")
            NotificationUtils.showBluetoothToast(this)
            stopSelf()
            return
        }

        if (btAdapter.isEnabled) {
            btAdvertiser = btAdapter.bluetoothLeAdvertiser
        }

        try {
            startForeground(
                NotificationUtils.GATT_SERVER_FG_ID,
                createNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) {
                Log.e(TAG, "Service startup not allowed", e)
            } else {
                Log.e(TAG, "Service startup failed", e)
            }
            stopSelf()
            return
        }

        val pm = getSystemService(PowerManager::class.java)
        isScreenInteractive = pm?.isInteractive ?: true
        isPowerSaveMode = pm?.isPowerSaveMode ?: false

        registerReceiver(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        btStateReceiverRegistered = true

        registerReceiver(wifiStateReceiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION))
        wifiStateReceiverRegistered = true

        registerReceiver(screenStateReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        })
        screenStateReceiverRegistered = true

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ServiceState.ACTION_QUERY_RECEIVER_STATE)
            addAction(ServiceState.ACTION_STOP_SERVICE)
            addAction(ServiceState.ACTION_REFRESH_ADV)
            addAction(ServiceState.ACTION_REFRESH_DISCOVERY)
        })
        internalReceiverRegistered = true

        refreshMacAddressAsync()

        if (isRadioReady()) {
            startAdv()
            syncBackgroundScan(clearOnDisable = false)
            ServiceState.setReceiverRunning(this, true)
        } else {
            Log.i(TAG, "Waiting for Bluetooth/Wi-Fi to turn ON (keep-alive enabled)")
            BleDiscoveryManager.onBluetoothStateChanged(this, false)
            ServiceState.setReceiverRunning(this, false)
        }
    }

    private fun refreshMacAddressAsync() {
        synchronized(localDeviceInfoLock) {
            if (macRefreshInFlight) return
            macRefreshInFlight = true
        }
        serviceScope.launch {
            try {
                val res = MacAddressProvider.getMacAddress(this@GattServerService, "p2p0")
                val mac = res.address ?: "02:00:00:00:00:00"
                updateMacAddress(mac, res.source.name)
            } finally {
                synchronized(localDeviceInfoLock) {
                    macRefreshInFlight = false
                }
            }
        }
    }

    private fun scheduleAdvRetry() {
        if (advRetryJob?.isActive == true) return
        val delayMs = ADV_RETRY_DELAYS_MS.getOrElse(advRetryAttempt) { 30_000L }
        advRetryAttempt += 1
        Log.i(TAG, "Scheduling BLE advertising retry #$advRetryAttempt in ${delayMs}ms")
        advRetryJob = serviceScope.launch {
            delay(delayMs)
            if (btManager.adapter?.isEnabled == true) {
                stopBleComponents()
                btAdvertiser = btManager.adapter?.bluetoothLeAdvertiser
                startAdv()
            }
        }
    }

    private fun createNotification(): Notification {
        val pi = PendingIntent.getBroadcast(
            this,
            0,
            ServiceState.getStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE
        )

        val keepAlive = AppSettings(this).discoverableEnabled
        return NotificationCompat.Builder(this, NotificationUtils.RECEIVER_FG_CHAN_ID)
            .setSmallIcon(R.drawable.ic_catshare_mono)
            .setContentTitle(getString(R.string.noti_receiver_title))
            .setContentText(
                getString(
                    if (keepAlive) R.string.discoverable_keep_alive_desc
                    else R.string.discoverable_desc
                )
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(keepAlive)
            .addAction(R.drawable.ic_close, getString(R.string.stop), pi)
            .build()
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    fun startAdv() {
        val advertiser = btAdvertiser ?: return
        intentionalAdvStop = false
        val settings = AppSettings(this@GattServerService)
        val brandId = settings.effectiveBroadcastBrandId
        val brandHex = String.format("%02x", brandId and 0xFF)
        val deviceName = settings.deviceName

        Log.i(TAG, "Starting BLE advertising: brandId=0x$brandHex ($brandId)")

        val primaryParams = buildAdvParameters()

        val primaryAdvData = AdvertiseData.Builder().apply {
            addServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID))
            addServiceData(
                ParcelUuid.fromString("000001${brandHex}-0000-1000-8000-00805f9b34fb"),
                Arrays.copyOfRange(BleUtils.RANDOM_DATA, 0, 6)
            )
        }.build()

        val primaryScanRespData = AdvertiseData.Builder().apply {
            val data = ByteArray(27)
            System.arraycopy(ByteArray(8), 0, data, 0, 8)
            System.arraycopy(BleUtils.RANDOM_DATA, 0, data, 8, 2)
            var nameBytes = deviceName.toByteArray(Charsets.UTF_8)
            if (nameBytes.size > 15) {
                var str = String(nameBytes.copyOf(15), Charsets.UTF_8)
                var length = str.length - 1
                while (length >= 0 && !deviceName.startsWith(str)) {
                    str = str.substring(0, length)
                    length -= 1
                }
                nameBytes = (str + "\t").toByteArray(Charsets.UTF_8)
            }
            System.arraycopy(nameBytes, 0, data, 10, min(nameBytes.size, 16))
            data[26] = 1
            addServiceData(ParcelUuid.fromString("0000ffff-0000-1000-8000-00805f9b34fb"), data)
        }.build()

        try {
            val primaryCb = createAdvSetCallback("MTA-3331", isPrimary = true)
            activeAdvCallbacks.add(primaryCb)
            advertiser.startAdvertisingSet(
                primaryParams, primaryAdvData, primaryScanRespData, null, null, 0, 0, primaryCb
            )

            gattServer = btManager.openGattServer(this, gattServerCallback)?.apply {
                addService(buildGattService())
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Got SecurityException when trying to advertise", e)
            stopSelf()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start advertising / GATT server", e)
            scheduleAdvRetry()
        }
    }

    private fun buildGattService(): BluetoothGattService {
        val svc = BluetoothGattService(
            BleUtils.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        val props = BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE
        val perms = BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        svc.addCharacteristic(BluetoothGattCharacteristic(BleUtils.CHAR_STATUS_UUID, props, perms))
        svc.addCharacteristic(BluetoothGattCharacteristic(BleUtils.CHAR_P2P_UUID, props, perms))
        return svc
    }

    private fun desiredAdvInterval(): Int = if (isScreenInteractive && !isPowerSaveMode) {
        AdvertisingSetParameters.INTERVAL_MEDIUM
    } else {
        AdvertisingSetParameters.INTERVAL_LOW
    }

    private fun buildAdvParameters(): AdvertisingSetParameters =
        AdvertisingSetParameters.Builder().apply {
            setLegacyMode(true)
            setConnectable(true)
            setScannable(true)
            setInterval(desiredAdvInterval())
            setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
        }.build()

    @SuppressLint("MissingPermission")
    private fun updateAdvertisingInterval() {
        val advSet = primaryAdvSet ?: return
        if (!checkBluetoothPermissions()) return
        runCatching {
            advSet.setAdvertisingParameters(buildAdvParameters())
            Log.d(TAG, "Updated BLE advertising interval to ${desiredAdvInterval()}")
        }.onFailure {
            Log.w(TAG, "Failed to update BLE advertising interval: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleComponents() {
        intentionalAdvStop = true
        primaryAdvSet = null
        for (cb in activeAdvCallbacks) {
            try {
                btAdvertiser?.stopAdvertisingSet(cb)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop advertising set", e)
            }
        }
        activeAdvCallbacks.clear()

        try {
            gattServer?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop GATT server", e)
        }
        gattServer = null
    }

    override fun onDestroy() {
        super.onDestroy()
        advRetryJob?.cancel()
        serviceScope.cancel()

        if (screenStateReceiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
            screenStateReceiverRegistered = false
        }
        if (btStateReceiverRegistered) {
            runCatching { unregisterReceiver(btStateReceiver) }
            btStateReceiverRegistered = false
        }
        if (wifiStateReceiverRegistered) {
            runCatching { unregisterReceiver(wifiStateReceiver) }
            wifiStateReceiverRegistered = false
        }
        if (internalReceiverRegistered) {
            runCatching { unregisterReceiver(internalReceiver) }
            internalReceiverRegistered = false
        }

        stopBleComponents()
        BleDiscoveryManager.setBackgroundScanning(this, false, clearOnDisable = true)
        ServiceState.setReceiverRunning(this, false)
    }

    private fun updateMacAddress(mac: String, source: String) {
        Log.i(TAG, "Updating local MAC address to $mac (source=$source)")
        synchronized(localDeviceInfoLock) {
            localDeviceInfo = DeviceInfo(
                state = localDeviceInfo.state,
                mac = mac,
                key = localDeviceInfo.key,
                catShare = BuildConfig.VERSION_CODE,
            )
            localDeviceStatusBytes = Json.encodeToString(localDeviceInfo).toByteArray()
        }
    }

    companion object {
        private const val MAX_WRITE_BYTES = 8 * 1024
        private val ADV_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

        fun getIntent(context: Context): Intent {
            return Intent(context, GattServerService::class.java)
        }

        fun start(context: Context) {
            AppSettings(context).discoverableEnabled = true
            ServiceState.setDiscoverableIntent(true)
            ContextCompat.startForegroundService(context, getIntent(context))
        }

        fun stop(context: Context) {
            AppSettings(context).discoverableEnabled = false
            ServiceState.setDiscoverableIntent(false)
            BootStartJobService.cancel(context)
            context.stopService(getIntent(context))
        }
    }
}
