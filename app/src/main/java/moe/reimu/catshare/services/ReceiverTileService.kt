package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.R
import moe.reimu.catshare.StartReceiverActivity
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkBluetoothPermissions
import moe.reimu.catshare.utils.registerInternalBroadcastReceiver
import java.lang.ref.WeakReference
import kotlin.random.Random

class ReceiverTileService : TileService() {
    companion object {
        private const val RADIO_HINT_DURATION_MS = 2_500L
    }

    private class MyReceiver(tileService: ReceiverTileService) : BroadcastReceiver() {
        private val serviceRef = WeakReference(tileService)

        override fun onReceive(context: Context, intent: Intent) {
            val svc = serviceRef.get() ?: return
            when (intent.action) {
                ServiceState.ACTION_UPDATE_RECEIVER_STATE -> {
                    val running = intent.getBooleanExtra("isRunning", false)
                    svc.setState(running && svc.isRadioReady())
                }

                BluetoothAdapter.ACTION_STATE_CHANGED,
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    svc.refreshTileState()
                }
            }
        }
    }

    private var receiver: MyReceiver? = null
    private var radioReceiver: MyReceiver? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val resetHintRunnable = Runnable {
        setState(false, subtitleOverride = null)
    }

    private fun isBtEnabled(): Boolean =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    private fun isWifiEnabled(): Boolean =
        getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun isRadioReady(): Boolean = isBtEnabled() && isWifiEnabled()

    override fun onClick() {
        mainHandler.removeCallbacks(resetHintRunnable)
        val tile = qsTile ?: return
        val currentlyActive = tile.state == Tile.STATE_ACTIVE

        if (currentlyActive) {
            GattServerService.stop(this)
            setState(false)
            return
        }

        val btOn = isBtEnabled()
        val wifiOn = isWifiEnabled()
        if (!btOn || !wifiOn) {
            val hintRes = when {
                !btOn && !wifiOn -> R.string.tile_bt_wifi_off
                !btOn -> R.string.tile_bt_off
                else -> R.string.tile_wifi_off
            }
            setState(false, subtitleOverride = getString(hintRes))
            mainHandler.postDelayed(resetHintRunnable, RADIO_HINT_DURATION_MS)
            return
        }

        if (checkBluetoothPermissions()) {
            val started = runCatching {
                GattServerService.start(this)
            }.onFailure {
                Log.w(TAG, "Direct GattServerService start from tile failed, falling back", it)
            }.isSuccess
            if (started) {
                setState(true)
                return
            }
        }

        // Fall back to trampoline activity when permissions are missing or the system
        // blocks starting the foreground service directly from the tile.
        launchFallbackActivity(stop = false)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun launchFallbackActivity(stop: Boolean) {
        val intent = StartReceiverActivity.getIntent(this, stop).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    Random.nextInt(),
                    intent,
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val discoverable = AppSettings(this).discoverableEnabled
        val active = isRadioReady() && (discoverable || ServiceState.isReceiverRunning.value)
        if (active) {
            mainHandler.removeCallbacks(resetHintRunnable)
        }
        setState(active)
    }

    private fun setState(enabled: Boolean, subtitleOverride: String? = null) {
        qsTile?.apply {
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = subtitleOverride
                    ?: getString(if (enabled) R.string.tile_state_on else R.string.tile_state_off)
            }
            icon = Icon.createWithResource(this@ReceiverTileService, R.drawable.ic_catshare_mono)
            updateTile()
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        Log.d(TAG, "onStartListening")
        refreshTileState()

        val r = MyReceiver(this)
        registerInternalBroadcastReceiver(
            r, IntentFilter().apply {
                addAction(ServiceState.ACTION_UPDATE_RECEIVER_STATE)
            }
        )
        receiver = r

        val rr = MyReceiver(this)
        registerReceiver(
            rr, IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            }
        )
        radioReceiver = rr

        sendBroadcast(ServiceState.getQueryIntent())

        val discoverable = AppSettings(this).discoverableEnabled
        if (discoverable && !ServiceState.isReceiverRunning.value && checkBluetoothPermissions() && isRadioReady()) {
            BootStartJobService.schedule(this, attempt = 0, delayMs = 0L)
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        Log.d(TAG, "onStopListening")
        mainHandler.removeCallbacks(resetHintRunnable)
        receiver?.let {
            runCatching { unregisterReceiver(it) }
        }
        receiver = null
        radioReceiver?.let {
            runCatching { unregisterReceiver(it) }
        }
        radioReceiver = null
    }
}
