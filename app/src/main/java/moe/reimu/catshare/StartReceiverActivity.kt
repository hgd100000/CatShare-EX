package moe.reimu.catshare

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import moe.reimu.catshare.services.GattServerService

class StartReceiverActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.getBooleanExtra("shouldStop", false)) {
            GattServerService.stop(this)
        } else {
            val btEnabled = getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
            val wifiEnabled = getSystemService(WifiManager::class.java)?.isWifiEnabled == true
            if (btEnabled && wifiEnabled) {
                GattServerService.start(this)
            }
        }

        finish()
    }

    companion object {
        fun getIntent(context: Context, shouldStop: Boolean): Intent {
            return Intent(context, StartReceiverActivity::class.java).apply {
                putExtra("shouldStop", shouldStop)
            }
        }
    }
}
