package moe.reimu.catshare.nfc

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import moe.reimu.catshare.nfc.transport.OppoNdefHceService
import moe.reimu.catshare.utils.TAG

/**
 * Dynamically enables or disables manifest-registered NFC entry points so that
 * when `nfcEnabled` is false the app does not respond to HCE AIDs or intercept
 * system `NDEF_DISCOVERED` intents.
 */
object NfcComponentState {
    private const val NDEF_ALIAS_CLASS = "moe.reimu.catshare.NfcReceiveNdefAlias"

    fun sync(context: Context, enabled: Boolean) {
        val pm = context.packageManager
        val targetState = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val components = listOf(
            ComponentName(context, OppoNdefHceService::class.java),
            ComponentName(context, NDEF_ALIAS_CLASS)
        )
        for (component in components) {
            runCatching {
                if (pm.getComponentEnabledSetting(component) != targetState) {
                    pm.setComponentEnabledSetting(
                        component,
                        targetState,
                        PackageManager.DONT_KILL_APP
                    )
                    Log.i(TAG, "NFC component ${component.shortClassName} -> enabled=$enabled")
                }
            }.onFailure {
                Log.w(TAG, "Failed to update NFC component ${component.shortClassName}: ${it.message}")
            }
        }
    }
}
