package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.ParcelUuid
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.NfcReceiveOverlayActivity
import moe.reimu.catshare.nfc.NfcReceiveCompleted
import moe.reimu.catshare.nfc.NfcReceiveUiState
import moe.reimu.catshare.nfc.NfcTransferCoordinator
import moe.reimu.catshare.nfc.PrivilegedWifiController
import moe.reimu.catshare.nfc.transport.IosGattClient
import moe.reimu.catshare.nfc.transport.OshareWsClient
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ProgressCounter
import moe.reimu.catshare.utils.ActiveTransfer
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferDirection
import moe.reimu.catshare.utils.TransferUiState
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import java.net.Inet4Address
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Direction A foreground service: receives files from OPPO/OnePlus after reading an NFC
 * `connect.oppo.com/oshare/clips/seo` NDEF URI.
 *
 * Flow: BLE scan `0x9999` -> `IosGattClient` negotiation -> join hotspot via
 * `PrivilegedWifiController` (Root -> Shizuku -> `WifiNetworkSpecifier`) -> send local IP/port ->
 * `OshareWsClient` streams files into `Downloads/CatShare EX`.
 */
class NfcReceiveService : Service() {
    private lateinit var notificationManager: NotificationManagerCompat
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var currentJob: Job? = null
    @Volatile
    private var activeGatt: IosGattClient? = null
    @Volatile
    private var activeWs: OshareWsClient? = null
    @Volatile
    private var disconnectHotspot: (() -> Unit)? = null

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_CANCEL) {
                activeWs?.cancel()
                activeGatt?.disconnect()
                currentJob?.cancel(CancelledByUserException(false))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!checkBluetoothPermissions()) {
            stopSelf()
            return
        }
        notificationManager = NotificationManagerCompat.from(this)
        registerInternalBroadcastReceiver(internalReceiver, IntentFilter(ACTION_CANCEL))
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getStringExtra(EXTRA_CODE)
        val devName = intent?.getStringExtra(EXTRA_DEV_NAME) ?: ""
        if (currentJob?.isActive == true) {
            // Duplicate NFC dispatch while a session is running: ignore instead of stopSelf()
            Log.i(TAG, "NfcReceiveService already running, ignoring duplicate start (code=$code)")
            return START_NOT_STICKY
        }
        if (code.isNullOrBlank()) {
            startForeground(
                NotificationUtils.RECEIVER_FG_ID,
                createPrepareNotification(getString(R.string.noti_connecting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!MyApplication.getInstance().setBusy()) {
            NotificationUtils.showBusyToast(this)
            startForeground(
                NotificationUtils.RECEIVER_FG_ID,
                createPrepareNotification(getString(R.string.noti_connecting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(
            NotificationUtils.RECEIVER_FG_ID,
            createPrepareNotification(getString(R.string.nfc_connecting_peer)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val localTaskId = Random.nextInt()
        val transferId = "nfc_recv_$localTaskId"
        val generation = NfcTransferCoordinator.nextGeneration()
        val latestProgressNoti = java.util.concurrent.atomic.AtomicReference<Notification?>(null)
        val visListener: (Boolean) -> Unit = { isForeground ->
            if (!isForeground) {
                latestProgressNoti.get()?.let { notificationManager.notify(NotificationUtils.RECEIVER_LIVE_ID, it) }
            } else {
                notificationManager.cancel(NotificationUtils.RECEIVER_LIVE_ID)
            }
        }
        TransferUiState.addVisibilityListener(visListener)
        TransferUiState.updateActiveTransfer(
            ActiveTransfer(
                id = transferId,
                direction = TransferDirection.RECEIVING,
                peerName = devName,
                statusText = getString(R.string.nfc_status_preparing),
                isIndeterminate = true,
                onCancel = { cancel(this@NfcReceiveService) }
            )
        )
        currentJob = serviceScope.launch {
            try {
                val files = runNfcReceive(localTaskId, transferId, code, devName, generation) { noti ->
                    latestProgressNoti.set(noti)
                    if (!TransferUiState.isAppForeground.value) {
                        notificationManager.notify(NotificationUtils.RECEIVER_LIVE_ID, noti)
                    }
                }
                val textContent = extractSharedTextIfSingle(files)
                NfcReceiveUiState.setCompleted(
                    NfcReceiveCompleted(
                        peerName = devName,
                        files = files,
                        textContent = textContent
                    )
                )
                TransferUiState.addReceivedCard(
                    peerName = devName,
                    files = files,
                    textContent = textContent
                )
                if (!TransferUiState.isMainForeground.value) {
                    runCatching { NfcReceiveOverlayActivity.launch(this@NfcReceiveService) }
                    delay(700L)
                    notificationManager.notify(
                        NotificationUtils.RECEIVER_LIVE_ID,
                        createCompletedNotification(localTaskId, devName, files)
                    )
                }
            } catch (e: CancelledByUserException) {
                notificationManager.notify(
                    NotificationUtils.RECEIVER_LIVE_ID,
                    createFailedNotification(e)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "NFC receive failed", e)
                notificationManager.notify(
                    NotificationUtils.RECEIVER_LIVE_ID,
                    createFailedNotification(e)
                )
            } finally {
                TransferUiState.removeVisibilityListener(visListener)
                TransferUiState.clearActiveTransfer(transferId)
                activeWs?.close()
                activeWs = null
                activeGatt?.disconnect()
                activeGatt = null
                runCatching { disconnectHotspot?.invoke() }
                disconnectHotspot = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                MyApplication.getInstance().clearBusy()
                currentJob = null
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private suspend fun runNfcReceive(
        localTaskId: Int,
        transferId: String,
        ndefCode: String,
        devName: String,
        generation: Long,
        onProgressNoti: (Notification) -> Unit
    ): List<ReceivedFile> {
        onProgressNoti(
            createStatusProgressNotification(localTaskId, devName, getString(R.string.nfc_connecting_peer))
        )
        TransferUiState.updateActiveTransfer(
            ActiveTransfer(
                id = transferId,
                direction = TransferDirection.RECEIVING,
                peerName = devName,
                statusText = getString(R.string.nfc_connecting_peer),
                isIndeterminate = true,
                onCancel = { cancel(this@NfcReceiveService) }
            )
        )

        val excludedAddrs = mutableSetOf<String>()
        var gatt: IosGattClient? = null
        var wifiFuture = CompletableDeferred<Quad<String, String, String, Int>>()
        var gattFailed = CompletableDeferred<String>()
        var lastFailureReason = "BLE ready timeout"

        for (attempt in 1..4) {
            val peerAddr = scanForIosService(timeoutMs = 12_000L, excludedAddrs = excludedAddrs)
                ?: throw ExceptionWithMessage(
                    if (excludedAddrs.isNotEmpty()) lastFailureReason else "0x9999 BLE peer not found",
                    IllegalStateException("BLE scan timeout"),
                    R.string.error_bt_failed
                )

            val readyFuture = CompletableDeferred<Unit>()
            wifiFuture = CompletableDeferred()
            gattFailed = CompletableDeferred()

            val candidate = IosGattClient(
                context = this,
                mac = peerAddr,
                ndefCode = ndefCode,
                deviceName = AppSettings(this).deviceName,
                onReady = {
                    if (NfcTransferCoordinator.isCurrent(generation)) {
                        readyFuture.complete(Unit)
                    }
                },
                onReceiveConfirm = { sender ->
                    Log.i(TAG, "NFC incoming from $sender, accepting")
                    activeGatt?.sendAccept()
                },
                onWifiInfo = { ssid, psk, ip, port ->
                    wifiFuture.complete(Quad(ssid, psk, ip, port))
                },
                onFinished = { ok, reason ->
                    if (!ok) {
                        gattFailed.complete(reason)
                    }
                }
            )
            activeGatt = candidate
            candidate.connect()

            val readyOrFailed = kotlinx.coroutines.selects.select<Boolean> {
                readyFuture.onAwait { true }
                gattFailed.onAwait { false }
            }
            if (readyOrFailed) {
                gatt = candidate
                break
            }
            val reason = gattFailed.await()
            lastFailureReason = reason
            candidate.disconnect()
            activeGatt = null
            if (reason.startsWith(IosGattClient.MISSING_9999_PREFIX)) {
                Log.w(TAG, "Peer $peerAddr lacks 0x9999 ($reason), blacklisting and scanning next peer")
                excludedAddrs.add(peerAddr)
                continue
            }
            throw ExceptionWithMessage(reason, IllegalStateException(reason), R.string.error_bt_failed)
        }

        val connectedGatt = gatt ?: throw ExceptionWithMessage(
            lastFailureReason,
            IllegalStateException(lastFailureReason),
            R.string.error_bt_failed
        )
        connectedGatt.readBand()

        val (ssid, psk, hostIp, port) = withTimeoutOrNull(30_000L) { wifiFuture.await() }
            ?: throw ExceptionWithMessage(
                gattFailed.takeIf { it.isCompleted }?.await() ?: "Hotspot credentials timeout",
                IllegalStateException("Hotspot credentials timeout"),
                R.string.error_p2p_failed
            )

        onProgressNoti(
            createProgressNotification(localTaskId, devName, 0L, null)
        )
        TransferUiState.updateActiveTransfer(
            ActiveTransfer(
                id = transferId,
                direction = TransferDirection.RECEIVING,
                peerName = devName,
                statusText = getString(R.string.nfc_status_establishing),
                isIndeterminate = true,
                onCancel = { cancel(this@NfcReceiveService) }
            )
        )

        val wifiController = PrivilegedWifiController(this)
        val wifiResult = wifiController.connect(ssid, psk, expectedGatewayIp = hostIp.takeIf { it.isNotBlank() })
        if (!wifiResult.success) {
            throw ExceptionWithMessage(
                "Hotspot join failed (${wifiResult.method}): ${wifiResult.message}",
                IllegalStateException(wifiResult.message),
                R.string.error_p2p_failed
            )
        }
        disconnectHotspot = wifiResult.disconnect

        val localIp = wifiResult.localIp
            ?: resolveLocalIp(wifiResult.network)
            ?: hostIp.takeIf { it.count { c -> c == '.' } == 3 }?.substringBeforeLast('.')?.let { "$it.2" }
            ?: "192.168.43.2"
        Log.i(TAG, "Reporting receiver ip=$localIp port=$port to peer (hostIp=$hostIp, network=${wifiResult.network})")
        connectedGatt.sendIpPort(localIp, port)
        delay(600L)

        val wsResult = CompletableDeferred<Triple<Boolean, String, List<ReceivedFile>>>()
        val counter = ProgressCounter(0L) { total, done ->
            TransferUiState.updateActiveTransfer(
                ActiveTransfer(
                    id = transferId,
                    direction = TransferDirection.RECEIVING,
                    peerName = devName,
                    statusText = getString(R.string.receiving),
                    bytesDone = done,
                    totalBytes = total,
                    isIndeterminate = total <= 0L,
                    onCancel = { cancel(this@NfcReceiveService) }
                )
            )
            onProgressNoti(createProgressNotification(localTaskId, devName, total, done))
        }
        val ws = OshareWsClient(
            contentResolver = contentResolver,
            host = hostIp.ifBlank { "192.168.43.1" },
            port = port,
            network = wifiResult.network,
            onProgress = { done, total ->
                val activeCounter = if (total > 0L && total != lastTotal) {
                    lastTotal = total
                    ProgressCounter(total) { t, d ->
                        TransferUiState.updateActiveTransfer(
                            ActiveTransfer(
                                id = transferId,
                                direction = TransferDirection.RECEIVING,
                                peerName = devName,
                                statusText = getString(R.string.receiving),
                                bytesDone = d,
                                totalBytes = t,
                                isIndeterminate = t <= 0L,
                                onCancel = { cancel(this@NfcReceiveService) }
                            )
                        )
                        onProgressNoti(createProgressNotification(localTaskId, devName, t, d))
                    }.also { dynamicCounter = it }
                } else {
                    dynamicCounter ?: counter
                }
                activeCounter.update(done)
            },
            onFinished = { ok, reason, files ->
                wsResult.complete(Triple(ok, reason, files))
            }
        )
        activeWs = ws

        var connected = false
        for (attempt in 1..6) {
            if (ws.connect()) {
                connected = true
                break
            }
            delay(800L)
        }
        if (!connected) {
            throw ExceptionWithMessage("WS connect failed", IllegalStateException("WS connect failed"), R.string.error_send_timeout_ws)
        }

        serviceScope.launch { ws.readLoop() }
        val (ok, reason, files) = wsResult.await()
        if (!ok || files.isEmpty()) {
            throw IllegalStateException(reason)
        }
        return files
    }

    @Volatile private var lastTotal = -1L
    @Volatile private var dynamicCounter: ProgressCounter? = null

    @SuppressLint("MissingPermission")
    private suspend fun scanForIosService(
        timeoutMs: Long,
        excludedAddrs: Set<String> = emptySet()
    ): String? {
        val scanner = getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            ?: return null
        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val candidates = LinkedHashMap<String, Int>()
                var settleScheduled = false
                val filters = listOf(
                    ScanFilter.Builder().setServiceUuid(ParcelUuid(IosGattClient.SERVICE)).build(),
                    ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID)).build(),
                )
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                lateinit var cb: ScanCallback
                val finishBest = Runnable {
                    if (!cont.isActive) return@Runnable
                    val best = synchronized(candidates) {
                        candidates.maxByOrNull { it.value }?.key
                    }
                    if (best != null) {
                        runCatching { scanner.stopScan(cb) }
                        cont.resume(best)
                    } else {
                        settleScheduled = false
                    }
                }
                cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val addr = result.device.address
                        if (addr.isNullOrBlank() || addr in excludedAddrs || !cont.isActive) return
                        val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                        val rssi = result.rssi
                        Log.d(TAG, "NFC RX BLE scan hit: addr=$addr uuids=$uuids rssi=$rssi")
                        if (IosGattClient.SERVICE in uuids || rssi >= -55) {
                            uiHandler.removeCallbacks(finishBest)
                            runCatching { scanner.stopScan(this) }
                            cont.resume(addr)
                            return
                        }
                        // Ignore distant background rooms (< -78 dBm) unless nothing closer shows up
                        if (rssi < -78) return
                        synchronized(candidates) {
                            val prev = candidates[addr]
                            if (prev == null || rssi > prev) {
                                candidates[addr] = rssi
                            }
                        }
                        if (!settleScheduled) {
                            settleScheduled = true
                            uiHandler.postDelayed(finishBest, 900L)
                        }
                    }
                }
                scanner.startScan(filters, settings, cb)
                cont.invokeOnCancellation {
                    uiHandler.removeCallbacks(finishBest)
                    runCatching { scanner.stopScan(cb) }
                }
            }
        }
    }

    private fun resolveLocalIp(network: Network?): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val target = network ?: cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        return cm.getLinkProperties(target)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun createBuilder(@DrawableRes icon: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(this, NotificationUtils.RECEIVER_CHAN_ID)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon)
            .setPriority(NotificationCompat.PRIORITY_MAX)

    private fun createPrepareNotification(text: String) =
        NotificationCompat.Builder(this, NotificationUtils.RECEIVER_FG_CHAN_ID)
            .setSmallIcon(R.drawable.ic_downloading)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentTitle(getString(R.string.nfc_receive_title))
            .setContentText(text)
            .build()

    private fun createStatusProgressNotification(
        taskId: Int,
        senderName: String,
        statusText: String
    ): Notification {
        val cancelIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = createBuilder(R.drawable.ic_downloading)
            .setContentTitle(getString(R.string.nfc_receive_title))
            .setContentText(statusText)
            .addAction(R.drawable.ic_close, getString(android.R.string.cancel), cancelIntent)
            .setOnlyAlertOnce(true)
        if (senderName.isNotBlank()) {
            n.setSubText(senderName)
        }
        return NotificationUtils.applyLiveUpdateProgress(
            n,
            progressPercent = null,
            shortCriticalText = getString(R.string.nfc_chip_label)
        ).build()
    }

    private fun createProgressNotification(
        taskId: Int, senderName: String, totalSize: Long, processedSize: Long?
    ): Notification {
        val cancelIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = createBuilder(R.drawable.ic_downloading)
            .setContentTitle(getString(R.string.receiving))
            .setSubText(senderName)
            .addAction(R.drawable.ic_close, getString(android.R.string.cancel), cancelIntent)
            .setOnlyAlertOnce(true)
        val pct = if (processedSize != null && totalSize > 0L) {
            val p = ((100.0 * processedSize) / totalSize).toInt().coerceIn(0, 100)
            n.setContentText("${Formatter.formatShortFileSize(this, processedSize)} / ${Formatter.formatShortFileSize(this, totalSize)} | $p%")
            p
        } else {
            n.setContentText(getString(R.string.preparing))
            null
        }
        return NotificationUtils.applyLiveUpdateProgress(
            n,
            progressPercent = pct,
            shortCriticalText = if (pct != null) "$pct%" else getString(R.string.receiving)
        ).build()
    }

    private fun createCompletedNotification(
        taskId: Int, senderName: String, receivedFiles: List<ReceivedFile>
    ): Notification {
        val contentText = if (receivedFiles.size == 1) {
            receivedFiles.first().name
        } else {
            resources.getQuantityString(R.plurals.noti_complete, receivedFiles.size, receivedFiles.size)
        }
        val intent = if (receivedFiles.size == 1) {
            val rf = receivedFiles.first()
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(rf.uri, rf.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val openPi = PendingIntent.getActivity(
            this, taskId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissPi = PendingIntent.getBroadcast(
            this,
            NotificationUtils.RECEIVER_LIVE_ID,
            Intent(this, NotificationDismissReceiver::class.java).apply {
                putExtra(NotificationDismissReceiver.EXTRA_NOTIFICATION_ID, NotificationUtils.RECEIVER_LIVE_ID)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = createBuilder(R.drawable.ic_done)
            .setContentTitle(getString(R.string.recv_ok))
            .setSubText(senderName)
            .setContentText(contentText)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_done, 0xFF2E7D32.toInt()))
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_close, getString(R.string.close), dismissPi)
            .addAction(0, getString(R.string.open), openPi)
        if (receivedFiles.size > 1) {
            b.setStyle(NotificationCompat.BigTextStyle().bigText(receivedFiles.take(5).joinToString("\n") { it.name }))
        }
        return NotificationUtils.applyLiveUpdateStatus(
            b, getString(R.string.live_update_done), timeoutMs = 5 * 60_000L
        ).build()
    }

    private fun createFailedNotification(e: Throwable): Notification {
        val text = when (e) {
            is ExceptionWithMessage -> if (BuildConfig.DEBUG) "${e.getMessage(this)} (${e.message})" else e.getMessage(this)
            is CancelledByUserException -> getString(
                if (e.isRemote) R.string.cancelled_by_user_remote else R.string.cancelled_by_user_local
            )
            else -> if (BuildConfig.DEBUG) (e.message ?: e.javaClass.simpleName) else getString(R.string.noti_recv_interrupted)
        }
        val b = createBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.recv_fail))
            .setContentText(text)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_warning, 0xFFD32F2F.toInt()))
        NotificationUtils.attachDismissOnTap(this, b, NotificationUtils.RECEIVER_LIVE_ID)
        return NotificationUtils.applyLiveUpdateStatus(b, getString(R.string.live_update_failed)).build()
    }

    private fun extractSharedTextIfSingle(files: List<ReceivedFile>): String? {
        if (files.size != 1) return null
        val rf = files.first()
        if (!rf.mimeType.startsWith("text/") && !rf.name.endsWith(".txt", ignoreCase = true)) {
            return null
        }
        return runCatching {
            contentResolver.openInputStream(rf.uri)?.use { inp ->
                val buf = ByteArray(16 * 1024)
                val n = inp.read(buf)
                if (n > 0) String(buf, 0, n, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() } else null
            }
        }.getOrNull()
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        runCatching { unregisterReceiver(internalReceiver) }
    }

    companion object {
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DEV_NAME = "dev_name"
        private val ACTION_CANCEL = "${BuildConfig.APPLICATION_ID}.NFC_CANCEL_RECEIVE"

        fun start(context: Context, code: String, deviceName: String?) {
            val intent = Intent(context, NfcReceiveService::class.java).apply {
                putExtra(EXTRA_CODE, code)
                putExtra(EXTRA_DEV_NAME, deviceName ?: "")
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            context.sendBroadcast(Intent(ACTION_CANCEL).setPackage(context.packageName))
        }
    }
}
