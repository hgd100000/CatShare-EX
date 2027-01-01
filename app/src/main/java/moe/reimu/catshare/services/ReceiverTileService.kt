package moe.reimu.catshare.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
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
    private class MyReceiver(tileService: ReceiverTileService) : BroadcastReceiver() {
        private val serviceRef = WeakReference(tileService)

        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ServiceState.ACTION_UPDATE_RECEIVER_STATE) {
                serviceRef.get()?.setState(
                    intent.getBooleanExtra("isRunning", false)
                )
            }
        }
    }

    private var receiver: MyReceiver? = null

    override fun onClick() {
        val tile = qsTile ?: return
        val currentlyActive = tile.state == Tile.STATE_ACTIVE

        if (currentlyActive) {
            GattServerService.stop(this)
            setState(false)
            return
        }

        val btEnabled = getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        if (checkBluetoothPermissions() && btEnabled) {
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

        // Fall back to trampoline activity when Bluetooth is off, permissions are missing,
        // or the system blocks starting the foreground service directly from the tile.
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

    private fun setState(enabled: Boolean) {
        qsTile?.apply {
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = getString(if (enabled) R.string.tile_state_on else R.string.tile_state_off)
            }
            icon = Icon.createWithResource(this@ReceiverTileService, R.drawable.ic_catshare_mono)
            updateTile()
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        Log.d(TAG, "onStartListening")
        val discoverable = AppSettings(this).discoverableEnabled
        setState(discoverable || ServiceState.isReceiverRunning.value)

        val r = MyReceiver(this)
        registerInternalBroadcastReceiver(
            r, IntentFilter().apply {
                addAction(ServiceState.ACTION_UPDATE_RECEIVER_STATE)
            }
        )
        receiver = r

        sendBroadcast(ServiceState.getQueryIntent())

        if (discoverable && !ServiceState.isReceiverRunning.value && checkBluetoothPermissions()) {
            val btEnabled = getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
            if (btEnabled) {
                BootStartJobService.schedule(this, attempt = 0, delayMs = 0L)
            }
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        Log.d(TAG, "onStopListening")
        receiver?.let {
            unregisterReceiver(it)
        }
        receiver = null
    }
}
