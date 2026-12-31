package moe.reimu.catshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelUuid
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import moe.reimu.catshare.models.DiscoveredDevice
import moe.reimu.catshare.models.FileInfo
import moe.reimu.catshare.models.TaskInfo
import moe.reimu.catshare.nfc.NfcForegroundDispatch
import moe.reimu.catshare.services.NfcSendService
import moe.reimu.catshare.services.P2pSenderService
import moe.reimu.catshare.ui.DefaultCard
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.DeviceUtils
import moe.reimu.catshare.utils.DirectShareHelper
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.ShizukuUtils
import moe.reimu.catshare.utils.TAG
import java.nio.ByteBuffer
import kotlin.random.Random

class ShareActivity : ComponentActivity() {
    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var nfcDispatch: NfcForegroundDispatch
    private var sharedFiles: List<FileInfo> = emptyList()
    private var nfcAutoTriggered = false
    private var hceTapListener: ((Int) -> Unit)? = null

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
                        listOf(
                            FileInfo(
                                Uri.EMPTY, "", "", 0, text
                            )
                        )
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

        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                ShareActivityContent(
                    files = fileInfos,
                    pendingShortcutSenderId = pendingShortcutSenderId,
                    nfcSupported = nfcDispatch.isSupported && settings.nfcEnabled,
                    onStartNfcManual = {
                        nfcAutoTriggered = true
                        hceTapListener?.let { listener ->
                            if (moe.reimu.catshare.nfc.transport.OppoNdefHceService.onNdefReadCompleteListener === listener) {
                                moe.reimu.catshare.nfc.transport.OppoNdefHceService.onNdefReadCompleteListener = null
                            }
                        }
                        NfcSendService.start(this, fileInfos, alreadyTapped = false)
                        finish()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::nfcDispatch.isInitialized && nfcDispatch.isSupported && AppSettings(this).nfcEnabled) {
            moe.reimu.catshare.nfc.transport.OppoNdefHceService.prepareIdentityAsync(this)
            nfcDispatch.enable(preferHce = true)
            val baseCount = moe.reimu.catshare.nfc.transport.OppoNdefHceService.ndefReadCount
            val listener: (Int) -> Unit = { count ->
                if (!nfcAutoTriggered && count > baseCount && sharedFiles.isNotEmpty()) {
                    nfcAutoTriggered = true
                    Log.i(TAG, "ShareActivity detected direct NFC tap (count=$count), starting NfcSendService")
                    runOnUiThread {
                        NfcSendService.start(this, sharedFiles, alreadyTapped = true)
                        finish()
                    }
                }
            }
            hceTapListener = listener
            moe.reimu.catshare.nfc.transport.OppoNdefHceService.onNdefReadCompleteListener = listener
        }
    }

    override fun onPause() {
        super.onPause()
        hceTapListener?.let { listener ->
            if (moe.reimu.catshare.nfc.transport.OppoNdefHceService.onNdefReadCompleteListener === listener) {
                moe.reimu.catshare.nfc.transport.OppoNdefHceService.onNdefReadCompleteListener = null
            }
        }
        hceTapListener = null
        if (::nfcDispatch.isInitialized) {
            nfcDispatch.disable()
        }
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
                val mimeIndex = it.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                FileInfo(
                    uri,
                    it.getString(it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                    if (mimeIndex < 0) {
                        "application/octet-stream"
                    } else {
                        it.getString(mimeIndex)
                    },
                    it.getLong(it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
                    null
                )
            } else {
                null
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareActivityContent(
    files: List<FileInfo>,
    pendingShortcutSenderId: String? = null,
    nfcSupported: Boolean = false,
    onStartNfcManual: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val discoveredDevices = deviceScanner()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    var shortcutDispatched by remember { mutableStateOf(false) }
    var waitingForShortcut by remember(pendingShortcutSenderId) {
        mutableStateOf(pendingShortcutSenderId != null)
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
        val task = TaskInfo(
            id = Random.nextInt(),
            device = target,
            files = files
        )
        if (P2pSenderService.startTaskChecked(context, task)) {
            onDismiss()
        } else {
            waitingForShortcut = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
        ) {
            if (waitingForShortcut) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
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
                    .padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.choose_recipient),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                if (discoveredDevices.isEmpty()) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            if (nfcSupported) {
                DefaultCard(
                    onClick = onStartNfcManual,
                    modifier = Modifier.padding(bottom = 8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.nfc_tap_to_send),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = stringResource(R.string.nfc_tap_to_send_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (discoveredDevices.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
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
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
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
                                onDismiss()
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
            Spacer(modifier = Modifier.height(8.dp))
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