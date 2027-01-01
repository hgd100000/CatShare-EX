package moe.reimu.catshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.reimu.catshare.models.DiscoveredDevice
import moe.reimu.catshare.models.FileInfo
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.nfc.NfcForegroundDispatch
import moe.reimu.catshare.nfc.transport.OppoNdefHceService
import moe.reimu.catshare.services.NfcSendService
import moe.reimu.catshare.services.P2pSenderService
import moe.reimu.catshare.ui.DefaultCard
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.DeviceUtils
import moe.reimu.catshare.utils.DirectShareHelper
import moe.reimu.catshare.utils.MacAddressProvider
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkP2pPermissions
import moe.reimu.catshare.utils.createGroupSuspend
import moe.reimu.catshare.utils.removeGroupSuspend
import moe.reimu.catshare.utils.requestGroupInfo
import kotlin.math.roundToInt
import kotlin.random.Random

private val ShareDecelEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val ShareExitEasing = CubicBezierEasing(0.4f, 0f, 1f, 1f)

class ShareActivity : ComponentActivity() {
    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var nfcDispatch: NfcForegroundDispatch
    private var sharedFiles: List<FileInfo> = emptyList()
    private var nfcAutoTriggered = false
    private var hceTapListener: ((Int) -> Unit)? = null
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var prewarmedGroupActive = false
    private var prewarmedSsid: String? = null
    private var prewarmedPsk: String? = null
    private var prewarmedFreq: Int = 0
    private var prewarmedMac: String? = null
    private var handoffToNfcService = false
    private val prewarmScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var prewarmJob: kotlinx.coroutines.Job? = null
    private val nfcTapTrigger = mutableStateOf(0)
    private val nfcReadyState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nfcDispatch = NfcForegroundDispatch(this)

        bluetoothManager = getSystemService(BluetoothManager::class.java)
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            NotificationUtils.showBluetoothToast(this)
            finish()
            return
        }

        val wifiManager = getSystemService(WifiManager::class.java)
        if (!wifiManager.isWifiEnabled) {
            NotificationUtils.showWifiToast(this)
            finish()
            return
        }

        val fileInfos = try {
            if (intent.action == Intent.ACTION_SEND) {
                @Suppress("DEPRECATION") val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) {
                    listOf(uri).mapNotNull { extractFileInfo(it) }
                } else {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!text.isNullOrEmpty()) {
                        listOf(FileInfo(Uri.EMPTY, "", "text/plain", 0, text))
                    } else {
                        emptyList()
                    }
                }
            } else {
                @Suppress("DEPRECATION") val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                uris?.mapNotNull { extractFileInfo(it) } ?: emptyList()
            }
        } catch (e: Throwable) {
            Log.e("ShareActivity", "Failed to extract file info", e)
            Toast.makeText(this, R.string.no_file_shared, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (fileInfos.isEmpty()) {
            Toast.makeText(this, R.string.no_file_shared, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        sharedFiles = fileInfos
        Log.i(TAG, "Shared ${fileInfos.size} files")

        // Support one-tap sending from system Direct Share shortcut
        val shortcutSenderId = DirectShareHelper.extractSenderId(
            intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
        )
        var pendingShortcutSenderId: String? = null
        if (shortcutSenderId != null) {
            val targetDevice = BleDiscoveryManager.findById(shortcutSenderId)
            if (targetDevice != null) {
                Log.i(TAG, "DirectShare shortcut matched ${targetDevice.name} ($shortcutSenderId)")
                val task = TaskInfo(
                    id = Random.nextInt(),
                    device = targetDevice,
                    files = fileInfos
                )
                if (P2pSenderService.startTaskChecked(this, task)) {
                    finish()
                    return
                }
            } else {
                Log.i(TAG, "DirectShare target $shortcutSenderId not cached (cold start/update), auto-matching on scan")
                pendingShortcutSenderId = shortcutSenderId
            }
        }

        val settings = AppSettings(this)
        if (settings.isShizukuMode) {
            ShizukuUtils.bindService()
        }

        val nfcActive = nfcDispatch.isSupported && settings.nfcEnabled
        if (nfcActive) {
            startP2pPrewarm(settings, fileInfos)
        }

        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                val tapEvent by nfcTapTrigger
                val nfcReady by nfcReadyState
                ShareActivityContent(
                    files = fileInfos,
                    pendingShortcutSenderId = pendingShortcutSenderId,
                    nfcSupported = nfcActive,
                    nfcReady = nfcReady,
                    nfcTapEvent = tapEvent,
                    onStartNfcManual = {
                        handoffToNfcService = true
                        nfcAutoTriggered = true
                        clearHceListener()
                        NfcSendService.start(
                            context = this,
                            files = fileInfos,
                            alreadyTapped = false,
                            reusePrewarmed = prewarmedGroupActive,
                            prewarmSsid = prewarmedSsid,
                            prewarmPsk = prewarmedPsk,
                            prewarmFreq = prewarmedFreq,
                            prewarmMac = prewarmedMac
                        )
                    },
                    onNfcTapAnimationComplete = {
                        handoffToNfcService = true
                        clearHceListener()
                        NfcSendService.start(
                            context = this,
                            files = fileInfos,
                            alreadyTapped = true,
                            reusePrewarmed = prewarmedGroupActive,
                            prewarmSsid = prewarmedSsid,
                            prewarmPsk = prewarmedPsk,
                            prewarmFreq = prewarmedFreq,
                            prewarmMac = prewarmedMac
                        )
                        finish()
                    },
                    onSendStarted = { finish() },
                    onDismiss = {
                        cleanupPrewarmedGroup()
                        finish()
                    }
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startP2pPrewarm(settings: AppSettings, files: List<FileInfo>) {
        if (!checkP2pPermissions()) return
        prewarmJob?.cancel()
        prewarmJob = prewarmScope.launch {
            runCatching {
                val mgr = getSystemService(WifiP2pManager::class.java) ?: return@runCatching
                val ch = mgr.initialize(this@ShareActivity, mainLooper, null) ?: return@runCatching
                p2pManager = mgr
                p2pChannel = ch

                OppoNdefHceService.resolveBtMacBlocking(this@ShareActivity)
                OppoNdefHceService.deviceName = settings.deviceName
                OppoNdefHceService.topActivityPackageName = BuildConfig.APPLICATION_ID
                OppoNdefHceService.fileCount = files.size.coerceAtLeast(1)
                OppoNdefHceService.httpServerPort = 8959

                val existing = mgr.requestGroupInfo(ch)
                if (existing != null) {
                    mgr.removeGroupSuspend(ch)
                }
                val ssid = "DIRECT-${DeviceUtils.getRandomChars(8)}"
                val psk = DeviceUtils.getRandomChars(8)
                val config = WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .setNetworkName(ssid)
                    .setPassphrase(psk)
                    .enablePersistentMode(false)
                    .build()
                mgr.createGroupSuspend(ch, config)
                val group = mgr.requestGroupInfo(ch)
                val freq = group?.frequency?.takeIf { it > 0 } ?: 5220
                val macRes = MacAddressProvider.getP2pDeviceAddress(this@ShareActivity, mgr, ch)
                val p2pMac = macRes.address ?: ""
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                    runCatching { mgr.removeGroup(ch, null) }
                    return@runCatching
                }
                prewarmedSsid = ssid
                prewarmedPsk = psk
                prewarmedFreq = freq
                prewarmedMac = p2pMac
                OppoNdefHceService.networkName = ssid
                OppoNdefHceService.networkPwd = psk
                OppoNdefHceService.networkFreq = freq
                OppoNdefHceService.p2pMac = p2pMac
                OppoNdefHceService.invalidate()
                prewarmedGroupActive = true
                nfcReadyState.value = true
                Log.i(TAG, "ShareActivity prewarmed P2P group ssid=$ssid freq=$freq")
            }.onFailure {
                Log.w(TAG, "ShareActivity P2P prewarm skipped: ${it.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun cleanupPrewarmedGroup() {
        if (handoffToNfcService) return
        prewarmJob?.cancel()
        prewarmJob = null
        val hadGroup = prewarmedGroupActive
        prewarmedGroupActive = false
        nfcReadyState.value = false
        prewarmedSsid = null
        prewarmedPsk = null
        prewarmedFreq = 0
        prewarmedMac = null
        OppoNdefHceService.networkName = ""
        OppoNdefHceService.networkPwd = ""
        OppoNdefHceService.networkFreq = 0
        OppoNdefHceService.p2pMac = ""
        OppoNdefHceService.invalidate()
        if (hadGroup) {
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr != null && ch != null) {
                runCatching { mgr.removeGroup(ch, null) }
            }
        }
    }

    private fun clearHceListener() {
        hceTapListener?.let { listener ->
            if (OppoNdefHceService.onNdefReadCompleteListener === listener) {
                OppoNdefHceService.onNdefReadCompleteListener = null
            }
        }
        hceTapListener = null
    }

    override fun onResume() {
        super.onResume()
        if (::nfcDispatch.isInitialized && nfcDispatch.isSupported && AppSettings(this).nfcEnabled) {
            val settings = AppSettings(this)
            OppoNdefHceService.prepareIdentityAsync(this)
            nfcDispatch.enable(preferHce = true)
            if (!prewarmedGroupActive && !handoffToNfcService && sharedFiles.isNotEmpty()) {
                startP2pPrewarm(settings, sharedFiles)
            }
            val baseCount = OppoNdefHceService.ndefReadCount
            val listener: (Int) -> Unit = { count ->
                if (!nfcAutoTriggered && count > baseCount && sharedFiles.isNotEmpty()) {
                    nfcAutoTriggered = true
                    Log.i(TAG, "ShareActivity detected direct NFC tap (count=$count), animating card up")
                    runOnUiThread {
                        nfcTapTrigger.value++
                    }
                }
            }
            hceTapListener = listener
            OppoNdefHceService.onNdefReadCompleteListener = listener
        }
    }

    override fun onPause() {
        super.onPause()
        clearHceListener()
        if (::nfcDispatch.isInitialized) {
            nfcDispatch.disable()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !handoffToNfcService) {
            cleanupPrewarmedGroup()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupPrewarmedGroup()
        prewarmScope.cancel()
    }

    private fun extractFileInfo(uri: Uri): FileInfo? {
        val cr = contentResolver
        val proj = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE
        )
        return cr.query(uri, proj, null, null)?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIndex = it.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIndex = it.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val displayName = (if (nameIndex >= 0 && !it.isNull(nameIndex)) {
                    it.getString(nameIndex)
                } else {
                    null
                })?.takeIf { name -> name.isNotBlank() }
                    ?: uri.lastPathSegment?.substringAfterLast('/')
                    ?: getString(R.string.unknown)
                val mimeType = (if (mimeIndex >= 0 && !it.isNull(mimeIndex)) {
                    it.getString(mimeIndex)
                } else {
                    null
                })?.takeIf { mime -> mime.isNotBlank() }
                    ?: cr.getType(uri)
                    ?: "application/octet-stream"
                val size = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) {
                    it.getLong(sizeIndex)
                } else {
                    0L
                }
                FileInfo(
                    uri,
                    displayName,
                    mimeType,
                    size,
                    null
                )
            } else {
                null
            }
        }
    }
}

@Composable
fun ShareActivityContent(
    files: List<FileInfo>,
    pendingShortcutSenderId: String? = null,
    nfcSupported: Boolean = false,
    nfcReady: Boolean = false,
    nfcTapEvent: Int = 0,
    onStartNfcManual: () -> Unit = {},
    onNfcTapAnimationComplete: () -> Unit = {},
    onSendStarted: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val discoveredDevices = deviceScanner()
    val listState = rememberLazyListState()
    var shortcutDispatched by remember { mutableStateOf(false) }
    var waitingForShortcut by remember(pendingShortcutSenderId) {
        mutableStateOf(pendingShortcutSenderId != null)
    }

    var visible by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    val cardOffsetY = remember { Animatable(0f) }
    var cardBottomPx by remember { mutableFloatStateOf(0f) }
    var sheetRestTopPx by remember { mutableFloatStateOf(0f) }
    val listExtraOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 120.dp.toPx() }
    val exitUpPx = with(density) { 820.dp.toPx() }

    // Dynamic bottom sheet sizing:
    // - 0 or 1 device: fits exact content height (no needless expand)
    // - 2+ devices: collapsed shows 1.5 devices (peeking half of 2nd item as swipe-up cue);
    //   expanded fits actual item count (capped at 65% screen height).
    val configuration = LocalConfiguration.current
    val sheetHeaderDp = 66.dp // handle + title + paddings
    val itemHeightDp = 76.dp
    val itemSpacingDp = 8.dp
    val bottomPadDp = 16.dp
    val maxExpandedHeightDp = (configuration.screenHeightDp * 0.65f).dp
    val deviceCount = discoveredDevices.size
    val collapsedListHeightDp = when {
        deviceCount == 0 -> 152.dp
        deviceCount == 1 -> sheetHeaderDp + itemHeightDp + bottomPadDp
        else -> sheetHeaderDp + itemHeightDp * 1.5f + itemSpacingDp + bottomPadDp
    }.coerceAtMost(maxExpandedHeightDp)
    val availableAboveSheetDp = (configuration.screenHeightDp - collapsedListHeightDp.value - 56f).coerceAtLeast(140f)
    val maxCardWidthByHeightDp = availableAboveSheetDp * 0.92f
    val effectiveCardWidthDp = minOf(
        (configuration.screenWidthDp - 32).coerceAtLeast(160).toFloat(),
        420f,
        maxCardWidthByHeightDp
    ).dp
    val isWideScreen = configuration.screenWidthDp > 540
    val effectiveSheetWidthDp = if (isWideScreen) {
        effectiveCardWidthDp
    } else {
        configuration.screenWidthDp.dp
    }
    val fullExpandedHeightDp = when {
        deviceCount <= 1 -> collapsedListHeightDp
        else -> (sheetHeaderDp + itemHeightDp * deviceCount + itemSpacingDp * (deviceCount - 1) + bottomPadDp)
            .coerceAtMost(maxExpandedHeightDp)
    }
    val collapsedListHeightPx = with(density) { collapsedListHeightDp.toPx() }
    val expandedExtraPx = with(density) { (fullExpandedHeightDp - collapsedListHeightDp).toPx() }.coerceAtLeast(0f)
    val sheetExpandOffset = remember { Animatable(0f) }
    LaunchedEffect(expandedExtraPx) {
        if (sheetExpandOffset.value > expandedExtraPx) {
            sheetExpandOffset.snapTo(expandedExtraPx)
        }
    }
    val sheetListHeightDp = with(density) { (collapsedListHeightPx + sheetExpandOffset.value).toDp() }

    val sheetNestedScroll = remember(expandedExtraPx, exiting) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (exiting || expandedExtraPx <= 0f) return Offset.Zero
                val delta = available.y
                // Dragging UP: expand sheet first before scrolling LazyColumn
                if (delta < 0f && sheetExpandOffset.value < expandedExtraPx) {
                    val consume = (-delta).coerceAtMost(expandedExtraPx - sheetExpandOffset.value)
                    scope.launch { sheetExpandOffset.snapTo(sheetExpandOffset.value + consume) }
                    return Offset(0f, -consume)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (exiting || expandedExtraPx <= 0f) return Offset.Zero
                val delta = available.y
                // Dragging DOWN past top of LazyColumn: collapse sheet 1:1
                if (delta > 0f && sheetExpandOffset.value > 0f) {
                    val consume = delta.coerceAtMost(sheetExpandOffset.value)
                    scope.launch { sheetExpandOffset.snapTo(sheetExpandOffset.value - consume) }
                    return Offset(0f, consume)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (exiting || expandedExtraPx <= 0f) return Velocity.Zero
                val vy = available.y
                val target = if (vy < -600f || (vy <= 600f && sheetExpandOffset.value > expandedExtraPx * 0.35f)) {
                    expandedExtraPx
                } else {
                    0f
                }
                sheetExpandOffset.animateTo(
                    targetValue = target,
                    animationSpec = spring(dampingRatio = 0.84f, stiffness = Spring.StiffnessMediumLow)
                )
                return Velocity.Zero
            }
        }
    }

    val minGapPx = with(density) { 12.dp.toPx() }
    val gapBetweenCardAndListPx = remember(cardBottomPx, sheetRestTopPx, sheetExpandOffset.value, minGapPx) {
        val currentSheetTop = sheetRestTopPx - sheetExpandOffset.value
        if (cardBottomPx > 0f && currentSheetTop > 0f) {
            (currentSheetTop - cardBottomPx - minGapPx).coerceAtLeast(0f)
        } else {
            minGapPx
        }
    }

    // Coupled offset: once the card is dragged down far enough to touch the device list (minus 12.dp gap),
    // both slide down together as one unit.
    val coupledListOffsetY = ((cardOffsetY.value - gapBetweenCardAndListPx).coerceAtLeast(0f)) +
        listExtraOffsetY.value

    LaunchedEffect(Unit) {
        visible = true
    }

    val backdropAlpha by animateFloatAsState(
        targetValue = if (visible) 0.58f else 0f,
        animationSpec = tween(durationMillis = 320, easing = ShareDecelEasing),
        label = "shareBackdrop"
    )

    fun animateSendOut(after: () -> Unit) {
        if (exiting) return
        exiting = true
        scope.launch {
            launch {
                cardOffsetY.animateTo(-exitUpPx, tween(380, easing = ShareExitEasing))
            }
            launch {
                listExtraOffsetY.animateTo(with(density) { 560.dp.toPx() }, tween(340, easing = ShareExitEasing))
            }
            visible = false
            kotlinx.coroutines.delay(360L)
            after()
        }
    }

    fun animateCancelOut() {
        if (exiting) return
        exiting = true
        scope.launch {
            val downTarget = with(density) { 720.dp.toPx() }
            launch {
                cardOffsetY.animateTo(downTarget, tween(320, easing = ShareExitEasing))
            }
            visible = false
            kotlinx.coroutines.delay(300L)
            onDismiss()
        }
    }

    LaunchedEffect(nfcTapEvent) {
        if (nfcTapEvent > 0) {
            animateSendOut { onNfcTapAnimationComplete() }
        }
    }

    LaunchedEffect(pendingShortcutSenderId) {
        if (pendingShortcutSenderId != null) {
            kotlinx.coroutines.delay(4_000L)
            waitingForShortcut = false
        }
    }

    LaunchedEffect(pendingShortcutSenderId, discoveredDevices, shortcutDispatched) {
        if (pendingShortcutSenderId == null || shortcutDispatched) return@LaunchedEffect
        val target = discoveredDevices.firstOrNull { it.id == pendingShortcutSenderId } ?: return@LaunchedEffect
        shortcutDispatched = true
        val task = TaskInfo(id = Random.nextInt(), device = target, files = files)
        if (P2pSenderService.startTaskChecked(context, task)) {
            animateSendOut { onSendStarted() }
        } else {
            waitingForShortcut = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = backdropAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { animateCancelOut() }
            .statusBarsPadding()
    ) {
        // Centered square/portrait MD3 preview card (exact width matching bottom sheet, drag down to cancel)
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(
                initialOffsetY = { it / 2 },
                animationSpec = tween(durationMillis = 440, easing = ShareDecelEasing)
            ) + fadeIn(tween(260, easing = ShareDecelEasing)),
            exit = fadeOut(tween(220, easing = ShareExitEasing)),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 16.dp)
                .padding(bottom = collapsedListHeightDp + 16.dp)
                .widthIn(max = effectiveCardWidthDp)
                .offset { IntOffset(0, cardOffsetY.value.roundToInt()) }
                .onGloballyPositioned { coords ->
                    if (cardOffsetY.value == 0f) {
                        cardBottomPx = coords.positionInRoot().y + coords.size.height
                    }
                }
                .draggable(
                    orientation = Orientation.Vertical,
                    state = rememberDraggableState { delta ->
                        if (exiting) return@rememberDraggableState
                        val next = (cardOffsetY.value + delta).coerceAtLeast(-with(density) { 48.dp.toPx() })
                        scope.launch { cardOffsetY.snapTo(next) }
                    },
                    onDragStopped = { velocity ->
                        if (exiting) return@draggable
                        if (cardOffsetY.value > dismissThresholdPx + gapBetweenCardAndListPx / 2f || velocity > 1000f) {
                            animateCancelOut()
                        } else {
                            scope.launch {
                                cardOffsetY.animateTo(
                                    0f,
                                    spring(dampingRatio = 0.80f, stiffness = Spring.StiffnessMediumLow)
                                )
                            }
                        }
                    }
                )
        ) {
            SharePreviewCard(files = files, nfcSupported = nfcSupported, nfcReady = nfcReady)
        }

        // Flush bottom-anchored device list sheet:
        // - Slides in from off-screen bottom.
        // - Collapsed by default to show 1 device (no NFC button row; tap hint stays under preview card).
        // - 1:1 finger-tracked swipe UP expands full list (covering preview card is fine); swipe DOWN collapses.
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = tween(durationMillis = 440, easing = ShareDecelEasing)
            ) + fadeIn(tween(240, easing = ShareDecelEasing)),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(durationMillis = 280, easing = ShareExitEasing)
            ) + fadeOut(tween(200)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .offset { IntOffset(0, coupledListOffsetY.roundToInt()) }
                .onGloballyPositioned { coords ->
                    if (coupledListOffsetY == 0f && sheetExpandOffset.value == 0f) {
                        sheetRestTopPx = coords.positionInRoot().y
                    }
                }
                .nestedScroll(sheetNestedScroll)
                .draggable(
                    orientation = Orientation.Vertical,
                    enabled = expandedExtraPx > 0f,
                    state = rememberDraggableState { delta ->
                        if (exiting) return@rememberDraggableState
                        val next = (sheetExpandOffset.value - delta).coerceIn(0f, expandedExtraPx)
                        scope.launch { sheetExpandOffset.snapTo(next) }
                    },
                    onDragStopped = { velocity ->
                        if (exiting) return@draggable
                        val target = if (velocity < -600f || (velocity <= 600f && sheetExpandOffset.value > expandedExtraPx * 0.35f)) {
                            expandedExtraPx
                        } else {
                            0f
                        }
                        scope.launch {
                            sheetExpandOffset.animateTo(
                                targetValue = target,
                                animationSpec = spring(dampingRatio = 0.84f, stiffness = Spring.StiffnessMediumLow)
                            )
                        }
                    }
                )
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 6.dp,
                shadowElevation = 14.dp,
                modifier = Modifier
                    .widthIn(max = effectiveSheetWidthDp)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(sheetListHeightDp)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    // Handle pill
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f))
                        )
                    }

                    if (waitingForShortcut) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.direct_share_connecting),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.choose_recipient),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            if (discoveredDevices.isEmpty()) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp
                                )
                            }
                        }

                        if (discoveredDevices.isEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.scanning_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(bottom = 8.dp),
                            ) {
                                items(discoveredDevices, key = { it.id }) { device ->
                                    val brandBitmap = remember(context, device.brand) {
                                        DirectShareHelper.createBrandIcon(context, device.brand).asImageBitmap()
                                    }
                                    DefaultCard(onClick = {
                                        val task = TaskInfo(
                                            id = Random.nextInt(),
                                            device = device,
                                            files = files
                                        )
                                        if (P2pSenderService.startTaskChecked(context, task)) {
                                            animateSendOut { onSendStarted() }
                                        }
                                    }) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(14.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Image(
                                                bitmap = brandBitmap,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(CircleShape)
                                            )
                                            Spacer(modifier = Modifier.width(14.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = device.name,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = device.brand ?: stringResource(R.string.unknown),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (BuildConfig.DEBUG) {
                                                    Text(
                                                        text = "${device.id} · ${device.device.address}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SharePreviewCard(
    files: List<FileInfo>,
    nfcSupported: Boolean,
    nfcReady: Boolean
) {
    val context = LocalContext.current
    val first = files.first()
    val isText = files.size == 1 && !first.textContent.isNullOrEmpty()
    val isImage = !isText && first.mimeType.startsWith("image/")
    val isVideo = !isText && first.mimeType.startsWith("video/")
    val totalSize = remember(files) { files.sumOf { it.size } }

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp,
        shadowElevation = 14.dp,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.92f)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {}
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f))
            )
            Spacer(modifier = Modifier.height(14.dp))

            if (isText) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    Text(
                        text = first.textContent.orEmpty(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(16.dp)
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.shared_text_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center
                ) {
                    val isApk = moe.reimu.catshare.utils.MediaPreviewUtils.isApkFile(first.name, first.mimeType)
                    if (isImage) {
                        val bmp by produceState<Bitmap?>(initialValue = null, first.uri) {
                            value = moe.reimu.catshare.utils.MediaPreviewUtils.loadSampledBitmap(context, first.uri, maxDim = 960)
                        }
                        if (bmp != null) {
                            Image(
                                bitmap = bmp!!.asImageBitmap(),
                                contentDescription = first.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    } else if (isApk) {
                        val apkIcon by produceState<Bitmap?>(initialValue = null, first.uri) {
                            value = moe.reimu.catshare.utils.MediaPreviewUtils.loadApkIconBitmap(context, first.uri, sizePx = 256)
                        }
                        if (apkIcon != null) {
                            Image(
                                bitmap = apkIcon!!.asImageBitmap(),
                                contentDescription = first.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .size(128.dp)
                                    .clip(RoundedCornerShape(28.dp))
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(92.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = when {
                                    isVideo -> Icons.Rounded.PlayCircleOutline
                                    first.mimeType.startsWith("text/") -> Icons.Rounded.Description
                                    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(46.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = if (files.size == 1) first.name else context.resources.getQuantityString(
                        R.plurals.noti_send_complete, files.size, files.size
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = Formatter.formatShortFileSize(context, totalSize) +
                        if (nfcSupported && nfcReady) " · ${stringResource(R.string.nfc_ready_to_tap)}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun deviceScanner(): List<DiscoveredDevice> {
    val context = LocalContext.current
    val discoveredDevices by BleDiscoveryManager.devices.collectAsState()

    LifecycleResumeEffect(context) {
        BleDiscoveryManager.setForegroundScanning(context, true)

        onPauseOrDispose {
            BleDiscoveryManager.setForegroundScanning(context, false)
        }
    }

    return discoveredDevices
}
