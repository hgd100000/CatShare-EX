package moe.reimu.catshare

import android.Manifest
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.nfc.NfcForegroundDispatch
import moe.reimu.catshare.nfc.transport.OppoNdefHceService
import moe.reimu.catshare.services.GattServerService
import moe.reimu.catshare.services.NfcReceiveService
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.ActiveTransfer
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.DirectShareHelper
import moe.reimu.catshare.utils.MediaPreviewUtils
import moe.reimu.catshare.utils.PendingConfirmRequest
import moe.reimu.catshare.utils.ReceivedItemCard
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferDirection
import moe.reimu.catshare.utils.TransferUiState
import moe.reimu.catshare.utils.checkBluetoothPermissions
import java.util.ArrayList

class MainActivity : ComponentActivity() {
    private var pendingDirectSendSenderId by mutableStateOf<String?>(null)
    private lateinit var nfcDispatch: NfcForegroundDispatch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        nfcDispatch = NfcForegroundDispatch(this)
        checkAndRequestPermissions()
        handleDirectSendIntent(intent)
        handleNfcIntent(intent)

        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                MainActivityContent(
                    directSendSenderId = pendingDirectSendSenderId,
                    onDirectSendConsumed = { pendingDirectSendSenderId = null }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (nfcDispatch.isSupported && AppSettings(this).nfcEnabled) {
            OppoNdefHceService.prepareIdentityAsync(this)
            nfcDispatch.enable(preferHce = true)
        } else {
            nfcDispatch.disable()
        }
    }

    override fun onPause() {
        super.onPause()
        nfcDispatch.disable()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDirectSendIntent(intent)
        handleNfcIntent(intent)
    }

    private fun handleNfcIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
            action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            action == NfcAdapter.ACTION_TAG_DISCOVERED
        ) {
            Log.i(TAG, "NFC intent received: action=$action data=${intent.dataString}")
        }
        if (!nfcDispatch.isSupported || !AppSettings(this).nfcEnabled) return
        val invitation = nfcDispatch.invitationFrom(intent) ?: return
        Log.i(TAG, "Received NFC invitation from ${invitation.deviceName ?: invitation.deviceId}")
        NfcReceiveService.start(this, invitation.randomCode, invitation.deviceName)
    }

    private fun handleDirectSendIntent(intent: Intent?) {
        val fromExtra = intent?.getStringExtra(DirectShareHelper.EXTRA_DIRECT_SEND_SENDER_ID)
        val fromUri = intent?.data
            ?.takeIf { it.scheme == "catshare" && it.host == "send" }
            ?.lastPathSegment
        val senderId = fromExtra?.takeIf { it.isNotEmpty() } ?: fromUri?.takeIf { it.isNotEmpty() }
        if (senderId != null) {
            pendingDirectSendSenderId = senderId
            intent?.removeExtra(DirectShareHelper.EXTRA_DIRECT_SEND_SENDER_ID)
            if (fromUri != null) intent.data = null
        }
    }

    private fun checkAndRequestPermissions() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.NEARBY_WIFI_DEVICES
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToRequest.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }

        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT <= 32 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (Build.VERSION.SDK_INT >= 31) {
            for (perm in listOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )) {
                if (ContextCompat.checkSelfPermission(
                        this, perm
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    permissionsToRequest.add(perm)
                }
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            requestPermissions(permissionsToRequest.toTypedArray(), 0)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray, deviceId: Int
    ) {
        for ((name, status) in permissions.zip(grantResults.toList())) {
            if (status == PackageManager.PERMISSION_GRANTED) {
                continue
            }

            Toast.makeText(this, "$name not granted", Toast.LENGTH_LONG).show()
            finish()

            return
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainActivityContent(
    directSendSenderId: String? = null,
    onDirectSendConsumed: () -> Unit = {}
) {
    val intentOverride by ServiceState.discoverableEnabled.collectAsState()
    val activeTransfer by TransferUiState.activeTransfer.collectAsState()
    val receivedCards by TransferUiState.receivedCards.collectAsState()
    val pendingConfirm by TransferUiState.pendingConfirm.collectAsState()
    val listState = rememberLazyListState()

    val context = LocalContext.current
    val settings = remember(context) { AppSettings(context) }

    var discoverableChecked by remember { mutableStateOf(settings.discoverableEnabled) }
    var nfcEnabled by remember { mutableStateOf(settings.nfcEnabled) }
    val nfcSupported = remember(context) { NfcAdapter.getDefaultAdapter(context) != null }
    var resumeTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(intentOverride) {
        if (intentOverride != null) {
            discoverableChecked = intentOverride!!
        }
    }

    LifecycleResumeEffect(context) {
        resumeTick++
        val persisted = settings.discoverableEnabled
        discoverableChecked = persisted
        nfcEnabled = settings.nfcEnabled
        ServiceState.setDiscoverableIntent(persisted)
        context.sendBroadcast(ServiceState.getQueryIntent())
        if (persisted && !ServiceState.isReceiverRunning.value && context.checkBluetoothPermissions()) {
            GattServerService.start(context)
        }
        BleDiscoveryManager.reconcile(context)
        onPauseOrDispose { }
    }

    DisposableEffect(context) {
        context.sendBroadcast(ServiceState.getQueryIntent())
        onDispose { }
    }

    var activeTargetSenderId by rememberSaveable { mutableStateOf<String?>(null) }

    val pickFilesLauncher = rememberLauncherForActivityResult(ChooseFilesContract()) { pickedUris ->
        val targetId = activeTargetSenderId
        activeTargetSenderId = null
        if (pickedUris.isNotEmpty()) {
            val intent = Intent(context, ShareActivity::class.java)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(pickedUris))
            if (!targetId.isNullOrEmpty()) {
                intent.putExtra(
                    Intent.EXTRA_SHORTCUT_ID,
                    "${DirectShareHelper.SHORTCUT_ID_PREFIX}$targetId"
                )
            }
            context.startActivity(intent)
            if (!targetId.isNullOrEmpty()) {
                (context as? ComponentActivity)?.finish()
            }
        }
    }

    LaunchedEffect(directSendSenderId) {
        if (!directSendSenderId.isNullOrEmpty()) {
            activeTargetSenderId = directSendSenderId
            onDirectSendConsumed()
            pickFilesLauncher.launch()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.app_name)) },
                actions = {
                    IconButton(onClick = {
                        context.startActivity(Intent(context, SettingsActivity::class.java))
                    }) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.title_activity_settings)
                        )
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 2.dp,
                shadowElevation = 6.dp,
                color = MaterialTheme.colorScheme.surface
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = { pickFilesLauncher.launch() },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.send),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        ) {
            if (nfcSupported && nfcEnabled) {
                item(key = "nfc_ready_hint") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        tonalElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Nfc,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.nfc_foreground_ready_hint),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }

            item(key = "active_transfer") {
                AnimatedVisibility(
                    visible = activeTransfer != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    activeTransfer?.let { transfer ->
                        ActiveTransferCard(transfer = transfer)
                    }
                }
            }

            if (receivedCards.isNotEmpty()) {
                item(key = "received_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.home_received_section),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { TransferUiState.clearAllReceivedCards() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.clear_history),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }

                items(
                    items = receivedCards,
                    key = { it.id }
                ) { card ->
                    SwipeableReceivedCard(
                        card = card,
                        resumeTick = resumeTick,
                        onDismiss = { TransferUiState.removeReceivedCard(card.id) },
                        onOpenFiles = { openReceivedFiles(context, it) },
                        onDeleteFiles = {
                            deleteReceivedFiles(context, it)
                            TransferUiState.removeReceivedCard(card.id)
                        },
                        onCopyText = { text ->
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("CatShare EX", text))
                            Toast.makeText(context, R.string.msg_copied_to_clipboard, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.animateItem()
                    )
                }
            } else if (activeTransfer == null) {
                item(key = "empty_state") {
                    HomeEmptyState(
                        discoverable = discoverableChecked,
                        onToggleDiscoverable = {
                            val next = !discoverableChecked
                            discoverableChecked = next
                            if (next) {
                                GattServerService.start(context)
                            } else {
                                GattServerService.stop(context)
                            }
                        }
                    )
                }
            }
        }
    }

    // Foreground manual confirmation modal bottom sheet (MD3)
    val confirmReq = pendingConfirm
    if (confirmReq != null) {
        ConfirmReceiveBottomSheet(request = confirmReq)
    }
}

@Composable
private fun ActiveTransferCard(transfer: ActiveTransfer) {
    val context = LocalContext.current
    val isSending = transfer.direction == TransferDirection.SENDING
    val title = if (isSending) {
        stringResource(R.string.transfer_sending_to, transfer.peerName.ifBlank { stringResource(R.string.unknown) })
    } else {
        stringResource(R.string.transfer_receiving_from, transfer.peerName.ifBlank { stringResource(R.string.unknown) })
    }
    val hasProgress = !transfer.isIndeterminate && transfer.totalBytes > 0L
    val fraction = if (hasProgress) {
        (transfer.bytesDone.toFloat() / transfer.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val pctText = if (hasProgress) "${(fraction * 100f).toInt().coerceIn(0, 100)}%" else null
    val sizeText = if (hasProgress) {
        "${Formatter.formatShortFileSize(context, transfer.bytesDone)} / ${Formatter.formatShortFileSize(context, transfer.totalBytes)}"
    } else null

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isSending) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = listOfNotNull(transfer.statusText.takeIf { it.isNotBlank() }, sizeText, pctText)
                        .joinToString(" · ")
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                transfer.onCancel?.let { onCancel ->
                    TextButton(onClick = onCancel) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            if (hasProgress) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableReceivedCard(
    card: ReceivedItemCard,
    resumeTick: Int,
    onDismiss: () -> Unit,
    onOpenFiles: (List<ReceivedFile>) -> Unit,
    onDeleteFiles: (List<ReceivedFile>) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.StartToEnd || value == SwipeToDismissBoxValue.EndToStart) {
                onDismiss()
                true
            } else {
                false
            }
        }
    )

    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier,
        backgroundContent = {
            val isDismissing = dismissState.targetValue != SwipeToDismissBoxValue.Settled
            val bgColor by animateColorAsState(
                targetValue = if (isDismissing) {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                } else {
                    Color.Transparent
                },
                label = "swipeBg"
            )
            val align = when (dismissState.dismissDirection) {
                SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                else -> Alignment.CenterEnd
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(bgColor)
                    .padding(horizontal = 24.dp),
                contentAlignment = align
            ) {
                if (isDismissing) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.dismiss_card),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        content = {
            ReceivedItemCardContent(
                card = card,
                resumeTick = resumeTick,
                onOpenFiles = onOpenFiles,
                onDeleteFiles = onDeleteFiles,
                onCopyText = onCopyText
            )
        }
    )
}

@Composable
private fun ReceivedItemCardContent(
    card: ReceivedItemCard,
    resumeTick: Int,
    onOpenFiles: (List<ReceivedFile>) -> Unit,
    onDeleteFiles: (List<ReceivedFile>) -> Unit,
    onCopyText: (String) -> Unit
) {
    val context = LocalContext.current
    val isText = !card.textContent.isNullOrEmpty()
    val firstFile = card.files.firstOrNull()
    val isMissing by produceState(initialValue = false, card.id, card.files, resumeTick) {
        value = if (isText || card.files.isEmpty()) {
            false
        } else {
            card.files.none { MediaPreviewUtils.isUriAccessible(context, it.uri) }
        }
    }

    val cardContainerColor = if (isMissing) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentAlpha = if (isMissing) 0.55f else 1f

    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        colors = androidx.compose.material3.CardDefaults.elevatedCardColors(
            containerColor = cardContainerColor
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isText) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                } else if (firstFile != null) {
                    val isImage = firstFile.mimeType.startsWith("image/")
                    val isVideo = firstFile.mimeType.startsWith("video/")
                    val isApk = MediaPreviewUtils.isApkFile(firstFile.name, firstFile.mimeType)
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center
                    ) {
                        if (!isMissing && isImage) {
                            val bmp by produceState<Bitmap?>(initialValue = null, firstFile.uri) {
                                value = MediaPreviewUtils.loadSampledBitmap(context, firstFile.uri, maxDim = 256)
                            }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp!!.asImageBitmap(),
                                    contentDescription = firstFile.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else if (!isMissing && isApk) {
                            val apkIcon by produceState<Bitmap?>(initialValue = null, firstFile.uri) {
                                value = MediaPreviewUtils.loadApkIconBitmap(context, firstFile.uri, sizePx = 144)
                            }
                            if (apkIcon != null) {
                                Image(
                                    bitmap = apkIcon!!.asImageBitmap(),
                                    contentDescription = firstFile.name,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(6.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        } else {
                            Icon(
                                imageVector = when {
                                    isVideo -> Icons.Rounded.PlayCircleOutline
                                    firstFile.mimeType.startsWith("text/") -> Icons.Rounded.Description
                                    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            isText -> stringResource(R.string.shared_text_label)
                            card.files.size == 1 -> firstFile?.name ?: stringResource(R.string.recv_ok)
                            else -> context.resources.getQuantityString(
                                if (card.isPartial) R.plurals.noti_complete_partial else R.plurals.noti_complete,
                                card.files.size,
                                card.files.size
                            )
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isMissing) {
                            stringResource(R.string.file_not_found)
                        } else if (card.peerName.isNotBlank()) {
                            stringResource(R.string.nfc_received_from, card.peerName)
                        } else {
                            stringResource(R.string.recv_ok)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isMissing) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isText) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SelectionContainer {
                        Text(
                            text = card.textContent.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            if (!isMissing) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    if (isText) {
                        Button(
                            onClick = { onCopyText(card.textContent.orEmpty()) },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.copy))
                        }
                    } else {
                        TextButton(
                            onClick = { onDeleteFiles(card.files) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                        }
                        FilledTonalButton(
                            onClick = { onOpenFiles(card.files) },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.open))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeEmptyState(
    discoverable: Boolean,
    onToggleDiscoverable: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 72.dp, bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = CircleShape,
            color = if (discoverable) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier
                .size(88.dp)
                .clickable { onToggleDiscoverable() }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = ImageVector.vectorResource(R.drawable.ic_bluetooth_searching),
                    contentDescription = null,
                    tint = if (discoverable) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.home_empty_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(
                if (discoverable) R.string.home_empty_desc_on else R.string.home_empty_desc_off
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable { onToggleDiscoverable() }
                .padding(horizontal = 12.dp, vertical = 4.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfirmReceiveBottomSheet(request: PendingConfirmRequest) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val fmtSize = Formatter.formatShortFileSize(context, request.totalSize)
    val summary = when {
        request.textContent != null -> stringResource(R.string.noti_request_desc_text)
        request.fileCount == 1 && request.fileName.isNotBlank() -> "${request.fileName} · $fmtSize"
        else -> context.resources.getQuantityString(
            R.plurals.noti_request_desc, request.fileCount, request.fileCount, fmtSize
        )
    }

    ModalBottomSheet(
        onDismissRequest = { request.onReject() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.confirm_receive_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = request.senderName,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = "${request.remainingSeconds}s",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = summary,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (request.thumbnail != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Image(
                    bitmap = request.thumbnail.asImageBitmap(),
                    contentDescription = request.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(18.dp))
                )
            } else if (!request.textContent.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = request.textContent,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FilledTonalButton(
                    onClick = { request.onReject() },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Text(stringResource(R.string.reject))
                }
                Button(
                    onClick = { request.onAccept() },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Text(stringResource(R.string.accept))
                }
            }
        }
    }
}

private fun openReceivedFiles(context: Context, files: List<ReceivedFile>) {
    if (files.isEmpty()) return
    val intent = if (files.size == 1) {
        val rf = files.first()
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(rf.uri, rf.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    } else {
        Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    runCatching { context.startActivity(intent) }
        .onFailure { Toast.makeText(context, R.string.no_file_shared, Toast.LENGTH_SHORT).show() }
}

private fun deleteReceivedFiles(context: Context, files: List<ReceivedFile>) {
    var deleted = 0
    for (rf in files) {
        val rows = runCatching { context.contentResolver.delete(rf.uri, null, null) }.getOrDefault(0)
        if (rows > 0) deleted++
    }
    val msg = if (deleted > 0) R.string.file_deleted else R.string.file_delete_failed
    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}

class ChooseFilesContract : ActivityResultContract<Void?, List<Uri>>() {
    override fun createIntent(context: Context, input: Void?): Intent {
        val cf = Intent(Intent.ACTION_GET_CONTENT)
            .setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        return Intent.createChooser(cf, context.getString(R.string.choose_files))
    }

    override fun getSynchronousResult(
        context: Context,
        input: Void?
    ): SynchronousResult<List<Uri>>? =
        null

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (intent == null) {
            return emptyList()
        }

        val ret = mutableListOf<Uri>()

        val clipData = intent.clipData
        if (clipData != null) {
            for (i in 0..<clipData.itemCount) {
                clipData.getItemAt(i).uri?.let {
                    ret.add(it)
                }
            }
        } else {
            intent.data?.let {
                ret.add(it)
            }
        }

        return ret
    }
}
