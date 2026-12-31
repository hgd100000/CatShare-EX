package moe.reimu.catshare.services

import android.app.ForegroundServiceStartNotAllowedException
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.utils.RootUtils
import moe.reimu.catshare.utils.ServiceState
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.checkBluetoothPermissions

class BootStartJobService : JobService() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onStartJob(params: JobParameters): Boolean {
        val attempt = params.extras.getInt(EXTRA_ATTEMPT, 0)
        Log.i(TAG, "BootStartJobService running attempt=$attempt")

        val settings = AppSettings(this)
        if (!settings.discoverableEnabled) {
            jobFinished(params, false)
            return false
        }

        if (ServiceState.isReceiverRunning.value) {
            Log.d(TAG, "GattServerService already running")
            jobFinished(params, false)
            return false
        }

        if (!checkBluetoothPermissions()) {
            Log.w(TAG, "Bluetooth permissions not granted; cannot auto-start GattServerService")
            jobFinished(params, false)
            return false
        }

        val btAdapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            Log.i(TAG, "Bluetooth not ready yet on attempt=$attempt")
            scheduleRetryIfNeeded(attempt)
            jobFinished(params, false)
            return false
        }

        serviceScope.launch {
            var started = false
            try {
                ContextCompat.startForegroundService(
                    this@BootStartJobService,
                    GattServerService.getIntent(this@BootStartJobService)
                )
                started = true
                Log.i(TAG, "Started GattServerService from BootStartJobService")
            } catch (e: Exception) {
                val blocked = Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException
                Log.w(TAG, "Direct FGS start failed (blocked=$blocked): ${e.message}")
                if (settings.isRootMode) {
                    val component = "${BuildConfig.APPLICATION_ID}/${GattServerService::class.java.name}"
                    started = RootUtils.startForegroundServiceByRoot(component)
                }
            }

            if (!started) {
                scheduleRetryIfNeeded(attempt)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    private fun scheduleRetryIfNeeded(currentAttempt: Int) {
        val nextAttempt = currentAttempt + 1
        if (nextAttempt < RETRY_DELAYS_MS.size) {
            schedule(this, nextAttempt, RETRY_DELAYS_MS[nextAttempt])
        } else {
            Log.w(TAG, "Exhausted BootStartJobService retry attempts")
        }
    }

    companion object {
        private const val JOB_ID = 41001
        private const val EXTRA_ATTEMPT = "attempt"
        private val RETRY_DELAYS_MS = longArrayOf(0L, 10_000L, 30_000L, 60_000L)

        fun schedule(context: Context, attempt: Int = 0, delayMs: Long = 0L) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val extras = PersistableBundle().apply {
                putInt(EXTRA_ATTEMPT, attempt)
            }
            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, BootStartJobService::class.java)
            )
                .setExtras(extras)
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 15_000L)
                .setPersisted(false)
                .build()
            val result = scheduler.schedule(info)
            Log.d(TAG, "Scheduled BootStartJobService attempt=$attempt delay=${delayMs}ms result=$result")
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            scheduler.cancel(JOB_ID)
            Log.d(TAG, "Cancelled BootStartJobService")
        }
    }
}
