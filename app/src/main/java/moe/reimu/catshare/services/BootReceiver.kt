package moe.reimu.catshare.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.utils.DirectShareHelper
import moe.reimu.catshare.utils.TAG

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "BootReceiver received: $action")

        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        // Wait until credential-encrypted storage is unlocked before reading SharedPreferences.
        val userManager = context.getSystemService(UserManager::class.java)
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED && userManager != null && !userManager.isUserUnlocked) {
            Log.d(TAG, "User storage still locked; deferring until BOOT_COMPLETED")
            return
        }

        val settings = AppSettings(context)
        if (!settings.discoverableEnabled) {
            Log.d(TAG, "Discoverable is disabled, skipping boot auto-start")
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                DirectShareHelper.clear(context)
            }
            return
        }

        BootStartJobService.schedule(context, attempt = 0, delayMs = 0L)
    }
}
