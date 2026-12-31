package moe.reimu.catshare

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import moe.reimu.catshare.nfc.NfcForegroundDispatch
import moe.reimu.catshare.services.GattServerService
import moe.reimu.catshare.services.NfcReceiveService
import moe.reimu.catshare.ui.DefaultCard
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.DirectShareHelper
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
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
                    onDirectSendConsumed = { pendingDirectSendSenderId = null },
                    onNfcToggleChanged = { enabled ->
                        if (enabled) nfcDispatch.enable(preferHce = true) else nfcDispatch.disable()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (nfcDispatch.isSupported && AppSettings(this).nfcEnabled) {
            moe.reimu.catshare.nfc.transport.OppoNdefHceService.prepareIdentityAsync(this)
            nfcDispatch.enable(preferHce = true)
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
    onDirectSendConsumed: () -> Unit = {},
    onNfcToggleChanged: (Boolean) -> Unit = {}
) {
    val intentOverride by ServiceState.discoverableEnabled.collectAsState()
    val listState = rememberLazyListState()

    val context = LocalContext.current
    val settings = remember(context) { AppSettings(context) }

    var discoverableChecked by remember { mutableStateOf(settings.discoverableEnabled) }
    LaunchedEffect(intentOverride) {
        if (intentOverride != null) {
            discoverableChecked = intentOverride!!
        }
    }

    LifecycleResumeEffect(context) {
        val persisted = settings.discoverableEnabled
        discoverableChecked = persisted
        ServiceState.setDiscoverableIntent(persisted)
        context.sendBroadcast(ServiceState.getQueryIntent())
        if (persisted && !ServiceState.isReceiverRunning.value && context.checkBluetoothPermissions()) {
            GattServerService.start(context)
        }
        BleDiscoveryManager.reconcile(context)
        onPauseOrDispose { }
    }

    var directShareEnabled by remember { mutableStateOf(settings.directShareEnabled) }
    var nfcEnabled by remember { mutableStateOf(settings.nfcEnabled) }
    val nfcSupported = remember(context) { NfcAdapter.getDefaultAdapter(context) != null }
    var autoAccept by remember { mutableStateOf(settings.autoAccept) }
    var brandPreset by remember { mutableStateOf(settings.broadcastBrandPreset) }
    var customBrandInput by remember {
        mutableStateOf(String.format("0x%02X", settings.customBroadcastBrandId))
    }
    var brandMenuExpanded by remember { mutableStateOf(false) }

    val customBrandError = brandPreset == AppSettings.BRAND_CUSTOM &&
        AppSettings.parseBrandId(customBrandInput) == null

    val detectedBrand = remember { AppSettings.detectDeviceBrand() }
    val detectedBrandLabel = remember(context, detectedBrand) {
        val name = detectedBrand.label ?: context.getString(R.string.brand_auto_unknown)
        context.getString(R.string.brand_auto, String.format("%s · 0x%02X", name, detectedBrand.id))
    }

    val brandOptions = remember(context, detectedBrandLabel) {
        listOf(
            AppSettings.BRAND_AUTO to detectedBrandLabel,
            AppSettings.BRAND_UNKNOWN to context.getString(R.string.brand_unknown),
            AppSettings.BRAND_ONEPLUS to "OnePlus (0x2A / 42)",
            AppSettings.BRAND_OPPO to "OPPO (0x0A / 10)",
            AppSettings.BRAND_REALME to "realme (0x0B / 11)",
            AppSettings.BRAND_VIVO to "vivo (0x14 / 20)",
            AppSettings.BRAND_XIAOMI to "Xiaomi (0x1E / 30)",
            AppSettings.BRAND_MEIZU to "Meizu (0x32 / 50)",
            AppSettings.BRAND_SAMSUNG to "Samsung (0x46 / 70)",
            AppSettings.BRAND_LENOVO to "Lenovo (0x64 / 100)",
            AppSettings.BRAND_CUSTOM to context.getString(R.string.broadcast_brand_custom),
        )
    }
    val selectedBrandLabel = brandOptions.firstOrNull { it.first == brandPreset }?.second
        ?: detectedBrandLabel

    fun notifyRefreshAdv() {
        if (ServiceState.isReceiverRunning.value) {
            context.sendBroadcast(ServiceState.getRefreshAdvIntent())
        }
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

    Scaffold(topBar = {
        TopAppBar(title = { Text(text = stringResource(R.string.app_name)) }, actions = {
            IconButton(onClick = {
                context.startActivity(Intent(context, SettingsActivity::class.java))
            }) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.title_activity_settings)
                )
            }
        })
    }) { innerPadding ->
        LazyColumn(
            modifier = Modifier.padding(innerPadding),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
        ) {
            if (nfcSupported && nfcEnabled) {
                item(key = "nfc_ready_hint") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        tonalElevation = 1.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 2.dp)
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
                            Spacer(modifier = Modifier.size(8.dp))
                            Text(
                                text = stringResource(R.string.nfc_foreground_ready_hint),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
            item {
                DefaultCard(onClick = {
                    pickFilesLauncher.launch()
                }) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MyIcon(Icons.Filled.Share)
                        Column {
                            Text(
                                text = stringResource(R.string.send),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.send_desc),
                            )
                        }
                    }
                }

            }
            item {
                DefaultCard {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MyIcon(ImageVector.vectorResource(R.drawable.ic_bluetooth_searching))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.discoverable),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.discoverable_desc),
                            )
                        }
                        Switch(checked = discoverableChecked, onCheckedChange = {
                            discoverableChecked = it
                            if (it) {
                                GattServerService.start(context)
                            } else {
                                GattServerService.stop(context)
                            }
                        }, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }

            item {
                DefaultCard {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = stringResource(R.string.direct_share_name),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.direct_share_desc),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = directShareEnabled, onCheckedChange = {
                            directShareEnabled = it
                            settings.directShareEnabled = it
                            if (ServiceState.isReceiverRunning.value) {
                                context.sendBroadcast(ServiceState.getRefreshDiscoveryIntent(context))
                            } else if (!it) {
                                BleDiscoveryManager.setBackgroundScanning(context, false, clearOnDisable = true)
                            }
                        })
                    }
                }
            }
            if (nfcSupported) {
                item {
                    DefaultCard {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = stringResource(R.string.nfc_share_name),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = stringResource(R.string.nfc_share_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Switch(checked = nfcEnabled, onCheckedChange = {
                                nfcEnabled = it
                                settings.nfcEnabled = it
                                onNfcToggleChanged(it)
                            })
                        }
                    }
                }
            }
            item {
                DefaultCard {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = stringResource(R.string.auto_accept_name),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        Switch(checked = autoAccept, onCheckedChange = {
                            autoAccept = it
                            settings.autoAccept = it
                        })
                    }
                }
            }
            item {
                DefaultCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = selectedBrandLabel,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.broadcast_brand_id)) },
                                trailingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.ArrowDropDown,
                                        contentDescription = null
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { brandMenuExpanded = true },
                                enabled = false,
                                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                    disabledBorderColor = MaterialTheme.colorScheme.outline,
                                    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            )
                            DropdownMenu(
                                expanded = brandMenuExpanded,
                                onDismissRequest = { brandMenuExpanded = false }
                            ) {
                                brandOptions.forEach { (key, label) ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            brandMenuExpanded = false
                                            brandPreset = key
                                            settings.broadcastBrandPreset = key
                                            if (key != AppSettings.BRAND_CUSTOM) {
                                                notifyRefreshAdv()
                                            }
                                        }
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(visible = brandPreset == AppSettings.BRAND_CUSTOM) {
                            OutlinedTextField(
                                value = customBrandInput,
                                onValueChange = { input ->
                                    customBrandInput = input
                                    AppSettings.parseBrandId(input)?.let { parsed ->
                                        settings.customBroadcastBrandId = parsed
                                        notifyRefreshAdv()
                                    }
                                },
                                label = { Text(stringResource(R.string.broadcast_brand_custom_label)) },
                                singleLine = true,
                                isError = customBrandError,
                                supportingText = {
                                    if (customBrandError) {
                                        Text(stringResource(R.string.broadcast_brand_custom_invalid))
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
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

@Composable
fun MyIcon(imageVector: ImageVector) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        modifier = Modifier
            .size(48.dp)
            .padding(end = 16.dp),
    )
}