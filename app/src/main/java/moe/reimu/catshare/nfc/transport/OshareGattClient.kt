package moe.reimu.catshare.nfc.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import moe.reimu.catshare.utils.BleUtils
import moe.reimu.catshare.utils.TAG
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKey
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direction B GATT client: connects to peer's `0x9955` service after NFC `app/ptctouch` tap,
 * reads `0x9954` to register peer & obtain EC public key, then writes AES/CTR-encrypted
 * Wi-Fi Direct credentials to `0x9953`.
 */
@SuppressLint("MissingPermission")
class OshareGattClient(
    private val context: Context,
    private val mac: String,
    private val ourMac: String,
    private val ourSsid: String,
    private val ourPsk: String,
    private val ourFreq: Int,
    private val serverPort: Int,
    private val onFinished: (success: Boolean, reason: String) -> Unit,
) {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var p2pChar: BluetoothGattCharacteristic? = null
    private var rawSecretKey: SecretKey? = null
    private var connectAttempts = 0
    private var finished = false

    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val publicKeyB64: String = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)

    private val timeoutRunnable = Runnable {
        finish(false, "GATT handshake timed out")
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "OshareGattClient connected to $mac")
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "OshareGattClient disconnected status=$status")
                if (!finished && status == 133 && connectAttempts < 2) {
                    connectAttempts++
                    runCatching { gatt.close() }
                    uiHandler.postDelayed({ doConnect() }, 500L)
                } else if (!finished) {
                    finish(false, "GATT disconnected (status=$status)")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "discoverServices failed (status=$status)")
                return
            }
            val svc = gatt.getService(BleUtils.SERVICE_UUID)
            statusChar = svc?.getCharacteristic(BleUtils.CHAR_STATUS_UUID)
            p2pChar = svc?.getCharacteristic(BleUtils.CHAR_P2P_UUID)
            if (statusChar == null || p2pChar == null) {
                finish(false, "0x9955 service not found on peer")
                return
            }
            gatt.requestMtu(512)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val sc = statusChar ?: return finish(false, "0x9954 characteristic missing")
            gatt.readCharacteristic(sc)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != BleUtils.CHAR_STATUS_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic.value != null) {
                runCatching {
                    val raw = String(characteristic.value, StandardCharsets.UTF_8)
                    Log.i(TAG, "OshareGattClient 0x9954 status: $raw")
                    val json = JSONObject(raw)
                    val peerKey = json.optString("key", "")
                    if (peerKey.isNotEmpty()) {
                        rawSecretKey = deriveSecret(peerKey)
                    }
                }.onFailure {
                    Log.w(TAG, "Failed to parse 0x9954 status: ${it.message}")
                }
            }
            writeP2pInfo(gatt)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != BleUtils.CHAR_P2P_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "OshareGattClient 0x9953 credentials written to $mac")
                finish(true, "0x9953 credentials written")
            } else {
                finish(false, "Write 0x9953 failed (status=$status)")
            }
        }
    }

    fun connect() {
        connectAttempts = 0
        finished = false
        uiHandler.removeCallbacks(timeoutRunnable)
        uiHandler.postDelayed(timeoutRunnable, 15_000L)
        doConnect()
    }

    private fun doConnect() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            finish(false, "Bluetooth disabled")
            return
        }
        val device = runCatching { adapter.getRemoteDevice(mac) }.getOrNull()
            ?: return finish(false, "Invalid BLE address: $mac")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun writeP2pInfo(gatt: BluetoothGatt) {
        val ch = p2pChar ?: return finish(false, "0x9953 characteristic missing")
        val cleanMac = ourMac.ifBlank { "02:00:00:00:00:00" }
        val payload = JSONObject().apply {
            put("id", cleanMac)
            put("mac", rawSecretKey?.let { aesCtrEncrypt(cleanMac, it) } ?: cleanMac)
            put("freq", ourFreq)
            put("port", serverPort)
            put("ssid", rawSecretKey?.let { aesCtrEncrypt(ourSsid, it) } ?: ourSsid)
            put("psk", rawSecretKey?.let { aesCtrEncrypt(ourPsk, it) } ?: ourPsk)
            put("key", publicKeyB64)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        ch.value = payload
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (!gatt.writeCharacteristic(ch)) {
            finish(false, "writeCharacteristic returned false")
        }
    }

    private fun deriveSecret(peerPubB64: String): SecretKey {
        val keyFactory = KeyFactory.getInstance("EC")
        val peerPub = keyFactory.generatePublic(
            X509EncodedKeySpec(Base64.decode(peerPubB64, Base64.DEFAULT))
        )
        val raw = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(peerPub, true)
            generateSecret("TlsPremasterSecret")
        }
        return SecretKeySpec(raw.encoded, "AES")
    }

    private fun aesCtrEncrypt(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            key,
            IvParameterSpec("0102030405060708".toByteArray(StandardCharsets.UTF_8))
        )
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun finish(success: Boolean, reason: String) {
        if (finished) return
        finished = true
        uiHandler.removeCallbacksAndMessages(null)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        onFinished(success, reason)
    }

    fun disconnect() {
        finished = true
        uiHandler.removeCallbacksAndMessages(null)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }
}
