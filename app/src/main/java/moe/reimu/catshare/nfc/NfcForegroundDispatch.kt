package moe.reimu.catshare.nfc

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import android.nfc.tech.NfcF
import android.os.Build
import android.util.Log
import moe.reimu.catshare.nfc.transport.OppoNdefHceService
import moe.reimu.catshare.utils.TAG

class NfcForegroundDispatch(private val activity: Activity) {
    private val adapter: NfcAdapter? by lazy { NfcAdapter.getDefaultAdapter(activity) }
    private val cardEmulation: CardEmulation? by lazy {
        adapter?.let { runCatching { CardEmulation.getInstance(it) }.getOrNull() }
    }
    private val hceComponent by lazy { ComponentName(activity, OppoNdefHceService::class.java) }
    private val deduplicator = NfcInvitationDeduplicator()

    val isSupported: Boolean
        get() = adapter != null

    val isEnabled: Boolean
        get() = adapter?.isEnabled == true

    fun enable(preferHce: Boolean = true) {
        val nfcAdapter = adapter ?: return
        if (!nfcAdapter.isEnabled) return

        runCatching {
            val pendingIntent = PendingIntent.getActivity(
                activity,
                0,
                Intent(activity, activity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val filters = arrayOf(
                IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
                    addDataScheme("https")
                    addDataAuthority("connect.oppo.com", null)
                },
                IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
                    addDataType("text/plain")
                    addDataType("text/uri-list")
                },
                IntentFilter(NfcAdapter.ACTION_TAG_DISCOVERED),
                IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED),
            )
            nfcAdapter.enableForegroundDispatch(
                activity,
                pendingIntent,
                filters,
                arrayOf(
                    arrayOf(NfcF::class.java.name),
                    arrayOf(NfcA::class.java.name),
                    arrayOf(IsoDep::class.java.name),
                    arrayOf(MifareClassic::class.java.name),
                ),
            )
        }.onFailure {
            Log.w(TAG, "Failed to enable NFC foreground dispatch: ${it.message}")
        }

        if (preferHce) {
            runCatching { cardEmulation?.setPreferredService(activity, hceComponent) }
                .onFailure { Log.w(TAG, "Failed to set preferred HCE service: ${it.message}") }
        }
    }

    fun disable() {
        runCatching { cardEmulation?.unsetPreferredService(activity) }
        runCatching { adapter?.disableForegroundDispatch(activity) }
    }

    fun invitationFrom(intent: Intent?): OppoNfcInvitation? {
        if (intent == null) return null
        val rawUri = intent.dataString ?: readUriFromNdef(intent)
        val invitation = OppoNfcInvitationParser.parse(rawUri) ?: return null
        return invitation.takeIf(deduplicator::accept)
    }

    @Suppress("DEPRECATION")
    private fun readUriFromNdef(intent: Intent): String? {
        val messages = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
        } else {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        }
        messages?.filterIsInstance<NdefMessage>()?.forEach { message ->
            message.records.forEach { record ->
                record.toUri()?.toString()?.let { return it }
            }
        }

        val tag = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        } ?: return null

        return runCatching {
            val ndef = Ndef.get(tag) ?: return@runCatching null
            ndef.connect()
            try {
                ndef.ndefMessage?.records?.firstNotNullOfOrNull { it.toUri()?.toString() }
            } finally {
                ndef.close()
            }
        }.getOrNull()
    }
}
