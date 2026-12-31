package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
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
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.IBinder
import android.os.ParcelUuid
import android.provider.Settings
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.network.tls.certificates.saveToFile
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.models.FileInfo
import moe.reimu.catshare.models.WebSocketMessage
import moe.reimu.catshare.nfc.NfcTransferCoordinator
import moe.reimu.catshare.nfc.transport.OppoNdefHceService
import moe.reimu.catshare.nfc.transport.OshareGattClient
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.DeviceUtils
import moe.reimu.catshare.utils.MacAddressProvider
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ProgressCounter
import moe.reimu.catshare.utils.ActiveTransfer
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferDirection
import moe.reimu.catshare.utils.TransferUiState
import moe.reimu.catshare.utils.awaitWithTimeout
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.checkP2pPermissions
import moe.reimu.catshare.utils.createGroupSuspend
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Direction B foreground service: sends files after an NFC tap via HCE (`app/ptctouch`).
 * Creates a Wi-Fi Direct group + HTTPS/WS server on port 8959, waits for a fresh NFC HCE
 * SELECT, discovers peer's `0x9955` GATT server, writes encrypted P2P credentials, and
 * streams the ZIP archive.
 */
class NfcSendService : BaseP2pService() {
    private lateinit var notificationManager: NotificationManagerCompat
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var currentJob: Job? = null
    private val cancelRequested = AtomicBoolean(false)
    @Volatile
    private var activeServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
    @Volatile
    private var activeGattClient: OshareGattClient? = null
    private var groupInfoFuture = CompletableDeferred<WifiP2pGroup>()

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_CANCEL) {
                cancelCurrent()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!checkP2pPermissions() || !checkBluetoothPermissions()) {
            stopSelf()
            return
        }
        notificationManager = NotificationManagerCompat.from(this)
        registerInternalBroadcastReceiver(internalReceiver, IntentFilter(ACTION_CANCEL))
    }

    @Suppress("DEPRECATION")
    override fun onP2pBroadcast(intent: Intent) {
        if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
            val group = intent.getParcelableExtra<WifiP2pGroup>(WifiP2pManager.EXTRA_WIFI_P2P_GROUP)
            if (group != null && group.isGroupOwner) {
                groupInfoFuture.complete(group)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val files = intent?.getParcelableArrayListExtra<FileInfo>(EXTRA_FILES)
        val alreadyTapped = intent?.getBooleanExtra(EXTRA_ALREADY_TAPPED, false) == true
        val reusePrewarmed = intent?.getBooleanExtra(EXTRA_REUSE_PREWARMED, false) == true
        val prewarmSsid = intent?.getStringExtra(EXTRA_PREWARM_SSID)
        val prewarmPsk = intent?.getStringExtra(EXTRA_PREWARM_PSK)
        val prewarmFreq = intent?.getIntExtra(EXTRA_PREWARM_FREQ, 0) ?: 0
        val prewarmMac = intent?.getStringExtra(EXTRA_PREWARM_MAC)
        val initialStatus = getString(
            if (alreadyTapped) R.string.nfc_connecting_peer else R.string.nfc_waiting_tap
        )
        if (files.isNullOrEmpty()) {
            startForeground(
                NotificationUtils.SENDER_FG_ID,
                createStatusProgress(initialStatus, null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!MyApplication.getInstance().setBusy()) {
            NotificationUtils.showBusyToast(this)
            startForeground(
                NotificationUtils.SENDER_FG_ID,
                createStatusProgress(initialStatus, null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        cancelRequested.set(false)
        val taskId = Random.nextInt()
        val generation = NfcTransferCoordinator.nextGeneration()
        startForeground(
            NotificationUtils.SENDER_FG_ID,
            createStatusProgress(initialStatus, null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val transferId = "nfc_send_$taskId"
        val visListener: (Boolean) -> Unit = { isForeground ->
            if (!isForeground) {
                val t = TransferUiState.activeTransfer.value
                if (t != null && t.id == transferId) {
                    val noti = if (!t.isIndeterminate && t.totalBytes > 0L) {
                        createTransferProgress(t.totalBytes, t.bytesDone)
                    } else {
                        createStatusProgress(t.statusText, null)
                    }
                    notificationManager.notify(NotificationUtils.SENDER_FG_ID, noti)
                }
            }
        }
        TransferUiState.addVisibilityListener(visListener)
        TransferUiState.updateActiveTransfer(
            ActiveTransfer(
                id = transferId,
                direction = TransferDirection.SENDING,
                peerName = getString(R.string.nfc_chip_label),
                statusText = initialStatus,
                isIndeterminate = true,
                onCancel = { cancelCurrent() }
            )
        )

        currentJob = serviceScope.launch {
            try {
                runNfcSend(
                    taskId = taskId,
                    files = files,
                    generation = generation,
                    alreadyTapped = alreadyTapped,
                    reusePrewarmed = reusePrewarmed,
                    prewarmSsid = prewarmSsid,
                    prewarmPsk = prewarmPsk,
                    prewarmFreq = prewarmFreq,
                    prewarmMac = prewarmMac
                )
                if (files.any { it.textContent == null }) {
                    delay(700L)
                }
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createCompletedNotification(files)
                )
            } catch (e: CancelledByUserException) {
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createFailedNotification(e)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "NFC send failed", e)
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createFailedNotification(e)
                )
            } finally {
                TransferUiState.removeVisibilityListener(visListener)
                TransferUiState.clearActiveTransfer(transferId)
                stopForeground(STOP_FOREGROUND_DETACH)
                MyApplication.getInstance().clearBusy()
                activeGattClient?.disconnect()
                activeGattClient = null
                activeServer?.stop(0, 100)
                activeServer = null
                currentJob = null
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private suspend fun runNfcSend(
        taskId: Int,
        files: List<FileInfo>,
        generation: Long,
        alreadyTapped: Boolean,
        reusePrewarmed: Boolean = false,
        prewarmSsid: String? = null,
        prewarmPsk: String? = null,
        prewarmFreq: Int = 0,
        prewarmMac: String? = null
    ) {
        val settings = AppSettings(this)
        val totalSize = files.sumOf { it.size }
        val fileCount = files.size
        val taskIdStr = taskId.toString()
        val mimeType = files.map { it.mimeType }.distinct().singleOrNull() ?: "*/*"

        // Ensure uppercase HCE identity before waiting for tap (preserve prewarmed creds when reusing)
        val btMac = OppoNdefHceService.resolveBtMacBlocking(this)
        OppoNdefHceService.topActivityPackageName = BuildConfig.APPLICATION_ID
        OppoNdefHceService.deviceName = settings.deviceName
        OppoNdefHceService.fileCount = fileCount.coerceAtLeast(1)
        OppoNdefHceService.httpServerPort = NFC_SERVER_PORT
        if (!reusePrewarmed || prewarmSsid.isNullOrBlank()) {
            OppoNdefHceService.networkName = ""
            OppoNdefHceService.networkPwd = ""
            OppoNdefHceService.networkFreq = 0
            OppoNdefHceService.p2pMac = ""
            OppoNdefHceService.invalidate()
        }
        Log.i(TAG, "NfcSendService HCE btMac=$btMac fileCount=$fileCount (alreadyTapped=$alreadyTapped reuse=$reusePrewarmed)")

        val startReadCount = OppoNdefHceService.ndefReadCount
        val tapReceived = CompletableDeferred<Unit>()
        if (alreadyTapped && reusePrewarmed && !prewarmSsid.isNullOrBlank()) {
            // Peer already received our prewarmed group creds via Alliance APDU
            tapReceived.complete(Unit)
        } else {
            val listener: (Int) -> Unit = { count ->
                if (count > startReadCount && NfcTransferCoordinator.isCurrent(generation)) {
                    tapReceived.complete(Unit)
                }
            }
            OppoNdefHceService.onNdefReadCompleteListener = listener
        }

        val taskObj = JSONObject()
            .put("taskId", taskIdStr)
            .put("id", taskIdStr)
            .put("senderId", BleUtils.getSenderId())
            .put("senderName", settings.deviceName)
            .put("fileName", files.first().name)
            .put("mimeType", mimeType)
            .put("fileCount", fileCount)
            .put("totalSize", totalSize)

        val sharedText = if (files.size == 1 && files[0].textContent != null) {
            files[0].textContent.also { taskObj.put("catShareText", it) }
        } else null

        val websocketConnectFuture = CompletableDeferred<Unit>()
        val transferStartFuture = CompletableDeferred<Unit>()
        val statusFuture = CompletableDeferred<Pair<Int, String>>()
        val transferCompleteFuture = CompletableDeferred<Unit>()
        val wsCloseFuture = CompletableDeferred<Unit>()

        val keyStore = getOrCreateKeyStore()
        val server = embeddedServer(Netty, configure = {
            sslConnector(
                keyStore = keyStore,
                keyAlias = "sampleAlias",
                keyStorePassword = { "123456".toCharArray() },
                privateKeyPassword = { "foobar".toCharArray() }
            ) {
                port = NFC_SERVER_PORT
            }
            enableHttp2 = false
        }) {
            install(WebSockets)
            routing {
                webSocket("/websocket") {
                    websocketConnectFuture.complete(Unit)
                    val vnDone = CompletableDeferred<Unit>()
                    launch {
                        try {
                            while (true) {
                                val raw = incoming.receive() as? Frame.Text ?: continue
                                val msg = WebSocketMessage.fromText(raw.readText()) ?: continue
                                when (msg.type) {
                                    "action" -> {
                                        if (msg.name.contentEquals("status")) {
                                            val p = msg.payload ?: continue
                                            statusFuture.complete(Pair(p.optInt("type"), p.optString("reason")))
                                        }
                                        send(Frame.Text(WebSocketMessage("ack", msg.id, msg.name, null).toText()))
                                    }

                                    "ack" -> {
                                        if (msg.name.contentEquals("versionNegotiation", true)) {
                                            vnDone.complete(Unit)
                                        }
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            statusFuture.complete(Pair(-1, "ws closed: ${e.message}"))
                        } finally {
                            if (!transferCompleteFuture.isCompleted) {
                                statusFuture.complete(Pair(3, "user refuse"))
                            }
                        }
                    }

                    send(
                        Frame.Text(
                            WebSocketMessage(
                                "action", 0, "versionNegotiation",
                                JSONObject().put("version", 1).put("versions", listOf(1))
                            ).toText()
                        )
                    )
                    vnDone.await()
                    send(Frame.Text(WebSocketMessage("action", 1, "sendRequest", taskObj).toText()))
                    wsCloseFuture.await()
                }

                get("/download") {
                    transferStartFuture.complete(Unit)
                    if (call.request.queryParameters["taskId"] != taskIdStr) {
                        call.respondText("Task ID not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
                        return@get
                    }
                    var processed = 0L
                    val progress = ProgressCounter(totalSize) { total, done ->
                        TransferUiState.updateActiveTransfer(
                            ActiveTransfer(
                                id = "nfc_send_$taskId",
                                direction = TransferDirection.SENDING,
                                peerName = getString(R.string.nfc_chip_label),
                                statusText = getString(R.string.sending),
                                bytesDone = done,
                                totalBytes = total,
                                isIndeterminate = total <= 0L,
                                onCancel = { cancelCurrent() }
                            )
                        )
                        if (!TransferUiState.isAppForeground.value) {
                            notificationManager.notify(
                                NotificationUtils.SENDER_FG_ID,
                                createTransferProgress(total, done)
                            )
                        }
                    }
                    call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                        ZipOutputStream(this).use { zo ->
                            if (sharedText != null) {
                                zo.putNextEntry(ZipEntry("0/sharedText.txt"))
                                zo.write(sharedText.toByteArray(Charsets.UTF_8))
                                zo.closeEntry()
                                return@use
                            }
                            val buf = ByteArray(256 * 1024)
                            for ((i, f) in files.withIndex()) {
                                val input = contentResolver.openInputStream(f.uri)
                                    ?: throw IllegalStateException("Cannot open ${f.uri}")
                                input.use { ist ->
                                    zo.putNextEntry(ZipEntry("$i/${f.name}"))
                                    while (true) {
                                        if (cancelRequested.get() || !coroutineContext.isActive) {
                                            throw CancelledByUserException(false)
                                        }
                                        val n = ist.read(buf)
                                        if (n == -1) break
                                        zo.write(buf, 0, n)
                                        processed += n.toLong()
                                        progress.update(processed)
                                    }
                                    zo.closeEntry()
                                }
                            }
                        }
                        transferCompleteFuture.complete(Unit)
                    }
                }
            }
        }

        activeServer = server
        try {
            server.start()
            val existingGroup = p2pManager.requestGroupInfo(p2pChannel)
            val ssid: String
            val psk: String
            val freq: Int
            val ourMac: String
            if (reusePrewarmed &&
                !prewarmSsid.isNullOrBlank() &&
                !prewarmPsk.isNullOrBlank() &&
                existingGroup != null &&
                existingGroup.isGroupOwner &&
                existingGroup.networkName == prewarmSsid
            ) {
                ssid = prewarmSsid
                psk = prewarmPsk
                freq = existingGroup.frequency.takeIf { it > 0 } ?: prewarmFreq.takeIf { it > 0 } ?: 5220
                ourMac = prewarmMac?.takeIf { it.isNotBlank() }
                    ?: MacAddressProvider.getP2pDeviceAddress(this, p2pManager, p2pChannel).address
                    ?: "02:00:00:00:00:00"
                Log.i(TAG, "NfcSendService reusing prewarmed P2P group ssid=$ssid freq=$freq")
            } else {
                if (existingGroup != null) {
                    p2pManager.removeGroupSuspend(p2pChannel)
                }
                ssid = "DIRECT-${DeviceUtils.getRandomChars(8)}"
                psk = DeviceUtils.getRandomChars(8)
                val config = WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .setNetworkName(ssid)
                    .setPassphrase(psk)
                    .enablePersistentMode(false)
                    .build()

                groupInfoFuture = CompletableDeferred()
                p2pManager.createGroupSuspend(p2pChannel, config)
                val group = groupInfoFuture.awaitWithTimeout(
                    Duration.ofSeconds(8), "Waiting for P2P group", R.string.error_p2p_failed
                )
                val macRes = MacAddressProvider.getP2pDeviceAddress(this, p2pManager, p2pChannel)
                ourMac = macRes.address ?: "02:00:00:00:00:00"
                freq = group.frequency.takeIf { it > 0 } ?: 5220
            }

            OppoNdefHceService.networkName = ssid
            OppoNdefHceService.networkPwd = psk
            OppoNdefHceService.networkFreq = freq
            OppoNdefHceService.p2pMac = ourMac
            OppoNdefHceService.httpServerPort = NFC_SERVER_PORT
            OppoNdefHceService.invalidate()

            // Wait for fresh NFC tap (complete NDEF read on HCE)
            withTimeoutOrNull(60_000L) { tapReceived.await() }
                ?: throw ExceptionWithMessage("NFC tap timeout", IllegalStateException("NFC tap timeout"), R.string.nfc_tap_timeout)

            notificationManager.notify(
                NotificationUtils.SENDER_FG_ID,
                createStatusProgress(getString(R.string.nfc_connecting_peer), null)
            )
            if (OppoNdefHceService.lastProtocol == OppoNdefHceService.PROTOCOL_ALLIANCE &&
                OppoNdefHceService.lastServedSsid == ssid
            ) {
                Log.i(TAG, "Alliance NFC path matched (ssid=$ssid); skipping BLE 0x3331 scan and awaiting WS on :$NFC_SERVER_PORT")
            } else {
                // Legacy NDEF (app/ptctouch) path: give peer OShare 600ms to start 0x3331 BLE advertising
                delay(600L)
                val peerAddr = scanForOsharePeer(timeoutMs = 18_000L)
                    ?: throw ExceptionWithMessage("Peer BLE not found", IllegalStateException("Peer BLE not found"), R.string.error_bt_failed)

                val gattResult = CompletableDeferred<Pair<Boolean, String>>()
                val client = OshareGattClient(
                    context = this,
                    mac = peerAddr,
                    ourMac = ourMac,
                    ourSsid = ssid,
                    ourPsk = psk,
                    ourFreq = freq,
                    serverPort = NFC_SERVER_PORT
                ) { ok, reason ->
                    gattResult.complete(ok to reason)
                }
                activeGattClient = client
                client.connect()
                val (ok, reason) = gattResult.awaitWithTimeout(
                    Duration.ofSeconds(20), "NFC GATT handshake", R.string.error_bt_failed
                )
                if (!ok) {
                    throw IllegalStateException(reason)
                }
            }

            notificationManager.notify(
                NotificationUtils.SENDER_FG_ID,
                createStatusProgress(getString(R.string.noti_connecting), null)
            )

            websocketConnectFuture.awaitWithTimeout(
                Duration.ofSeconds(18),
                "Waiting for WS connect",
                R.string.error_send_timeout_ws
            )

            val transferAwait = serviceScope.launch {
                transferStartFuture.awaitWithTimeout(
                    Duration.ofSeconds(30),
                    "Waiting for peer accept",
                    R.string.error_send_timeout_handshake
                )
                transferCompleteFuture.await()
            }

            val status = try {
                select<Pair<Int, String>?> {
                    statusFuture.onAwait { it }
                    transferAwait.onJoin {
                        withTimeoutOrNull(5_000L) { statusFuture.await() } ?: (1 to "ok")
                    }
                }
            } finally {
                transferAwait.cancel()
            }
            if (status == null) {
                throw IllegalStateException("NFC transfer status timed out")
            }
            if (status.first == 3) {
                throw CancelledByUserException(true)
            }
            if (status.first != 1) {
                throw IllegalStateException("Transfer terminated with $status")
            }
            delay(600L)
        } finally {
            OppoNdefHceService.onNdefReadCompleteListener = null
            OppoNdefHceService.networkName = ""
            OppoNdefHceService.networkPwd = ""
            OppoNdefHceService.networkFreq = 0
            OppoNdefHceService.p2pMac = ""
            OppoNdefHceService.lastServedSsid = ""
            OppoNdefHceService.invalidate()
            wsCloseFuture.complete(Unit)
            activeGattClient?.disconnect()
            activeGattClient = null
            runCatching { server.stop(100, 300) }
            p2pManager.removeGroup(p2pChannel, null)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanForOsharePeer(timeoutMs: Long): String? {
        val scanner = getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            ?: return null
        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val startedAt = System.currentTimeMillis()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val candidates = LinkedHashMap<String, Int>()
                var settleScheduled = false
                val filters = listOf(
                    ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUtils.ADV_SERVICE_UUID)).build()
                )
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                lateinit var cb: ScanCallback
                val finishBest = Runnable {
                    if (!cont.isActive) return@Runnable
                    val best = synchronized(candidates) {
                        candidates.maxByOrNull { it.value }
                    }
                    if (best != null) {
                        Log.i(TAG, "NFC TX selected best BLE peer: addr=${best.key} rssi=${best.value}")
                        runCatching { scanner.stopScan(cb) }
                        cont.resume(best.key)
                    } else {
                        settleScheduled = false
                    }
                }
                cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val addr = result.device.address
                        if (addr.isNullOrBlank() || !cont.isActive) return
                        val rssi = result.rssi
                        val elapsed = System.currentTimeMillis() - startedAt
                        val minRssi = if (elapsed < 8_000L) -62 else -68
                        Log.d(TAG, "NFC TX BLE scan hit: addr=$addr rssi=$rssi minRssi=$minRssi")
                        if (rssi < minRssi) return
                        synchronized(candidates) {
                            val prev = candidates[addr]
                            if (prev == null || rssi > prev) {
                                candidates[addr] = rssi
                            }
                        }
                        if (rssi >= -52) {
                            uiHandler.removeCallbacks(finishBest)
                            Log.i(TAG, "NFC TX selected close-range BLE peer immediately: addr=$addr rssi=$rssi")
                            runCatching { scanner.stopScan(this) }
                            cont.resume(addr)
                            return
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

    private fun getOrCreateKeyStore(): KeyStore {
        cachedKeyStore?.let { return it }
        synchronized(keyStoreLock) {
            cachedKeyStore?.let { return it }
            val ks = buildKeyStore {
                certificate("sampleAlias") {
                    password = "foobar"
                    domains = listOf("127.0.0.1", "0.0.0.0", "localhost")
                }
            }
            cachedKeyStore = ks
            return ks
        }
    }

    private fun createBuilder(@DrawableRes icon: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(this, NotificationUtils.SENDER_CHAN_ID)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon)
            .setPriority(NotificationCompat.PRIORITY_MAX)

    private fun createCancelAction() = NotificationCompat.Action.Builder(
        R.drawable.ic_close,
        getString(android.R.string.cancel),
        PendingIntent.getBroadcast(
            this,
            9901,
            Intent(ACTION_CANCEL).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE
        )
    ).build()

    private fun createStatusProgress(text: String, progress: Int?): Notification =
        NotificationUtils.applyLiveUpdateProgress(
            createBuilder(R.drawable.ic_upload_file)
                .setContentTitle(getString(R.string.nfc_send_title))
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .addAction(createCancelAction()),
            progressPercent = progress,
            shortCriticalText = getString(R.string.nfc_chip_label)
        ).build()

    private fun createTransferProgress(total: Long, done: Long): Notification {
        val pct = if (total > 0L) ((100.0 * done) / total).toInt().coerceIn(0, 100) else 0
        val f1 = android.text.format.Formatter.formatShortFileSize(this, done)
        val f2 = android.text.format.Formatter.formatShortFileSize(this, total)
        return NotificationUtils.applyLiveUpdateProgress(
            createBuilder(R.drawable.ic_upload_file)
                .setContentTitle(getString(R.string.sending))
                .setContentText("$f1 / $f2 | $pct%")
                .setOnlyAlertOnce(true)
                .addAction(createCancelAction()),
            progressPercent = pct,
            shortCriticalText = "$pct%"
        ).build()
    }

    private fun createCompletedNotification(files: List<FileInfo>): Notification {
        val contentText = when {
            files.size == 1 && files[0].textContent != null ->
                getString(R.string.noti_send_complete_text, files[0].textContent)
            files.size == 1 && files[0].name.isNotBlank() -> files[0].name
            else -> resources.getQuantityString(R.plurals.noti_send_complete, files.size, files.size)
        }
        val b = createBuilder(R.drawable.ic_done)
            .setContentTitle(getString(R.string.send_ok))
            .setContentText(contentText)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_done, 0xFF2E7D32.toInt()))
        NotificationUtils.attachDismissOnTap(this, b, NotificationUtils.SENDER_FG_ID)
        return NotificationUtils.applyLiveUpdateStatus(b, getString(R.string.live_update_done)).build()
    }

    private fun createFailedNotification(e: Throwable): Notification {
        val text = when (e) {
            is ExceptionWithMessage -> if (BuildConfig.DEBUG) "${e.getMessage(this)} (${e.message})" else e.getMessage(this)
            is CancelledByUserException -> getString(
                if (e.isRemote) R.string.cancelled_by_user_remote else R.string.cancelled_by_user_local
            )
            else -> if (BuildConfig.DEBUG) (e.message ?: e.javaClass.simpleName) else getString(R.string.noti_send_interrupted)
        }
        val b = createBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.send_fail))
            .setContentText(text)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_warning, 0xFFD32F2F.toInt()))
        NotificationUtils.attachDismissOnTap(this, b, NotificationUtils.SENDER_FG_ID)
        return NotificationUtils.applyLiveUpdateStatus(b, getString(R.string.live_update_failed)).build()
    }

    private fun cancelCurrent() {
        cancelRequested.set(true)
        currentJob?.cancel(CancelledByUserException(false))
        activeGattClient?.disconnect()
        serviceScope.launch { runCatching { activeServer?.stop(0, 100) } }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        runCatching { unregisterReceiver(internalReceiver) }
    }

    companion object {
        private const val NFC_SERVER_PORT = 8959
        private const val EXTRA_FILES = "files"
        private const val EXTRA_ALREADY_TAPPED = "already_tapped"
        private const val EXTRA_REUSE_PREWARMED = "reuse_prewarmed"
        private const val EXTRA_PREWARM_SSID = "prewarm_ssid"
        private const val EXTRA_PREWARM_PSK = "prewarm_psk"
        private const val EXTRA_PREWARM_FREQ = "prewarm_freq"
        private const val EXTRA_PREWARM_MAC = "prewarm_mac"
        private val ACTION_CANCEL = "${BuildConfig.APPLICATION_ID}.NFC_CANCEL_SEND"
        private val keyStoreLock = Any()
        @Volatile
        private var cachedKeyStore: KeyStore? = null

        fun start(
            context: Context,
            files: List<FileInfo>,
            alreadyTapped: Boolean = false,
            reusePrewarmed: Boolean = false,
            prewarmSsid: String? = null,
            prewarmPsk: String? = null,
            prewarmFreq: Int = 0,
            prewarmMac: String? = null
        ) {
            val intent = Intent(context, NfcSendService::class.java).apply {
                putParcelableArrayListExtra(EXTRA_FILES, ArrayList(files))
                putExtra(EXTRA_ALREADY_TAPPED, alreadyTapped)
                putExtra(EXTRA_REUSE_PREWARMED, reusePrewarmed)
                if (!prewarmSsid.isNullOrBlank()) putExtra(EXTRA_PREWARM_SSID, prewarmSsid)
                if (!prewarmPsk.isNullOrBlank()) putExtra(EXTRA_PREWARM_PSK, prewarmPsk)
                if (prewarmFreq > 0) putExtra(EXTRA_PREWARM_FREQ, prewarmFreq)
                if (!prewarmMac.isNullOrBlank()) putExtra(EXTRA_PREWARM_MAC, prewarmMac)
                val readableUris = files.map { it.uri }.filter { it != android.net.Uri.EMPTY }
                if (readableUris.isNotEmpty()) {
                    val clip = android.content.ClipData.newUri(
                        context.contentResolver,
                        "shared_files",
                        readableUris.first()
                    )
                    readableUris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
