package moe.reimu.catshare.utils

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.reimu.catshare.BuildConfig

object ServiceState {
    const val ACTION_QUERY_RECEIVER_STATE = "${BuildConfig.APPLICATION_ID}.QUERY_RECEIVER_STATE"
    const val ACTION_UPDATE_RECEIVER_STATE = "${BuildConfig.APPLICATION_ID}.UPDATE_RECEIVER_STATE"
    const val ACTION_STOP_SERVICE = "${BuildConfig.APPLICATION_ID}.STOP_SERVICE"
    const val ACTION_REFRESH_ADV = "${BuildConfig.APPLICATION_ID}.REFRESH_ADV"
    const val ACTION_REFRESH_DISCOVERY = "${BuildConfig.APPLICATION_ID}.REFRESH_DISCOVERY"

    private val _isReceiverRunning = MutableStateFlow(false)
    val isReceiverRunning: StateFlow<Boolean> = _isReceiverRunning.asStateFlow()

    private val _discoverableEnabled = MutableStateFlow<Boolean?>(null)
    val discoverableEnabled: StateFlow<Boolean?> = _discoverableEnabled.asStateFlow()

    fun setReceiverRunning(context: Context, isRunning: Boolean) {
        _isReceiverRunning.value = isRunning
        context.sendBroadcast(getUpdateIntent(isRunning))
    }

    fun setDiscoverableIntent(enabled: Boolean) {
        _discoverableEnabled.value = enabled
    }

    fun getQueryIntent() = Intent(ACTION_QUERY_RECEIVER_STATE)
    fun getUpdateIntent(isRunning: Boolean) = Intent(ACTION_UPDATE_RECEIVER_STATE).apply {
        putExtra("isRunning", isRunning)
    }

    fun getStopIntent(context: Context? = null) = Intent(ACTION_STOP_SERVICE).apply {
        if (context != null) setPackage(context.packageName)
    }
    fun getRefreshAdvIntent(context: Context? = null) = Intent(ACTION_REFRESH_ADV).apply {
        if (context != null) setPackage(context.packageName)
    }
    fun getRefreshDiscoveryIntent(context: Context? = null) = Intent(ACTION_REFRESH_DISCOVERY).apply {
        if (context != null) setPackage(context.packageName)
    }
}
