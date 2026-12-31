package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Binder
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BleSecurity
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.models.DeviceInfo
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.models.WebSocketMessage
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.DeviceUtils
import moe.reimu.catshare.utils.JsonWithUnknownKeys
import moe.reimu.catshare.utils.MacAddressProvider
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ProgressCounter
import moe.reimu.catshare.utils.ActiveTransfer
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferDirection
import moe.reimu.catshare.utils.TransferUiState
import moe.reimu.catshare.utils.awaitWithTimeout
import moe.reimu.catshare.utils.createGroupSuspend
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import moe.reimu.catshare.utils.withTimeoutReason
import no.nordicsemi.android.kotlin.ble.client.main.callback.ClientBleGatt
import no.nordicsemi.android.kotlin.ble.core.RealServerDevice
import no.nordicsemi.android.kotlin.ble.core.data.util.DataByteArray
import org.json.JSONObject
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class P2pSenderService : BaseP2pService() {
    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): P2pSenderService = this@P2pSenderService
    }

    override fun onBind(intent: Intent) = binder

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var groupInfoFuture = CompletableDeferred<WifiP2pGroup>()

    private val currentTaskLock = Any()
    private var currentJob: Job? = null
    private var curreentTaskId: Int? = null
    private val cancelRequested = AtomicBoolean(false)
    @Volatile
    private var activeHttpServer: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    private lateinit var notificationManager: NotificationManagerCompat

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CANCEL_SENDING -> {
                    cancel(intent.getIntExtra("taskId", -1))
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        notificationManager = NotificationManagerCompat.from(this)

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ACTION_CANCEL_SENDING)
        })
    }

    @Suppress("DEPRECATION")
    override fun onP2pBroadcast(intent: Intent) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val connInfo = intent.getParcelableExtra<WifiP2pInfo>(
                    WifiP2pManager.EXTRA_WIFI_P2P_INFO
                )!!
                val group = intent.getParcelableExtra<WifiP2pGroup>(
                    WifiP2pManager.EXTRA_WIFI_P2P_GROUP
                )

                if (group != null) {
                    groupInfoFuture.complete(group)
                }

                Log.d(P2pSenderService.TAG, "P2P info: $connInfo, P2P group: $group")
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                val peers =
                    intent.getParcelableExtra<WifiP2pDeviceList>(WifiP2pManager.EXTRA_P2P_DEVICE_LIST)!!
                Log.d(P2pSenderService.TAG, "P2P peers: $peers")
            }

            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val device =
                    intent.getParcelableExtra<WifiP2pDevice>(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)!!
                Log.d(P2pSenderService.TAG, "Local P2P device: $device")
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun runTask(task: TaskInfo) = coroutineScope {
        val taskIdStr = task.id.toString()
        var totalSize = 0L
        var fileCount = 0
        var mimeType: String? = null

        for (fi in task.files) {
            totalSize += fi.size
            fileCount += 1

            if (mimeType == null) {
                mimeType = fi.mimeType
            } else if (mimeType != fi.mimeType) {
                mimeType = "*/*"
            }
        }

        val settings = AppSettings(this@P2pSenderService)

        val taskObj =
            JSONObject()
                .put("taskId", taskIdStr)
                .put("id", taskIdStr)
                .put("senderId", BleUtils.getSenderId())
                .put("senderName", settings.deviceName)
                .put("fileName", task.files.first().name)
                .put("mimeType", mimeType)
                .put("fileCount", fileCount)
                .put("totalSize", totalSize)

        val sharedTextContent = if (task.files.size == 1 && task.files[0].textContent != null) {
            val tc = task.files[0].textContent
            taskObj.put("catShareText", tc)
            tc
        } else {
            null
        }

        val websocketConnectFuture = CompletableDeferred<Unit>()
        val handshakeCompleteFuture = CompletableDeferred<Unit>()
        val transferStartFuture = CompletableDeferred<Unit>()
        val statusFuture = CompletableDeferred<Pair<Int, String>>()
        val transferCompleteFuture = CompletableDeferred<Unit>()
        val wsCloseFuture = CompletableDeferred<Unit>()

        val httpServer = embeddedServer(Netty, configure = {
            val keyStore = getOrCreateKeyStore()

            sslConnector(keyStore = keyStore,
                keyAlias = "sampleAlias",
                keyStorePassword = { "123456".toCharArray() },
                privateKeyPassword = { "foobar".toCharArray() }) {
                port = 0
            }

            enableHttp2 = false
        }) {
            install(WebSockets)

            routing {
                webSocket("/websocket") {
                    Log.i(TAG, "Got WS request from ${call.request.local.remoteAddress}")
                    websocketConnectFuture.complete(Unit)

                    val versionNegotiationFuture = CompletableDeferred<Unit>()

                    launch {
                        try {
                            while (true) {
                                val rawMessage = incoming.receive() as? Frame.Text
                                    ?: throw IllegalArgumentException("Invalid frame type")
                                val message = WebSocketMessage.fromText(rawMessage.readText())
                                    ?: throw IllegalArgumentException("Failed to parse message")
                                Log.d(P2pSenderService.TAG, "Incoming message: $message")

                                when (message.type) {
                                    "action" -> {
                                        if (message.name.contentEquals("status")) {
                                            val payload = message.payload ?: continue
                                            statusFuture.complete(
                                                Pair(
                                                    payload.optInt("type"),
                                                    payload.optString("reason")
                                                )
                                            )
                                        }

                                        val ackMsg = WebSocketMessage(
                                            "ack", message.id, message.name, null
                                        )
                                        send(Frame.Text(ackMsg.toText()))
                                    }

                                    "ack" -> {
                                        val isVn = message.name.contentEquals(
                                            ACTION_VERSION_NEGOTIATION, true
                                        )
                                        if (isVn) {
                                            versionNegotiationFuture.complete(Unit)
                                        }
                                    }
                                }
                            }
                        } catch (e: Throwable) {
                            Log.e(TAG, "WebSocket failed", e)
                            statusFuture.complete(Pair(-1, "ws closed: ${e.message}"))
                        } finally {
                            // If receiver disconnected before completing transfer, unblock sender immediately
                            if (!transferCompleteFuture.isCompleted) {
                                statusFuture.complete(Pair(3, "user refuse"))
                            }
                            runCatching { outgoing.close() }
                        }
                    }

                    send(
                        Frame.Text(
                            WebSocketMessage(
                                "action",
                                0,
                                "versionNegotiation",
                                JSONObject()
                                    .put("version", 1)
                                    .put("versions", listOf(1))
                            ).toText()
                        )
                    )
                    versionNegotiationFuture.await()
                    send(
                        Frame.Text(
                            WebSocketMessage(
                                "action", 1, "sendRequest", taskObj
                            ).toText()
                        )
                    )
                    handshakeCompleteFuture.complete(Unit)

                    wsCloseFuture.await()
                }

                get("/download") {
                    Log.i(TAG, "Got download request from ${call.request.local.remoteAddress}")
                    transferStartFuture.complete(Unit)

                    if (call.request.queryParameters["taskId"] != taskIdStr) {
                        call.respondText(
                            "Task ID not found",
                            ContentType.Text.Plain,
                            HttpStatusCode.NotFound
                        )
                        return@get
                    }

                    var processedSize = 0L
                    val progress = ProgressCounter(totalSize) { total, processed ->
                        TransferUiState.updateActiveTransfer(
                            ActiveTransfer(
                                id = "p2p_send_${task.id}",
                                direction = TransferDirection.SENDING,
                                peerName = task.device.name,
                                statusText = getString(R.string.sending),
                                bytesDone = processed,
                                totalBytes = total,
                                isIndeterminate = total <= 0L,
                                onCancel = { cancel(task.id) }
                            )
                        )
                        val noti = createProgressNotification(
                            task.id,
                            task.device.name,
                            total,
                            processed
                        )
                        if (!TransferUiState.isAppForeground.value) {
                            updateNotification(noti)
                        }
                    }

                    try {
                        call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                            val cr = contentResolver
                            ZipOutputStream(this).use { zo ->
                                if (sharedTextContent != null) {
                                    zo.putNextEntry(ZipEntry("0/sharedText.txt"))
                                    zo.write(sharedTextContent.toByteArray(Charsets.UTF_8))
                                    zo.closeEntry()
                                    return@use
                                }

                                val buffer = ByteArray(256 * 1024)
                                for ((i, rf) in task.files.withIndex()) {
                                    val ist = try {
                                        cr.openInputStream(rf.uri)
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Failed to open input stream for ${rf.uri}", e)
                                        throw e
                                    } ?: throw IllegalStateException("Input stream is null for ${rf.uri}")
                                    ist.use { input ->
                                        zo.putNextEntry(ZipEntry("$i/${rf.name}"))

                                        while (true) {
                                            if (cancelRequested.get() || !coroutineContext.isActive) {
                                                throw CancelledByUserException(false)
                                            }
                                            val readLen = input.read(buffer)
                                            if (readLen == -1) {
                                                break
                                            }
                                            zo.write(buffer, 0, readLen)
                                            processedSize += readLen.toLong()
                                            progress.update(processedSize)
                                        }

                                        zo.closeEntry()
                                    }
                                }
                            }
                            transferCompleteFuture.complete(Unit)
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "Download stream aborted: ${e.message}")
                        if (!transferCompleteFuture.isCompleted) {
                            statusFuture.complete(Pair(3, "user refuse"))
                        }
                        throw e
                    }
                }
            }
        }

        activeHttpServer = httpServer
        try {
            httpServer.start()
            val serverPort = httpServer.engine.resolvedConnectors().first().port
            Log.d(TAG, "HTTP server listening on $serverPort")

            val groupInfo = p2pManager.requestGroupInfo(p2pChannel)
            if (groupInfo != null) {
                Log.i(TAG, "Removing existing group: $groupInfo")
                p2pManager.removeGroupSuspend(p2pChannel)
            }

            val ssid = "DIRECT-${DeviceUtils.getRandomChars(8)}"
            val psk = DeviceUtils.getRandomChars(8)

            val p2pConfig = WifiP2pConfig.Builder().setGroupOperatingBand(
                if (task.device.supports5Ghz) {
                    WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                } else {
                    WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                }
            ).setNetworkName(ssid).setPassphrase(psk).enablePersistentMode(false).build()

            try {
                groupInfoFuture = CompletableDeferred()
                p2pManager.createGroupSuspend(p2pChannel, p2pConfig)
                groupInfoFuture.awaitWithTimeout(
                    Duration.ofSeconds(5),
                    "Waiting for P2P group info",
                    R.string.error_p2p_failed
                )

                val macRes = MacAddressProvider.getP2pDeviceAddress(
                    this@P2pSenderService, p2pManager, p2pChannel
                )
                val p2pMac = macRes.address ?: "02:00:00:00:00:00"
                Log.d(TAG, "Advertised local MAC address: $p2pMac (source=${macRes.source})")

                withTimeoutReason(
                    Duration.ofSeconds(35),
                    "BLE operations",
                    R.string.error_bt_failed
                ) {
                    var gBleClient: ClientBleGatt? = null
                    try {
                        var bleClient: ClientBleGatt? = null
                        for (attempt in 1..3) {
                            val candidate = ClientBleGatt.connect(
                                this@P2pSenderService,
                                RealServerDevice(task.device.device),
                                this@withTimeoutReason,
                            )
                            if (candidate.isConnected) {
                                bleClient = candidate
                                gBleClient = candidate
                                break
                            }
                            Log.w(TAG, "BLE connect failed (attempt $attempt/3, likely GATT_ERROR 133), retrying...")
                            runCatching { candidate.close() }
                            if (attempt < 3) {
                                delay(500)
                            }
                        }
                        if (bleClient == null) {
                            throw IllegalStateException("BLE connect failed after 3 attempts")
                        }

                        bleClient.requestMtu(512)
                        val isColorOsFamily = "${android.os.Build.MANUFACTURER} ${android.os.Build.BRAND}"
                            .lowercase()
                            .let { "oneplus" in it || "oppo" in it || "realme" in it }
                        var showedPermHint = false
                        val permHintJob = if (isColorOsFamily) {
                            launch {
                                delay(1_500L)
                                showedPermHint = true
                                updateNotification(
                                    createPendingNotification(
                                        task.id,
                                        task.device.name,
                                        getString(R.string.waiting_bt_permission)
                                    )
                                )
                            }
                        } else {
                            null
                        }
                        var p2pService = try {
                            var svc = bleClient.discoverServices().findService(BleUtils.SERVICE_UUID)
                            var retryCount = 0
                            while (svc == null && retryCount < 25) {
                                if (!bleClient.isConnected) {
                                    throw IllegalStateException("BLE disconnected while waiting for permission")
                                }
                                retryCount += 1
                                Log.w(TAG, "BLE service 00009955 not found yet (retry #$retryCount/25), waiting for permission grant...")
                                delay(1000)
                                svc = bleClient.discoverServices().findService(BleUtils.SERVICE_UUID)
                            }
                            svc
                        } finally {
                            permHintJob?.cancel()
                            if (showedPermHint) {
                                updateNotification(createPendingNotification(task.id, task.device.name))
                            }
                        }
                        if (p2pService == null) {
                            throw IllegalStateException("BLE service not found")
                        }
                        val deviceInfoChar =
                            p2pService.findCharacteristic(BleUtils.CHAR_STATUS_UUID)
                                ?: throw IllegalStateException("BLE device info char not found")
                        val p2pInfoChar = p2pService.findCharacteristic(BleUtils.CHAR_P2P_UUID)
                            ?: throw IllegalStateException("BLE P2P info char not found")
                        val rdInfo: DeviceInfo =
                            JsonWithUnknownKeys.decodeFromString(deviceInfoChar.read().value.decodeToString())
                        Log.i(TAG, "Remote device: $rdInfo")

                        val cipher = rdInfo.key?.let {
                            BleSecurity.deriveSessionKey(it)
                        }

                        val newP2pInfo = P2pInfo(
                            id = BleUtils.getSenderId(),
                            ssid = cipher?.encrypt(ssid) ?: ssid,
                            psk = cipher?.encrypt(psk) ?: psk,
                            mac = cipher?.encrypt(p2pMac) ?: p2pMac,
                            key = if (cipher != null) {
                                BleSecurity.getEncodedPublicKey()
                            } else {
                                null
                            },
                            port = serverPort,
                            catShare = BuildConfig.VERSION_CODE,
                        )

                        p2pInfoChar.write(
                            DataByteArray(
                                Json.encodeToString(newP2pInfo).toByteArray()
                            )
                        )
                    } finally {
                        gBleClient?.close()
                    }
                }

                val transferJob = async {
                    websocketConnectFuture.awaitWithTimeout(
                        Duration.ofSeconds(10),
                        "Waiting for WS connect",
                        R.string.error_send_timeout_ws
                    )
                    handshakeCompleteFuture.awaitWithTimeout(
                        Duration.ofSeconds(5),
                        "Waiting for handshake",
                        R.string.error_send_timeout_handshake
                    )
                    transferStartFuture.awaitWithTimeout(
                        Duration.ofSeconds(30),
                        "Waiting for start transfer",
                        R.string.error_send_timeout_handshake
                    )
                    transferCompleteFuture.await()
                    withTimeoutOrNull(5000L) {
                        statusFuture.await()
                    }
                }
                val status = select {
                    statusFuture.onAwait { it }
                    transferJob.onAwait { it }
                }

                if (status != null) {
                    if (status.first == 3 && status.second == "user refuse") {
                        throw CancelledByUserException(true)
                    }
                    if (status.first == 1) {
                        delay(1000)
                        transferJob.cancel()
                        return@coroutineScope
                    }
                    throw RuntimeException("Transfer terminated with $status")
                } else {
                    throw TimeoutException("Status timed out")
                }
            } finally {
                try {
                    p2pManager.removeGroupSuspend(p2pChannel)
                } catch (e: Throwable) {
                    // Ignore
                    e.printStackTrace()
                }
            }
        } finally {
            activeHttpServer = null
            wsCloseFuture.complete(Unit)
            runCatching { httpServer.stop(100, 300) }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        @Suppress("DEPRECATION")
        val task = intent?.getParcelableExtra<TaskInfo>("task")
        if (task == null) {
            if (currentJob == null) {
                startForeground(
                    NotificationUtils.SENDER_FG_ID,
                    createPendingNotification(0, ""),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (!MyApplication.getInstance().setBusy()) {
            Log.i(TAG, "Application is busy, skipping")
            NotificationUtils.showBusyToast(this)
            if (currentJob == null) {
                startForeground(
                    NotificationUtils.SENDER_FG_ID,
                    createPendingNotification(task.id, task.device.name),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        cancelRequested.set(false)
        // Must call startForeground() synchronously on main thread to avoid ForegroundServiceDidNotStartInTimeException
        startForeground(
            NotificationUtils.SENDER_FG_ID,
            createPendingNotification(task.id, task.device.name),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val transferId = "p2p_send_${task.id}"
        val visListener: (Boolean) -> Unit = { isForeground ->
            if (!isForeground) {
                val t = TransferUiState.activeTransfer.value
                if (t != null && t.id == transferId) {
                    val noti = if (!t.isIndeterminate && t.totalBytes > 0L) {
                        createProgressNotification(task.id, task.device.name, t.totalBytes, t.bytesDone)
                    } else {
                        createPendingNotification(task.id, task.device.name, t.statusText)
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
                peerName = task.device.name,
                statusText = getString(R.string.noti_connecting),
                isIndeterminate = true,
                onCancel = { cancel(task.id) }
            )
        )
        val job = serviceScope.launch {
            try {
                runTask(task)
                // Allow ColorOS / Android 16 ProgressStyle bar animation to finish reaching 100%
                if (task.files.any { it.textContent == null }) {
                    delay(700L)
                }
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createCompletedNotification(task)
                )
            } catch (e: CancelledByUserException) {
                Log.i(TAG, "Cancelled by user")
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createFailedNotification(task.device.name, e)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to process task", e)
                notificationManager.notify(
                    NotificationUtils.SENDER_FG_ID,
                    createFailedNotification(task.device.name, e)
                )
            } finally {
                TransferUiState.removeVisibilityListener(visListener)
                TransferUiState.clearActiveTransfer(transferId)
                // Detach instead of remove so the terminal Live Update on SENDER_FG_ID stays visible
                // and auto-dismisses after setTimeoutAfter(8_000L).
                stopForeground(STOP_FOREGROUND_DETACH)
                MyApplication.getInstance().clearBusy()
                synchronized(currentTaskLock) {
                    curreentTaskId = null
                    currentJob = null
                }
                stopSelf()
            }
        }

        synchronized(currentTaskLock) {
            curreentTaskId = task.id
            currentJob = job
        }

        return START_NOT_STICKY
    }

    fun cancel(taskId: Int) {
        synchronized(currentTaskLock) {
            if (curreentTaskId == taskId) {
                Log.i(TAG, "Cancelling send taskId=$taskId")
                cancelRequested.set(true)
                currentJob?.cancel(CancelledByUserException(false))
                val server = activeHttpServer
                if (server != null) {
                    serviceScope.launch {
                        runCatching { server.stop(0, 100) }
                    }
                }
            }
        }
    }

    private fun createNotificationBuilder(@DrawableRes icon: Int): NotificationCompat.Builder {
        return NotificationCompat.Builder(this, NotificationUtils.SENDER_CHAN_ID)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon)
            .setPriority(NotificationCompat.PRIORITY_MAX)
    }

    private fun createCancelSendingAction(taskId: Int) = NotificationCompat.Action.Builder(
        R.drawable.ic_close,
        getString(android.R.string.cancel),
        PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL_SENDING).setPackage(packageName).putExtra("taskId", taskId),
            PendingIntent.FLAG_IMMUTABLE
        )
    ).build()

    private fun createPendingNotification(
        taskId: Int,
        targetName: String,
        contentText: String = getString(R.string.noti_connecting)
    ) =
        NotificationUtils.applyLiveUpdateProgress(
            createNotificationBuilder(R.drawable.ic_upload_file)
                .setSubText(targetName)
                .setContentTitle(getString(R.string.preparing_transmission))
                .setContentText(contentText)
                .addAction(createCancelSendingAction(taskId)),
            progressPercent = null,
            shortCriticalText = getString(R.string.sending)
        ).build()

    private fun createProgressNotification(
        taskId: Int,
        targetName: String,
        totalSize: Long,
        processedSize: Long
    ): Notification {
        val n = createNotificationBuilder(R.drawable.ic_upload_file)
            .setContentTitle(getString(R.string.sending))
            .setSubText(targetName)
            .addAction(createCancelSendingAction(taskId))
            .setOnlyAlertOnce(true)

        val progress = if (totalSize > 0L) {
            ((100.0 * processedSize.toDouble()) / totalSize.toDouble()).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val f1 = Formatter.formatShortFileSize(this, processedSize)
        val f2 = Formatter.formatShortFileSize(this, totalSize)
        n.setContentText("$f1 / $f2 | $progress%")

        return NotificationUtils.applyLiveUpdateProgress(
            n,
            progressPercent = progress,
            shortCriticalText = "$progress%"
        ).build()
    }

    private fun createFailedNotification(targetName: String, exception: Throwable?): Notification {
        val builder = createNotificationBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.send_fail))
            .setSubText(targetName)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_warning, 0xFFD32F2F.toInt()))
            .setContentText(
                if (exception != null && exception is ExceptionWithMessage) {
                    exception.getMessage(this)
                } else if (exception != null && exception is CancelledByUserException) {
                    if (exception.isRemote) {
                        getString(R.string.cancelled_by_user_remote)
                    } else {
                        getString(R.string.cancelled_by_user_local)
                    }
                } else {
                    getString(R.string.noti_send_interrupted)
                }
            )
        NotificationUtils.attachDismissOnTap(this, builder, NotificationUtils.SENDER_FG_ID)
        return NotificationUtils.applyLiveUpdateStatus(
            builder,
            shortCriticalText = getString(R.string.live_update_failed)
        ).build()
    }

    private fun createCompletedNotification(task: TaskInfo): Notification {
        val contentText = when {
            task.files.size == 1 && task.files[0].textContent != null ->
                getString(R.string.noti_send_complete_text, task.files[0].textContent)
            task.files.size == 1 && task.files[0].name.isNotBlank() ->
                task.files[0].name
            else ->
                resources.getQuantityString(R.plurals.noti_send_complete, task.files.size, task.files.size)
        }
        val builder = createNotificationBuilder(R.drawable.ic_done)
            .setContentTitle(getString(R.string.send_ok))
            .setSubText(task.device.name)
            .setContentText(contentText)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_done, 0xFF2E7D32.toInt()))
        NotificationUtils.attachDismissOnTap(this, builder, NotificationUtils.SENDER_FG_ID)
        return NotificationUtils.applyLiveUpdateStatus(
            builder,
            shortCriticalText = getString(R.string.live_update_done)
        ).build()
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification(n: Notification) {
        notificationManager.notify(NotificationUtils.SENDER_FG_ID, n)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        runCatching { unregisterReceiver(internalReceiver) }
    }

    companion object {
        private const val ACTION_VERSION_NEGOTIATION = "versionNegotiation"

        private const val ACTION_CANCEL_SENDING = "${BuildConfig.APPLICATION_ID}.CANCEL_SENDING"

        @Volatile
        private var cachedKeyStore: java.security.KeyStore? = null
        private val keyStoreLock = Any()

        private fun getOrCreateKeyStore(): java.security.KeyStore {
            cachedKeyStore?.let { return it }
            return synchronized(keyStoreLock) {
                cachedKeyStore ?: buildKeyStore {
                    certificate("sampleAlias") {
                        password = "foobar"
                        domains = listOf("127.0.0.1", "0.0.0.0", "localhost")
                    }
                }.also { cachedKeyStore = it }
            }
        }

        fun getIntent(context: Context, task: TaskInfo): Intent {
            return Intent(context, P2pSenderService::class.java).apply {
                putExtra("task", task)
                val uris = task.files.map { it.uri }.filter { it != Uri.EMPTY }
                if (uris.isNotEmpty()) {
                    clipData = ClipData.newRawUri("Shared Files", uris.first()).apply {
                        for (i in 1 until uris.size) {
                            addItem(ClipData.Item(uris[i]))
                        }
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

        fun startTaskChecked(context: Context, task: TaskInfo): Boolean {
            if (MyApplication.getInstance().getBusy()) {
                NotificationUtils.showBusyToast(context)
                return false
            }
            ContextCompat.startForegroundService(context, getIntent(context, task))
            return true
        }
    }
}