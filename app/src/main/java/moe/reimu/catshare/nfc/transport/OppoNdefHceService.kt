package moe.reimu.catshare.nfc.transport

import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.utils.RootUtils
import moe.reimu.catshare.utils.TAG
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HCE Type 4 Tag emulation for Direction B (CatShare EX -> OPPO/OnePlus).
 *
 * Presents AID `D2760000850101` (`category="other"`) containing a MIME `app/ptctouch`
 * NDEF record: `[0x03][12-byte IV][AES-GCM-128 ciphertext of NfcPublishData protobuf]`.
 */
class OppoNdefHceService : HostApduService() {

    companion object {
        private const val NDEF_AID_V2 = "D2760000850101"
        private const val SELECT_APP_PREFIX = "00A40400"
        private const val SELECT_FILE_PREFIX = "00A4000C"
        private const val READ_BINARY_PREFIX = "00B0"
        private const val FILE_ID_CC = "E103"
        private const val FILE_ID_NDEF = "E104"

        // Standard NFC Forum Type 4 Tag v2.0 Capability Container (15 bytes)
        private val CC_FILE = byteArrayOf(
            0x00, 0x0F,       // CCLEN = 15
            0x20,             // Mapping Version 2.0
            0x00, 0xFF.toByte(), // MLe = 255
            0x00, 0xFF.toByte(), // MLc = 255
            0x04, 0x06,       // NDEF File Control TLV (T=04, L=06)
            0xE1.toByte(), 0x04, // File ID = E104
            0x04, 0x00,       // Max NDEF file size = 1024
            0x00,             // Read access: granted without security
            0xFF.toByte()     // Write access: denied (read-only)
        )

        private const val SELECTED_NONE = 0
        private const val SELECTED_CC = 1
        private const val SELECTED_NDEF = 2

        // Same-brand NFC payload AES-GCM-128 key (24 bytes / 192-bit key matching OPPO/MTA)
        private val AES_KEY = "D78FE3197EA65E04635262D97A7BBE9DB59D1F660D0F42D3".let { hex ->
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        @Volatile
        var btMac: String = "02:00:00:00:00:00"

        @Volatile
        private var resolvedBtMac: String? = null

        @Volatile
        var topActivityPackageName: String = BuildConfig.APPLICATION_ID

        @Volatile
        var selectCount: Int = 0

        @Volatile
        var ndefReadCount: Int = 0

        @Volatile
        private var ndefBytes: ByteArray? = null

        @Volatile
        var onSelectListener: ((Int) -> Unit)? = null

        @Volatile
        var onNdefReadCompleteListener: ((Int) -> Unit)? = null

        private val bgScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        fun resolveBtMacBlocking(context: Context): String {
            resolvedBtMac?.let { return it }
            var mac = runCatching {
                Settings.Secure.getString(context.contentResolver, "bluetooth_address")
            }.getOrNull()?.trim()?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
            if (mac == null && AppSettings(context).isRootMode) {
                mac = RootUtils.exec("settings get secure bluetooth_address", 3_000L)
                    .stdout.trim().takeIf { it.isNotBlank() && it != "null" && it != "02:00:00:00:00:00" }
            }
            val normalized = (mac ?: "02:00:00:00:00:00").uppercase()
            if (normalized != "02:00:00:00:00:00") {
                resolvedBtMac = normalized
            }
            btMac = normalized
            invalidate()
            return normalized
        }

        fun prepareIdentityAsync(context: Context, packageName: String = BuildConfig.APPLICATION_ID) {
            topActivityPackageName = packageName
            val appCtx = context.applicationContext
            if (resolvedBtMac != null) {
                btMac = resolvedBtMac!!
                invalidate()
                return
            }
            bgScope.launch {
                val resolved = resolveBtMacBlocking(appCtx)
                Log.i(TAG, "OppoNdefHceService prepared btMac=$resolved")
            }
        }

        @Synchronized
        fun buildNdefMessage(): ByteArray {
            ndefBytes?.let { return it }
            val payload = encryptPublishData(buildNfcPublishData())
            val msg = NdefMessage(NdefRecord.createMime("app/ptctouch", payload)).toByteArray()
            ndefBytes = msg
            return msg
        }

        @Synchronized
        fun invalidate() {
            ndefBytes = null
        }

        private fun buildNfcPublishData(): ByteArray {
            val cleanMac = btMac.trim().uppercase()
            val out = ByteArrayOutputStream()
            writeVarintField(out, 1, 8) // deviceType = 8 (PAD path accepted by OPPO)
            writeVarintField(out, 2, 32) // connectType = 32
            writeBytesField(out, 3, cleanMac.toByteArray(Charsets.US_ASCII))
            writeVarintField(out, 4, 1) // btEnabled = true
            writeVarintField(out, 5, 1) // wifiEnabled = true
            writeVarintField(out, 9, 1) // version = 1
            writeBytesField(out, 17, topActivityPackageName.toByteArray(Charsets.US_ASCII))
            writeBytesField(out, 18, "16.35.0".toByteArray(Charsets.US_ASCII))
            return out.toByteArray()
        }

        private fun encryptPublishData(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY, "AES"), GCMParameterSpec(128, iv))
            val enc = cipher.doFinal(plain)
            return ByteArrayOutputStream().apply {
                write(0x03)
                write(iv)
                write(enc)
            }.toByteArray()
        }

        private fun writeVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
            writeVarint(out, ((field shl 3) or 0).toLong())
            writeVarint(out, value)
        }

        private fun writeBytesField(out: ByteArrayOutputStream, field: Int, value: ByteArray) {
            writeVarint(out, ((field shl 3) or 2).toLong())
            writeVarint(out, value.size.toLong())
            out.write(value)
        }

        private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) {
                    out.write(b)
                    break
                } else {
                    out.write(b or 0x80)
                }
            }
        }
    }

    private var selectedFile: Int = SELECTED_NONE

    override fun onCreate() {
        super.onCreate()
        if (btMac == "02:00:00:00:00:00") {
            prepareIdentityAsync(this)
        }
    }

    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray {
        val hex = commandApdu.joinToString("") { "%02X".format(it) }
        Log.d(TAG, "HCE APDU: $hex")
        return try {
            when {
                hex.startsWith(SELECT_APP_PREFIX) -> {
                    val lc = if (hex.length >= 10) hex.substring(8, 10).toInt(16) else 0
                    val aid = if (lc > 0 && hex.length >= 10 + lc * 2) {
                        hex.substring(10, 10 + lc * 2)
                    } else {
                        ""
                    }
                    if (aid == NDEF_AID_V2) {
                        selectedFile = SELECTED_NONE
                        val count = ++selectCount
                        Log.i(TAG, "HCE SELECT NDEF AID matched (count=$count)")
                        onSelectListener?.invoke(count)
                        SW_OK
                    } else {
                        SW_FILE_NOT_FOUND
                    }
                }

                hex.startsWith(SELECT_FILE_PREFIX) -> {
                    val fileId = if (hex.length >= 14) hex.substring(10, 14) else ""
                    when (fileId) {
                        FILE_ID_CC -> {
                            selectedFile = SELECTED_CC
                            Log.d(TAG, "HCE SELECT CC file (E103) -> 9000")
                            SW_OK
                        }
                        FILE_ID_NDEF -> {
                            selectedFile = SELECTED_NDEF
                            Log.d(TAG, "HCE SELECT NDEF file (E104) -> 9000")
                            SW_OK
                        }
                        else -> SW_FILE_NOT_FOUND
                    }
                }

                hex.startsWith(READ_BINARY_PREFIX) -> {
                    val off = (hex.substring(4, 6).toInt(16) shl 8) or hex.substring(6, 8).toInt(16)
                    val len = if (hex.length >= 10) hex.substring(8, 10).toInt(16) else 0
                    val data = when (selectedFile) {
                        SELECTED_CC -> CC_FILE
                        SELECTED_NDEF -> {
                            val msg = buildNdefMessage()
                            // Type 4 Tag NDEF file starts with 2-byte big-endian NLEN
                            byteArrayOf(((msg.size shr 8) and 0xFF).toByte(), (msg.size and 0xFF).toByte()) + msg
                        }
                        else -> buildNdefMessage() // Legacy direct READ BINARY fallback
                    }
                    if (off >= data.size) {
                        SW_WRONG_P1P2
                    } else {
                        val end = minOf(off + len, data.size)
                        val resp = data.copyOfRange(off, end) + SW_OK
                        if (selectedFile == SELECTED_NDEF && off >= 2 && end >= data.size) {
                            val count = ++ndefReadCount
                            Log.i(TAG, "HCE NDEF read completed (${data.size}B, btMac=$btMac, count=$count)")
                            onNdefReadCompleteListener?.invoke(count)
                        }
                        resp
                    }
                }

                else -> SW_UNKNOWN
            }
        } catch (e: Exception) {
            Log.e(TAG, "HCE APDU error: ${e.message}")
            SW_UNKNOWN
        }
    }

    override fun onDeactivated(reason: Int) {
        selectedFile = SELECTED_NONE
        Log.d(TAG, "HCE deactivated (reason=$reason)")
    }
}

private val SW_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
private val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
private val SW_WRONG_P1P2 = byteArrayOf(0x6B.toByte(), 0x00.toByte())
private val SW_UNKNOWN = byteArrayOf(0x6F.toByte(), 0x00.toByte())
