package moe.reimu.catshare

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import moe.reimu.catshare.nfc.NfcComponentState
import moe.reimu.catshare.utils.NotificationUtils
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.TransferUiState
import java.util.concurrent.atomic.AtomicBoolean

class MyApplication : Application() {
    private val isBusy = AtomicBoolean()
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()

        instance = this

        NotificationUtils.createChannels(this)
        NfcComponentState.sync(this, AppSettings(this).nfcEnabled)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                TransferUiState.setAppForeground(startedActivities > 0)
                if (activity is MainActivity) {
                    TransferUiState.setMainForeground(true)
                }
            }

            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (activity is MainActivity) {
                    TransferUiState.setMainForeground(false)
                }
                TransferUiState.setAppForeground(startedActivities > 0)
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    fun setBusy() = if (isBusy.compareAndSet(false, true)) {
        Log.i(TAG, "Setting busy flag")
        true
    } else {
        false
    }

    fun clearBusy() {
        Log.i(TAG, "Clearing busy flag")
        isBusy.set(false)
    }

    fun getBusy() = isBusy.get()

    companion object {
        private var instance: MyApplication? = null

        fun getInstance() = instance!!
    }
}