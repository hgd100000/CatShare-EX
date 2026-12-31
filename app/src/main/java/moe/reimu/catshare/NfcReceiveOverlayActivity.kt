package moe.reimu.catshare

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.nfc.NfcForegroundDispatch
import moe.reimu.catshare.nfc.NfcReceiveStage
import moe.reimu.catshare.nfc.NfcReceiveUiState
import moe.reimu.catshare.services.NfcReceiveService
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.TAG
import kotlin.math.roundToInt

private val SlowDecelEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val ExitAccelEasing = CubicBezierEasing(0.4f, 0f, 1f, 1f)

/**
 * Full-screen dimmed Material 3 overlay activity shown when an NFC transfer completes:
 * - A complete pre-laid-out square/portrait MD3 preview card glides smoothly down from above
 *   the top screen edge into the center, paired with the action bar directly underneath
 *   (Delete / Close / Open for files, Close / Copy for text).
 * - Swipe down on the card stack (or tap the dimmed backdrop) to dismiss.
 * - Progress and errors are shown via the system notification / Live Update.
 */
class NfcReceiveOverlayActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isShowing = true
        enableEdgeToEdge()
        if (handleIncomingNfcIntent(intent)) return

        val initialStage = NfcReceiveUiState.stage.value
        if (initialStage !is NfcReceiveStage.Completed) {
            finish()
            return
        }

        setContent {
            CatShareTheme {
                val stage by NfcReceiveUiState.stage.collectAsState()
                val completed = stage as? NfcReceiveStage.Completed
                if (completed == null) {
                    LaunchedEffect(Unit) { finish() }
                    return@CatShareTheme
                }
                NfcReceiveCompletedOverlayScreen(
                    completed = completed,
                    onDismiss = {
                        NfcReceiveUiState.reset()
                        finish()
                    },
                    onOpenFiles = { files ->
                        openReceivedFiles(files)
                        NfcReceiveUiState.reset()
                        finish()
                    },
                    onDeleteFiles = { files ->
                        deleteReceivedFiles(files)
                        NfcReceiveUiState.reset()
                        finish()
                    },
                    onCopyText = { text ->
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("CatShare EX", text))
                        Toast.makeText(this, R.string.msg_copied_to_clipboard, Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingNfcIntent(intent)
    }

    private fun handleIncomingNfcIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action ?: return false
        if (action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
            action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            action == NfcAdapter.ACTION_TAG_DISCOVERED
        ) {
            if (AppSettings(this).nfcEnabled) {
                val dispatch = NfcForegroundDispatch(this)
                val invitation = dispatch.invitationFrom(intent)
                if (invitation != null) {
                    Log.i(TAG, "NfcReceiveOverlayActivity received NFC intent from ${invitation.deviceName ?: invitation.deviceId}")
                    NfcReceiveService.start(this, invitation.randomCode, invitation.deviceName)
                }
            }
            // Progress is shown via system notification / Live Update; overlay opens only on completion.
            finish()
            return true
        }
        return false
    }

    private fun openReceivedFiles(files: List<ReceivedFile>) {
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
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, R.string.no_file_shared, Toast.LENGTH_SHORT).show() }
    }

    private fun deleteReceivedFiles(files: List<ReceivedFile>) {
        var deleted = 0
        for (rf in files) {
            val rows = runCatching { contentResolver.delete(rf.uri, null, null) }.getOrDefault(0)
            if (rows > 0) deleted++
        }
        val msg = if (deleted > 0) R.string.file_deleted else R.string.file_delete_failed
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        isShowing = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var isShowing = false

        fun launch(context: Context) {
            if (isShowing) return
            val intent = Intent(context, NfcReceiveOverlayActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            context.startActivity(intent)
        }
    }
}

@Composable
private fun NfcReceiveCompletedOverlayScreen(
    completed: NfcReceiveStage.Completed,
    onDismiss: () -> Unit,
    onOpenFiles: (List<ReceivedFile>) -> Unit,
    onDeleteFiles: (List<ReceivedFile>) -> Unit,
    onCopyText: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 120.dp.toPx() }
    var visible by remember { mutableStateOf(false) }
    val dragOffsetY = remember { Animatable(0f) }
    val enterProgress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        visible = true
        enterProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 620, easing = SlowDecelEasing)
        )
    }

    val backdropAlpha by animateFloatAsState(
        targetValue = if (visible) 0.58f else 0f,
        animationSpec = tween(durationMillis = 320, easing = SlowDecelEasing),
        label = "backdrop"
    )

    fun dismissSmoothly() {
        scope.launch {
            visible = false
            dragOffsetY.animateTo(
                targetValue = with(density) { 560.dp.toPx() },
                animationSpec = tween(durationMillis = 280, easing = ExitAccelEasing)
            )
            onDismiss()
        }
    }

    val gapPx = with(density) { 12.dp.toPx() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = backdropAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                dismissSmoothly()
            }
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val screenW = constraints.maxWidth.toFloat()
        val screenH = constraints.maxHeight.toFloat()
        val horizontalPadPx = with(density) { 20.dp.toPx() }
        val cardWidthPx = (screenW - horizontalPadPx * 2f).coerceAtLeast(1f)
        // Exact pre-laid-out height of the square/portrait preview card (aspectRatio 0.92f)
        val cardHeightPx = cardWidthPx / 0.92f
        val barHeightApproxPx = with(density) { 68.dp.toPx() }
        val stackHeightPx = cardHeightPx + gapPx + barHeightApproxPx
        val cardRestTopPx = ((screenH - stackHeightPx) / 2f).coerceAtLeast(with(density) { 28.dp.toPx() })
        val stackStartTopPx = -stackHeightPx - with(density) { 80.dp.toPx() }
        val p = enterProgress.value

        val currentCardTopPx = stackStartTopPx + (cardRestTopPx - stackStartTopPx) * p
        val currentBarTopPx = currentCardTopPx + cardHeightPx + gapPx
        val dragPx = dragOffsetY.value

        val dragModifier = Modifier.draggable(
            orientation = Orientation.Vertical,
            state = rememberDraggableState { delta ->
                val next = (dragOffsetY.value + delta).coerceAtLeast(0f)
                scope.launch { dragOffsetY.snapTo(next) }
            },
            onDragStopped = { velocity ->
                if (dragOffsetY.value > dismissThresholdPx || velocity > 1000f) {
                    dismissSmoothly()
                } else {
                    scope.launch {
                        dragOffsetY.animateTo(
                            0f,
                            spring(dampingRatio = 0.80f, stiffness = Spring.StiffnessMediumLow)
                        )
                    }
                }
            }
        )

        // Complete pre-laid-out preview card gliding smoothly in from outside the top screen edge
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .offset { IntOffset(0, (currentCardTopPx + dragPx).roundToInt()) }
                .then(dragModifier)
        ) {
            CompletedPreviewCard(completed = completed)
        }

        // Action bar attached below the preview card (Delete / Close / Open, or Close / Copy for text)
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .offset { IntOffset(0, (currentBarTopPx + dragPx).roundToInt()) }
                .then(dragModifier)
        ) {
            ActionBarContent(
                completed = completed,
                onDelete = { onDeleteFiles(completed.files) },
                onClose = { dismissSmoothly() },
                onOpen = { onOpenFiles(completed.files) },
                onCopyText = onCopyText
            )
        }
    }
}

@Composable
private fun CompletedPreviewCard(completed: NfcReceiveStage.Completed) {
    val context = LocalContext.current
    val isText = !completed.textContent.isNullOrEmpty()
    val files = completed.files
    val firstFile = files.firstOrNull()

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp,
        shadowElevation = 14.dp,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.92f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(bottom = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (completed.peerName.isNotBlank()) {
                        stringResource(R.string.nfc_received_from, completed.peerName)
                    } else {
                        stringResource(R.string.recv_ok)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (isText) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    SelectionContainer {
                        Text(
                            text = completed.textContent.orEmpty(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp)
                        )
                    }
                }
            } else if (firstFile != null) {
                val isImage = firstFile.mimeType.startsWith("image/")
                val isVideo = firstFile.mimeType.startsWith("video/")
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center
                ) {
                    if (isImage) {
                        val previewBitmap by produceState<Bitmap?>(initialValue = null, firstFile.uri) {
                            value = loadSampledBitmap(context, firstFile.uri, maxDim = 960)
                        }
                        val bmp = previewBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = firstFile.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(96.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = when {
                                    isVideo -> Icons.Rounded.PlayCircleOutline
                                    firstFile.mimeType.startsWith("text/") -> Icons.Rounded.Description
                                    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(48.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = if (files.size == 1) {
                        firstFile.name
                    } else {
                        context.resources.getQuantityString(R.plurals.noti_send_complete, files.size, files.size)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (files.size > 1) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = files.take(3).joinToString(" · ") { it.name },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionBarContent(
    completed: NfcReceiveStage.Completed,
    onDelete: () -> Unit,
    onClose: () -> Unit,
    onOpen: () -> Unit,
    onCopyText: (String) -> Unit
) {
    val isText = !completed.textContent.isNullOrEmpty()
    if (isText) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = onClose,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.close))
            }
            Button(
                onClick = { onCopyText(completed.textContent.orEmpty()) },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.copy))
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = onDelete,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    stringResource(R.string.delete),
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    softWrap = false
                )
            }
            FilledTonalButton(
                onClick = onClose,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    stringResource(R.string.close),
                    maxLines = 1,
                    softWrap = false
                )
            }
            Button(
                onClick = onOpen,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    stringResource(R.string.open),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

internal suspend fun loadSampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@runCatching null
            var sample = 1
            while (w / sample > maxDim || h / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return@runCatching null
            val orientation = runCatching {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    android.media.ExifInterface(inp).getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: android.media.ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
            val degrees = when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) {
                raw
            } else {
                val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            }
        }.getOrNull()
    }
