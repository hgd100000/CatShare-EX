package moe.reimu.catshare

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import moe.reimu.catshare.services.GattServerService
import moe.reimu.catshare.ui.DefaultCard
import moe.reimu.catshare.ui.theme.CatShareTheme
import moe.reimu.catshare.utils.BleDiscoveryManager
import moe.reimu.catshare.utils.MacAddressProvider
import moe.reimu.catshare.utils.MacResult
import moe.reimu.catshare.utils.MacSource
import moe.reimu.catshare.utils.RootUtils
import moe.reimu.catshare.utils.ServiceState
import rikka.shizuku.Shizuku
import java.io.File

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CatShareTheme {
                SettingsActivityContent()
            }
        }
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp)
    )
}

@SuppressLint("BatteryLife")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsActivityContent() {
    val activity = LocalActivity.current
    val context = LocalContext.current
    val settings = remember(activity) { AppSettings(context) }
    val scope = rememberCoroutineScope()

    val intentOverride by ServiceState.discoverableEnabled.collectAsState()
    var discoverableChecked by remember { mutableStateOf(settings.discoverableEnabled) }
    LaunchedEffect(intentOverride) {
        if (intentOverride != null) {
            discoverableChecked = intentOverride!!
        }
    }

    var autoAcceptValue by remember { mutableStateOf(settings.autoAccept) }
    var nfcEnabledValue by remember { mutableStateOf(settings.nfcEnabled) }
    val nfcSupported = remember(context) { NfcAdapter.getDefaultAdapter(context) != null }
    var directShareEnabled by remember { mutableStateOf(settings.directShareEnabled) }

    var deviceNameValue by remember { mutableStateOf(settings.deviceName) }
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

    var manualMacValue by remember { mutableStateOf(settings.manualMacAddress) }
    val manualMacError = manualMacValue.isNotBlank() && AppSettings.normalizeMacAddress(manualMacValue) == null
    var macAccessModeValue by remember { mutableStateOf(settings.macAccessMode) }
    var macModeMenuExpanded by remember { mutableStateOf(false) }

    var shizukuAvailable by remember { mutableStateOf(false) }
    var shizukuGranted by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            shizukuGranted = grantResult == PackageManager.PERMISSION_GRANTED
        }
        val binderRecvListener = Shizuku.OnBinderReceivedListener {
            shizukuAvailable = true
            shizukuGranted = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }
        val binderDeadListener = Shizuku.OnBinderDeadListener {
            shizukuAvailable = false
        }
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderRecvListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        onDispose {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            Shizuku.removeBinderReceivedListener(binderRecvListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
        }
    }

    var rootStatusText by remember { mutableStateOf<String?>(null) }
    var autoDetectedMac by remember { mutableStateOf<MacResult?>(null) }

    LaunchedEffect(macAccessModeValue) {
        val detected = MacAddressProvider.getAutoMacAddress(context, "p2p0")
        autoDetectedMac = detected.takeIf { it.address != null && it.source != MacSource.NONE }
    }

    val macModeOptions = remember(context) {
        listOf(
            AppSettings.MAC_MODE_DEFAULT to context.getString(R.string.mac_mode_default),
            AppSettings.MAC_MODE_SHIZUKU to context.getString(R.string.mac_mode_shizuku),
            AppSettings.MAC_MODE_ROOT to context.getString(R.string.mac_mode_root),
        )
    }
    val selectedMacModeLabel = macModeOptions.firstOrNull { it.first == macAccessModeValue }?.second
        ?: context.getString(R.string.mac_mode_default)

    val powerManager = remember(context) { context.getSystemService(PowerManager::class.java) }
    var isIgnoringBatteryOpt by remember {
        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true)
    }
    LifecycleResumeEffect(powerManager, context) {
        isIgnoringBatteryOpt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        onPauseOrDispose { }
    }

    fun notifyRefreshAdv() {
        if (ServiceState.isReceiverRunning.value) {
            context.sendBroadcast(ServiceState.getRefreshAdvIntent(context))
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = { activity?.finish() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.close)
                    )
                }
            },
            title = { Text(text = stringResource(R.string.title_activity_settings)) },
            actions = {
                IconButton(onClick = {
                    val nameValue = deviceNameValue.trim()
                    val prevName = settings.deviceName
                    val prevManualMac = settings.manualMacAddress
                    val prevMacMode = settings.macAccessMode

                    if (nameValue.isEmpty()) {
                        Toast.makeText(
                            context,
                            R.string.device_name_empty_invalid,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@IconButton
                    }
                    settings.deviceName = nameValue

                    val normalizedManualMac = AppSettings.normalizeMacAddress(manualMacValue)
                    if (manualMacValue.isNotBlank() && normalizedManualMac == null) {
                        Toast.makeText(
                            context,
                            R.string.manual_mac_address_invalid,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@IconButton
                    }

                    val newManualMac = normalizedManualMac ?: ""
                    settings.manualMacAddress = newManualMac
                    settings.macAccessMode = macAccessModeValue
                    RootUtils.clearCache()

                    val needRefresh = settings.deviceName != prevName ||
                        newManualMac != prevManualMac ||
                        macAccessModeValue != prevMacMode
                    if (needRefresh) {
                        notifyRefreshAdv()
                    }

                    activity?.finish()
                }) {
                    Icon(
                        imageVector = Icons.Outlined.Check,
                        contentDescription = "Save"
                    )
                }
            }
        )
    }) { innerPadding ->
        val listState = rememberLazyListState()

        LazyColumn(
            modifier = Modifier.padding(innerPadding),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            // 1. Core Transfer Settings (Highest Weight)
            item { SettingsSectionHeader(stringResource(R.string.settings_section_transfer)) }

            item {
                DefaultCard {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.discoverable),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.discoverable_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(checked = discoverableChecked, onCheckedChange = {
                            discoverableChecked = it
                            if (it) {
                                GattServerService.start(context)
                            } else {
                                GattServerService.stop(context)
                            }
                        })
                    }
                }
            }

            item {
                DefaultCard {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.auto_accept_name),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.auto_accept_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(checked = autoAcceptValue, onCheckedChange = {
                            autoAcceptValue = it
                            settings.autoAccept = it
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.nfc_share_name),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = stringResource(R.string.nfc_share_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(checked = nfcEnabledValue, onCheckedChange = {
                                nfcEnabledValue = it
                                settings.nfcEnabled = it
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
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.direct_share_name),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.direct_share_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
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

            // 2. Device & Identity
            item { SettingsSectionHeader(stringResource(R.string.settings_section_identity)) }

            item {
                DefaultCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OutlinedTextField(
                            value = deviceNameValue,
                            onValueChange = { deviceNameValue = it },
                            label = { Text(stringResource(R.string.device_name)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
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
                                colors = OutlinedTextFieldDefaults.colors(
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

            // 3. Connection & Advanced
            item { SettingsSectionHeader(stringResource(R.string.settings_section_advanced)) }

            item {
                DefaultCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = selectedMacModeLabel,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.mac_access_mode)) },
                                trailingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.ArrowDropDown,
                                        contentDescription = null
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { macModeMenuExpanded = true },
                                enabled = false,
                                colors = OutlinedTextFieldDefaults.colors(
                                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                    disabledBorderColor = MaterialTheme.colorScheme.outline,
                                    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            )
                            DropdownMenu(
                                expanded = macModeMenuExpanded,
                                onDismissRequest = { macModeMenuExpanded = false }
                            ) {
                                macModeOptions.forEach { (key, label) ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            macModeMenuExpanded = false
                                            macAccessModeValue = key
                                            settings.macAccessMode = key
                                            RootUtils.clearCache()
                                            rootStatusText = null
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (macAccessModeValue == AppSettings.MAC_MODE_SHIZUKU) {
                item {
                    DefaultCard(onClick = {
                        if (shizukuAvailable && !shizukuGranted) {
                            runCatching { Shizuku.requestPermission(0) }
                        }
                    }) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(
                                    when {
                                        !shizukuAvailable -> R.string.shizuku_unavailable
                                        shizukuGranted -> R.string.shizuku_available
                                        else -> R.string.shizuku_not_granted
                                    }
                                ),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.shizuku_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (macAccessModeValue == AppSettings.MAC_MODE_ROOT) {
                item {
                    DefaultCard(onClick = {
                        rootStatusText = context.getString(R.string.root_checking)
                        scope.launch {
                            RootUtils.clearCache()
                            val ok = RootUtils.isRootAvailable(forceRefresh = true)
                            if (ok) {
                                val mgr = RootUtils.detectRootManagerLabel()
                                val macRes = MacAddressProvider.getMacAddress(context, "p2p0")
                                val macLine = if (macRes.address != null) {
                                    context.getString(R.string.root_mac_result, macRes.address, macRes.source.name)
                                } else {
                                    context.getString(R.string.root_mac_empty)
                                }
                                rootStatusText = "${context.getString(R.string.root_available)} ($mgr)\n$macLine"
                            } else {
                                rootStatusText = context.getString(R.string.root_unavailable)
                            }
                        }
                    }) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.root_check_action),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (rootStatusText != null) {
                                Text(
                                    text = rootStatusText!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            item {
                DefaultCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OutlinedTextField(
                            value = manualMacValue,
                            onValueChange = { manualMacValue = it },
                            label = { Text(stringResource(R.string.manual_mac_address)) },
                            singleLine = true,
                            isError = manualMacError,
                            supportingText = {
                                if (manualMacError) {
                                    Text(stringResource(R.string.manual_mac_address_invalid))
                                } else {
                                    Column {
                                        val detected = autoDetectedMac
                                        if (detected?.address != null) {
                                            Text(
                                                text = stringResource(
                                                    R.string.manual_mac_auto_detected_hint,
                                                    detected.source.name,
                                                    detected.address
                                                ),
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        Text(stringResource(R.string.manual_mac_address_desc))
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            item {
                DefaultCard(onClick = {
                    if (!isIgnoringBatteryOpt) {
                        runCatching {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = "package:${context.packageName}".toUri()
                            }
                            context.startActivity(intent)
                        }.onFailure {
                            Log.w("SettingsActivity", "Failed to open battery opt dialog", it)
                        }
                    }
                }) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.battery_opt_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(
                                if (isIgnoringBatteryOpt) R.string.battery_opt_granted
                                else R.string.battery_opt_desc
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 4. Diagnostics
            item { SettingsSectionHeader(stringResource(R.string.settings_section_diagnostics)) }

            item {
                DefaultCard(onClick = {
                    Thread {
                        try {
                            val app = MyApplication.getInstance()
                            val logDir = File(app.cacheDir, "logs")
                            logDir.mkdirs()
                            val logFile = File(logDir, "logcat.txt")

                            logFile.outputStream().use {
                                val proc = Runtime.getRuntime().exec("logcat -d")
                                try {
                                    proc.inputStream.copyTo(it)
                                } finally {
                                    proc.destroy()
                                }
                            }
                            val uri = FileProvider.getUriForFile(
                                app,
                                "${BuildConfig.APPLICATION_ID}.fileProvider",
                                logFile
                            )
                            val intent = Intent(Intent.ACTION_SEND)
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .setType("text/plain")
                                .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            app.startActivity(intent)
                        } catch (e: Exception) {
                            Log.e("LogcatCapture", "Failed to save logs", e)
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(
                                    context,
                                    R.string.log_capture_failed,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }.start()
                }) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.capture_logs),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.capture_logs_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
