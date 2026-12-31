package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.FakeTrustManager
import moe.reimu.catshare.MyApplication
import moe.reimu.catshare.R
import moe.reimu.catshare.exceptions.CancelledByUserException
import moe.reimu.catshare.exceptions.ExceptionWithMessage
import moe.reimu.catshare.models.P2pInfo
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.models.WebSocketMessage
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ProgressCounter
import moe.reimu.catshare.utils.ActiveTransfer
import moe.reimu.catshare.utils.PendingConfirmRequest
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferDirection
import moe.reimu.catshare.utils.TransferUiState
import moe.reimu.catshare.utils.awaitWithTimeout
import moe.reimu.catshare.utils.checkP2pPermissions
import moe.reimu.catshare.utils.connectSuspend
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import moe.reimu.catshare.utils.sendStatusIgnoreException
import okhttp3.ConnectionPool
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLContext
import kotlin.math.min
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import androidx.core.net.toUri
import moe.reimu.catshare.utils.ZipPathValidatorCallback

class P2pReceiverService : BaseP2pService() {
    private lateinit var notificationManager: NotificationManagerCompat

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CANCEL_RECEIVING -> {
                    cancel(intent.getIntExtra("taskId", -1))
                }
            }
        }
    }
    private var internalReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()

        Log.d(TAG, "onCreate")

        if (!checkP2pPermissions()) {
            stopSelf()
            return
        }

        notificationManager = NotificationManagerCompat.from(this)

        registerInternalBroadcastReceiver(internalReceiver, IntentFilter().apply {
            addAction(ACTION_CANCEL_RECEIVING)
        })
        internalReceiverRegistered = true
    }

    private var p2pFuture = CompletableDeferred<Pair<WifiP2pInfo, WifiP2pGroup>>()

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
                Log.d(P2pReceiverService.TAG, "P2P info: $connInfo, P2P group: $group")

                if (connInfo.groupFormed && !connInfo.isGroupOwner && group != null) {
                    p2pFuture.complete(Pair(connInfo, group))
                }
            }
        }
    }


    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val currentTaskLock = Any()
    private var currentJob: Job? = null
    private var currentTaskId: Int? = null
    private val cancelRequested = AtomicBoolean(false)
    @Volatile
    private var activeHttpClient: HttpClient? = null
    @Volatile
    private var activeWsSession: io.ktor.websocket.WebSocketSession? = null
    @Volatile
    private var activeRemoteTaskId: String? = null

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        val info = intent?.getParcelableExtra<P2pInfo>("p2p_info")
        if (info == null) {
            if (currentJob == null) {
                startForeground(
                    NotificationUtils.RECEIVER_FG_ID,
                    createPrepareNotification(getString(R.string.noti_connecting)),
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
                    NotificationUtils.RECEIVER_FG_ID,
                    createPrepareNotification(getString(R.string.noti_connecting)),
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
            NotificationUtils.RECEIVER_FG_ID,
            createPrepareNotification(getString(R.string.noti_connecting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val localTaskId = Random.nextInt()
        val transferId = "p2p_recv_$localTaskId"
        val latestProgressNoti = java.util.concurrent.atomic.AtomicReference<Notification?>(null)
        val latestAskingNoti = java.util.concurrent.atomic.AtomicReference<Notification?>(null)
        val visListener: (Boolean) -> Unit = { isForeground ->
            if (!isForeground) {
                (latestAskingNoti.get() ?: latestProgressNoti.get())?.let { noti ->
                    notificationManager.notify(NotificationUtils.RECEIVER_LIVE_ID, noti)
                }
            } else if (latestAskingNoti.get() == null || TransferUiState.isMainForeground.value) {
                notificationManager.cancel(NotificationUtils.RECEIVER_LIVE_ID)
            }
        }
        TransferUiState.addVisibilityListener(visListener)
        TransferUiState.updateActiveTransfer(
            ActiveTransfer(
                id = transferId,
                direction = TransferDirection.RECEIVING,
                peerName = getString(R.string.unknown),
                statusText = getString(R.string.noti_connecting),
                isIndeterminate = true,
                onCancel = { cancel(localTaskId) }
            )
        )
        val job = serviceScope.launch {
            var postedTerminal = false
            try {
                runReceive(
                    p2pInfo = info,
                    localTaskId = localTaskId,
                    transferId = transferId,
                    onProgressNoti = { latestProgressNoti.set(it) },
                    onAskingNoti = { latestAskingNoti.set(it) }
                )
                postedTerminal = true
            } catch (e: CancelledByUserException) {
                Log.i(TAG, "Cancelled by user")
                notificationManager.notify(
                    NotificationUtils.RECEIVER_LIVE_ID,
                    createFailedNotification(e)
                )
                postedTerminal = true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to process task", e)
                notificationManager.notify(
                    NotificationUtils.RECEIVER_LIVE_ID,
                    createFailedNotification(e)
                )
                postedTerminal = true
            } finally {
                TransferUiState.removeVisibilityListener(visListener)
                TransferUiState.clearPendingConfirm(localTaskId)
                TransferUiState.clearActiveTransfer(transferId)
                if (!postedTerminal) {
                    notificationManager.cancel(NotificationUtils.RECEIVER_LIVE_ID)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                MyApplication.getInstance().clearBusy()
                synchronized(currentTaskLock) {
                    currentTaskId = null
                    currentJob = null
                }
                stopSelf()
            }
        }

        synchronized(currentTaskLock) {
            currentTaskId = localTaskId
            currentJob = job
        }

        return START_NOT_STICKY
    }

    private fun createContentValues(file: File): ContentValues {
        val extension = file.extension
        val mimeType = if (extension.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        } else null

        return ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType ?: "application/octet-stream")
            put(
                MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CatShare EX"
            )
        }
    }

    private fun createNotificationBuilder(@DrawableRes icon: Int): NotificationCompat.Builder {
        return NotificationCompat.Builder(this, NotificationUtils.RECEIVER_CHAN_ID)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(icon).setPriority(NotificationCompat.PRIORITY_MAX)
    }

    private fun createPrepareNotification(description: String) =
        NotificationCompat.Builder(this, NotificationUtils.RECEIVER_FG_CHAN_ID)
            .setSmallIcon(R.drawable.ic_downloading)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentTitle(getString(R.string.preparing_transmission))
            .setContentText(description)
            .build()

    private fun createAskingNotification(
        taskId: Int,
        senderName: String,
        fileName: String,
        fileCount: Int,
        totalSize: Long,
        thumbnail: Bitmap?,
        textContent: String?,
        remainingSeconds: Int? = null,
        onlyAlertOnce: Boolean = false
    ): Notification {
        val fmtSize = Formatter.formatShortFileSize(this, totalSize)
        val baseText = when {
            textContent != null -> resources.getString(R.string.noti_request_desc_text)
            fileCount == 1 && fileName.isNotBlank() -> "$fileName · $fmtSize"
            else -> resources.getQuantityString(
                R.plurals.noti_request_desc, fileCount, fileCount, fmtSize
            )
        }
        val contentText = if (remainingSeconds != null) {
            "$baseText · ${remainingSeconds}s"
        } else {
            baseText
        }

        val dismissIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_DISMISSED).setPackage(packageName).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_ACCEPTED).setPackage(packageName).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val n = createNotificationBuilder(R.drawable.ic_downloading).setContentTitle(senderName)
            .setContentText(contentText)
            .setOnlyAlertOnce(onlyAlertOnce)
            .addAction(R.drawable.ic_done, getString(R.string.accept), acceptIntent)
            .addAction(R.drawable.ic_close, getString(R.string.reject), dismissIntent)
            .setDeleteIntent(dismissIntent)

        if (thumbnail != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            n.setStyle(NotificationCompat.BigPictureStyle().bigPicture(thumbnail))
        }
        if (textContent != null) {
            n.setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$contentText\n$textContent")
            )
        }

        val shortText = if (remainingSeconds != null) {
            "${getString(R.string.live_update_waiting)} ${remainingSeconds}s"
        } else {
            getString(R.string.live_update_waiting)
        }
        NotificationUtils.applyLiveUpdateIncoming(n, shortText)

        return n.build()
    }

    private fun createProgressNotification(
        taskId: Int, senderName: String, totalSize: Long, processedSize: Long?
    ): Notification {
        val cancelIntent = PendingIntent.getBroadcast(
            this,
            taskId,
            Intent(ACTION_CANCEL_RECEIVING).setPackage(packageName).apply { putExtra("taskId", taskId) },
            PendingIntent.FLAG_IMMUTABLE
        )

        val n =
            createNotificationBuilder(R.drawable.ic_downloading).setContentTitle(getString(R.string.receiving))
                .setSubText(senderName)
                .addAction(R.drawable.ic_close, getString(android.R.string.cancel), cancelIntent)
                .setOnlyAlertOnce(true)
        var text = getString(R.string.preparing)

        val progressPct: Int? = if (processedSize != null && totalSize > 0L) {
            val progress = ((100.0 * processedSize.toDouble()) / totalSize.toDouble()).toInt().coerceIn(0, 100)
            val f1 = Formatter.formatShortFileSize(this, processedSize)
            val f2 = Formatter.formatShortFileSize(this, totalSize)
            text = "$f1 / $f2 | $progress%"
            progress
        } else {
            null
        }
        n.setContentText(text)

        return NotificationUtils.applyLiveUpdateProgress(
            n,
            progressPercent = progressPct,
            shortCriticalText = if (progressPct != null) "$progressPct%" else getString(R.string.receiving)
        ).build()
    }

    private fun createCompletedNotification(
        taskId: Int, senderName: String, receivedFiles: List<ReceivedFile>, isPartial: Boolean
    ): Notification {
        val contentText = when {
            !isPartial && receivedFiles.size == 1 -> receivedFiles.first().name
            isPartial -> resources.getQuantityString(
                R.plurals.noti_complete_partial, receivedFiles.size, receivedFiles.size
            )
            else -> resources.getQuantityString(
                R.plurals.noti_complete, receivedFiles.size, receivedFiles.size
            )
        }
        val builder =
            createNotificationBuilder(R.drawable.ic_done).setContentTitle(getString(R.string.recv_ok))
                .setSubText(senderName).setAutoCancel(true).setContentText(contentText)
                .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_done, 0xFF2E7D32.toInt()))
        if (receivedFiles.size > 1) {
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(receivedFiles.take(5).joinToString("\n") { it.name })
            )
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
        val openPendingIntent = PendingIntent.getActivity(
            this,
            taskId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissPendingIntent = PendingIntent.getBroadcast(
            this,
            NotificationUtils.RECEIVER_LIVE_ID,
            Intent(this, NotificationDismissReceiver::class.java).apply {
                putExtra(NotificationDismissReceiver.EXTRA_NOTIFICATION_ID, NotificationUtils.RECEIVER_LIVE_ID)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.setContentIntent(openPendingIntent)
            .addAction(R.drawable.ic_close, getString(R.string.close), dismissPendingIntent)
            .addAction(0, getString(R.string.open), openPendingIntent)
        return NotificationUtils.applyLiveUpdateStatus(
            builder,
            shortCriticalText = getString(R.string.live_update_done),
            timeoutMs = 5 * 60_000L
        ).build()
    }

    private fun createTextCopiedNotification(senderName: String, textContent: String): Notification {
        val builder = createNotificationBuilder(R.drawable.ic_done)
            .setContentTitle(getString(R.string.msg_copied_to_clipboard))
            .setSubText(senderName)
            .setContentText(textContent)
            .setLargeIcon(NotificationUtils.getStatusBadgeBitmap(this, R.drawable.ic_done, 0xFF2E7D32.toInt()))
            .setStyle(NotificationCompat.BigTextStyle().bigText(textContent))
        NotificationUtils.attachDismissOnTap(this, builder, NotificationUtils.RECEIVER_LIVE_ID)
        return NotificationUtils.applyLiveUpdateStatus(
            builder,
            shortCriticalText = getString(R.string.live_update_copied),
            timeoutMs = 5_000L
        ).build()
    }

    private fun createFailedNotification(exception: Throwable?): Notification {
        val builder = createNotificationBuilder(R.drawable.ic_warning)
            .setContentTitle(getString(R.string.recv_fail))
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
        NotificationUtils.attachDismissOnTap(this, builder, NotificationUtils.RECEIVER_LIVE_ID)
        return NotificationUtils.applyLiveUpdateStatus(
            builder,
            shortCriticalText = getString(R.string.live_update_failed)
        ).build()
    }

    @SuppressLint("MissingPermission")
    private fun updateLiveNotification(n: Notification) {
        notificationManager.notify(NotificationUtils.RECEIVER_LIVE_ID, n)
    }

    @SuppressLint("MissingPermission")
    private suspend fun runReceive(
        p2pInfo: P2pInfo,
        localTaskId: Int,
        transferId: String,
        onProgressNoti: (Notification?) -> Unit,
        onAskingNoti: (Notification?) -> Unit
    ) = coroutineScope {
        val client = HttpClient(OkHttp) {
            install(WebSockets)
            engine {
                config {
                    val sslContext = SSLContext.getInstance("TLSv1.2")
                    val tm = FakeTrustManager()
                    sslContext.init(null, arrayOf(tm), SecureRandom())

                    connectTimeout(3, TimeUnit.SECONDS)
                    connectionPool(
                        ConnectionPool(5, 10, TimeUnit.SECONDS)
                    )
                    sslSocketFactory(sslContext.socketFactory, tm)
                    hostnameVerifier { _, _ -> true }
                }
            }
        }

        val p2pConfig = WifiP2pConfig.Builder()
            .setNetworkName(p2pInfo.ssid)
            .setPassphrase(p2pInfo.psk)
            .build()

        activeHttpClient = client
        client.use { client ->
            p2pFuture = CompletableDeferred()
            val groupInfo = p2pManager.requestGroupInfo(p2pChannel)
            if (groupInfo != null) {
                Log.i(TAG, "A P2P group already exists, trying to remove")
                p2pManager.removeGroupSuspend(p2pChannel)
            }
            p2pManager.connectSuspend(p2pChannel, p2pConfig)
            try {
                val (wifiP2pInfo, wifiP2pGroup) = p2pFuture.awaitWithTimeout(
                    Duration.ofSeconds(10), "Waiting for P2P connect", R.string.error_p2p_failed
                )

                val hostPort = "${wifiP2pInfo.groupOwnerAddress.hostAddress}:${p2pInfo.port}"

                val sendRequestFuture = CompletableDeferred<JSONObject>()
                val statusFuture = CompletableDeferred<Pair<Int, String>>()
                // Set once everything has been received. The sender closes the connection as soon
                // as it has acknowledged our final status, which is then no longer an error.
                val received = AtomicBoolean(false)

                val wsSession = client.webSocketSession("wss://${hostPort}/websocket")
                activeWsSession = wsSession

                val downloadJob = async {
                    val sendRequestPayload = sendRequestFuture.awaitWithTimeout(
                        Duration.ofSeconds(5), "Waiting for send request",
                        R.string.err_recv_req_timeout
                    )

                    val taskId = sendRequestPayload.optString(
                        "taskId", sendRequestPayload.optString("id")
                    )
                    activeRemoteTaskId = taskId
                    val senderName = sendRequestPayload.getString("senderName")
                    val fileName = sendRequestPayload.getString("fileName")
                    val totalSize = sendRequestPayload.getLong("totalSize")
                    val fileCount = sendRequestPayload.getInt("fileCount")
                    val rawText = if (sendRequestPayload.has("catShareText") && !sendRequestPayload.isNull("catShareText")) {
                        sendRequestPayload.optString("catShareText").takeIf { it.isNotEmpty() && it != "null" }
                    } else {
                        null
                    }
                    val textContent = rawText

                    val thumbPath = sendRequestPayload.optString("thumbnail")
                    val bigPicture = if (thumbPath.isNotEmpty()) {
                        val thumbUrl = "https://${hostPort}$thumbPath"
                        Log.d(TAG, "Fetching thumbnail from $thumbUrl")

                        val body = client.get(thumbUrl).bodyAsBytes()
                        BitmapFactory.decodeByteArray(body, 0, body.size)
                    } else null

                    if (!AppSettings(this@P2pReceiverService).autoAccept) {
                        val timeoutSeconds = 30
                        val sendAction: (String) -> Unit = { action ->
                            sendBroadcast(
                                Intent(action).setPackage(packageName).putExtra("taskId", localTaskId)
                            )
                        }
                        val postConfirmState: (Int, Boolean) -> Unit = { sec, onlyAlertOnce ->
                            TransferUiState.setPendingConfirm(
                                PendingConfirmRequest(
                                    taskId = localTaskId,
                                    senderName = senderName,
                                    fileName = fileName,
                                    fileCount = fileCount,
                                    totalSize = totalSize,
                                    thumbnail = bigPicture,
                                    textContent = textContent,
                                    remainingSeconds = sec,
                                    onAccept = { sendAction(ACTION_ACCEPTED) },
                                    onReject = { sendAction(ACTION_DISMISSED) }
                                )
                            )
                            val asking = createAskingNotification(
                                localTaskId,
                                senderName,
                                fileName,
                                fileCount,
                                totalSize,
                                bigPicture,
                                textContent,
                                remainingSeconds = sec,
                                onlyAlertOnce = onlyAlertOnce
                            )
                            onAskingNoti(asking)
                            if (!TransferUiState.isMainForeground.value) {
                                updateLiveNotification(asking)
                            }
                        }

                        postConfirmState(timeoutSeconds, false)

                        val countdownJob = launch {
                            for (sec in (timeoutSeconds - 1) downTo 1) {
                                delay(1000L)
                                postConfirmState(sec, true)
                            }
                        }

                        val userResponse = try {
                            withTimeoutOrNull(timeoutSeconds * 1000L) {
                                waitForAction(localTaskId)
                            }
                        } finally {
                            countdownJob.cancel()
                            onAskingNoti(null)
                            TransferUiState.clearPendingConfirm(localTaskId)
                        }

                        if (userResponse != true) {
                            wsSession.sendStatusIgnoreException(
                                99,
                                taskId,
                                3,
                                "user refuse"
                            )
                            throw CancelledByUserException(false)
                        }
                    }

                    if (textContent != null) {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("Shared Text", textContent))

                        TransferUiState.addReceivedCard(
                            peerName = senderName,
                            files = emptyList(),
                            textContent = textContent
                        )
                        if (!TransferUiState.isMainForeground.value) {
                            updateLiveNotification(createTextCopiedNotification(senderName, textContent))
                        }
                        showTextCopiedToast()

                        received.set(true)
                        wsSession.sendStatusIgnoreException(99, taskId, 1, "ok")
                        delay(1000)
                        return@async
                    }

                    val initialProgressNoti = createProgressNotification(
                        localTaskId, senderName, totalSize, null
                    )
                    onProgressNoti(initialProgressNoti)
                    TransferUiState.updateActiveTransfer(
                        ActiveTransfer(
                            id = transferId,
                            direction = TransferDirection.RECEIVING,
                            peerName = senderName,
                            statusText = getString(R.string.receiving),
                            bytesDone = 0L,
                            totalBytes = totalSize,
                            isIndeterminate = totalSize <= 0L,
                            onCancel = { cancel(localTaskId) }
                        )
                    )
                    if (!TransferUiState.isAppForeground.value) {
                        updateLiveNotification(initialProgressNoti)
                    }

                    val downloadUrl = "https://${hostPort}/download?taskId=${taskId}"

                    val files = client.prepareGet(downloadUrl).execute { downloadRes ->
                        Log.i(TAG, "Download response status=${downloadRes.status}")
                        if (downloadRes.status.value !in 200..299) {
                            throw IllegalStateException("Download failed with HTTP ${downloadRes.status}")
                        }
                        val ist = downloadRes.bodyAsChannel().toInputStream()

                        val progress = ProgressCounter(totalSize) { total, processed ->
                            TransferUiState.updateActiveTransfer(
                                ActiveTransfer(
                                    id = transferId,
                                    direction = TransferDirection.RECEIVING,
                                    peerName = senderName,
                                    statusText = getString(R.string.receiving),
                                    bytesDone = processed,
                                    totalBytes = total,
                                    isIndeterminate = total <= 0L,
                                    onCancel = { cancel(localTaskId) }
                                )
                            )
                            val noti = createProgressNotification(
                                localTaskId,
                                senderName,
                                total,
                                processed
                            )
                            onProgressNoti(noti)
                            if (!TransferUiState.isAppForeground.value) {
                                updateLiveNotification(noti)
                            }
                        }

                        ZipInputStream(ist).use { zipStream ->
                            saveArchive(zipStream, progress)
                        }
                    }

                    if (files.isNotEmpty()) {
                        val extractedText = if (files.size == 1 &&
                            (files[0].name.equals("sharedText.txt", ignoreCase = true) ||
                                (files[0].mimeType.startsWith("text/") &&
                                    (sendRequestPayload.optString("type").equals("text", ignoreCase = true) ||
                                        files[0].name.startsWith("sharedText", ignoreCase = true))))
                        ) {
                            runCatching {
                                contentResolver.openInputStream(files[0].uri)?.bufferedReader(Charsets.UTF_8)?.use {
                                    it.readText()
                                }?.takeIf { it.isNotEmpty() }
                            }.getOrNull()
                        } else {
                            null
                        }

                        if (extractedText != null) {
                            runCatching { contentResolver.delete(files[0].uri, null, null) }
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm.setPrimaryClip(ClipData.newPlainText("Shared Text", extractedText))
                            TransferUiState.addReceivedCard(
                                peerName = senderName,
                                files = emptyList(),
                                textContent = extractedText
                            )
                            if (!TransferUiState.isMainForeground.value) {
                                updateLiveNotification(createTextCopiedNotification(senderName, extractedText))
                            }
                            showTextCopiedToast()
                        } else {
                            TransferUiState.addReceivedCard(
                                peerName = senderName,
                                files = files,
                                isPartial = files.size != fileCount
                            )
                            if (!TransferUiState.isMainForeground.value) {
                                // Allow ColorOS / Android 16 ProgressStyle bar animation to finish reaching 100%
                                delay(700L)
                                notificationManager.notify(
                                    NotificationUtils.RECEIVER_LIVE_ID, createCompletedNotification(
                                        localTaskId, senderName, files, files.size != fileCount
                                    )
                                )
                            }
                        }
                        received.set(true)
                        wsSession.sendStatusIgnoreException(99, taskId, 1, "ok")
                        delay(1000)
                    } else {
                        throw IllegalStateException("Failed to receive any file")
                    }
                }

                while (true) {
                    val run = select {
                        wsSession.incoming.onReceiveCatching { result ->
                            val frame = result.getOrNull()
                            if (frame == null) {
                                if (received.get()) {
                                    return@onReceiveCatching false
                                }
                                throw result.exceptionOrNull()
                                    ?: ClosedReceiveChannelException("WebSocket closed")
                            }

                            val text = (frame as? Frame.Text)?.readText()
                                ?: throw IllegalArgumentException("Got non-text frame")
                            val message = WebSocketMessage.fromText(text)
                                ?: throw IllegalArgumentException("Failed to parse message")

                            Log.d(TAG, "WS message: $message")

                            if (message.type != "action") {
                                return@onReceiveCatching true// We only care about `action`
                            }

                            val payload = message.payload ?: return@onReceiveCatching true

                            val r = when (message.name.lowercase()) {
                                "versionnegotiation" -> {
                                    val inVersion = payload.optInt("version", 1)
                                    val currentVersion = min(inVersion, 1)

                                    JSONObject()
                                        .put("version", currentVersion)
                                        .put("threadLimit", 5)
                                }

                                "sendrequest" -> {
                                    sendRequestFuture.complete(payload)
                                    null
                                }

                                "status" -> {
                                    statusFuture.complete(
                                        Pair(
                                            payload.optInt("type"), payload.optString("reason")
                                        )
                                    )
                                    null
                                }

                                else -> {
                                    null
                                }
                            }

                            val ack = WebSocketMessage("ack", message.id, message.name, r)
                            wsSession.send(Frame.Text(ack.toText()))
                            true
                        }
                        downloadJob.onAwait {
                            // Completed successfully
                            false
                        }
                        statusFuture.onAwait { status ->
                            if (received.get()) {
                                return@onAwait false
                            }
                            if (status.first == 3 && status.second == "user refuse") {
                                throw CancelledByUserException(true)
                            }
                            throw RuntimeException("Transfer terminated with $status")
                        }
                    }

                    if (!run) {
                        break
                    }
                }
            } finally {
                activeWsSession = null
                activeRemoteTaskId = null
                activeHttpClient = null
                p2pManager.removeGroup(p2pChannel, null)
                p2pManager.cancelConnect(p2pChannel, null)
            }
        }
    }

    private fun saveArchive(
        zipStream: ZipInputStream,
        progress: ProgressCounter
    ): List<ReceivedFile> {
        val receivedFiles = mutableListOf<ReceivedFile>()
        var processedSize = 0L

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Disable validation as we only use the file name anyway
            dalvik.system.ZipPathValidator.setCallback(ZipPathValidatorCallback)
        }

        val buffer = ByteArray(256 * 1024)
        while (true) {
            val entry = zipStream.nextEntry ?: break
            if (entry.isDirectory) {
                continue
            }

            Log.d(P2pReceiverService.TAG, "Entry ${entry.name}")

            val entryFile = File(entry.name)
            val values = createContentValues(entryFile)

            try {
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
                    ?: throw RuntimeException("Failed to write ${entryFile.name} to media store")

                try {
                    val os = contentResolver.openOutputStream(uri)
                        ?: throw RuntimeException("Failed to open ${entryFile.name}")

                    os.use {
                        while (true) {
                            if (cancelRequested.get()) {
                                throw CancelledByUserException(false)
                            }
                            val readLen = zipStream.read(buffer)
                            if (readLen == -1) {
                                break
                            }
                            os.write(buffer, 0, readLen)

                            processedSize += readLen.toLong()
                            progress.update(processedSize)
                        }
                    }

                    receivedFiles.add(
                        ReceivedFile(
                            entryFile.name,
                            uri,
                            values.getAsString(MediaStore.Downloads.MIME_TYPE)
                        )
                    )
                } catch (e: Throwable) {
                    // Remove failed files
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            } catch (e: CancelledByUserException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to receive ${entryFile.name}, stopping", e)
                break
            }
        }

        Log.d(TAG, "Received ${receivedFiles.size} files")

        return receivedFiles
    }

    private suspend fun waitForAction(taskId: Int) = suspendCancellableCoroutine {
        val unregistered = AtomicBoolean(false)
        lateinit var receiver: BroadcastReceiver
        fun safeUnregister() {
            if (unregistered.compareAndSet(false, true)) {
                runCatching { unregisterReceiver(receiver) }
            }
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra("taskId", -1) != taskId) {
                    return
                }

                when (intent.action) {
                    ACTION_ACCEPTED -> {
                        safeUnregister()
                        it.resume(true) { _, _, _ -> }
                    }
                    ACTION_DISMISSED -> {
                        safeUnregister()
                        it.resume(false) { _, _, _ -> }
                    }
                }
            }
        }

        registerInternalBroadcastReceiver(receiver, IntentFilter().apply {
            addAction(ACTION_ACCEPTED)
            addAction(ACTION_DISMISSED)
        })

        it.invokeOnCancellation {
            safeUnregister()
        }
    }

    fun cancel(taskId: Int) {
        synchronized(currentTaskLock) {
            if (currentTaskId == taskId) {
                Log.i(TAG, "Cancelling receive taskId=$taskId")
                cancelRequested.set(true)
                val ws = activeWsSession
                val remoteId = activeRemoteTaskId
                val client = activeHttpClient
                currentJob?.cancel(CancelledByUserException(false))
                serviceScope.launch {
                    if (ws != null && remoteId != null) {
                        withTimeoutOrNull(400L) {
                            ws.sendStatusIgnoreException(99, remoteId, 3, "user refuse")
                        }
                    }
                    runCatching { client?.close() }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        Log.d(TAG, "onDestroy")
        serviceScope.cancel()

        if (internalReceiverRegistered) {
            unregisterReceiver(internalReceiver)
        }
    }

    private fun showTextCopiedToast() {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                this@P2pReceiverService,
                R.string.msg_copied_to_clipboard,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        fun getIntent(context: Context, p2pInfo: P2pInfo): Intent {
            return Intent(context, P2pReceiverService::class.java).apply {
                putExtra("p2p_info", p2pInfo)
            }
        }

        private val ACTION_DISMISSED = "${BuildConfig.APPLICATION_ID}.NOTIFICATION_DISMISSED"
        private val ACTION_ACCEPTED = "${BuildConfig.APPLICATION_ID}.NOTIFICATION_ACCEPTED"
        private val ACTION_CANCEL_RECEIVING = "${BuildConfig.APPLICATION_ID}.CANCEL_RECEIVING"
    }
}