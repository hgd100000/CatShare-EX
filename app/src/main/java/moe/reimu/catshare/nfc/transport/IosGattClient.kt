package moe.reimu.catshare.nfc.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import moe.reimu.catshare.utils.TAG
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKey
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direction A GATT client (OPPO/OnePlus -> CatShare EX) using the `0x9999` iOS-compatible channel:
 *  1. Connect to peer `0x9999`, subscribe to `0x9898`
 *  2. Read `0x9897` band -> `{"state","key","version","pv"}`
 *  3. Derive ECDH + AES/CBC key (first 16 chars of Base64(secret), IV=`0102030405060708`)
 *  4. Write `0x9896` init JSON with `rdcode` from NDEF URI
 *  5. Handle `account_id` -> `wlan` -> receive confirmation -> hotspot credentials (`ssid`/`psk`/`ip`/`port`)
 *  6. After joining hotspot, caller invokes `sendIpPort(localIp, port)` to trigger peer's HTTP/WS server
 */
@SuppressLint("MissingPermission")
class IosGattClient(
    private val context: Context,
    private val mac: String,
    private val ndefCode: String,
    private val deviceName: String,
    private val bandReadDelayMs: Long = 1_500L,
    private val onReady: (() -> Unit)? = null,
    private val onReceiveConfirm: ((sender: String) -> Unit)? = null,
    private val onWifiInfo: (ssid: String, psk: String, ip: String, port: Int) -> Unit,
    private val onFinished: (success: Boolean, reason: String) -> Unit,
) {
    companion object {
        val SERVICE: UUID = UUID.fromString("00009999-0000-1000-8000-00805f9b34fb")
        val C_9897: UUID = UUID.fromString("00009897-0000-1000-8000-00805f9b34fb")
        val C_9896: UUID = UUID.fromString("00009896-0000-1000-8000-00805f9b34fb")
        val C_9898: UUID = UUID.fromString("00009898-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val VERSION = "10302"
        const val PV = 6
        const val MISSING_9999_PREFIX = "MISSING_0x9999"
        private const val TIMEOUT_MS = 30_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val MAX_CONNECT_RETRIES = 2
    }

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var state = 0
    private var c9897: BluetoothGattCharacteristic? = null
    private var c9896: BluetoothGattCharacteristic? = null
    private var c9898: BluetoothGattCharacteristic? = null
    private val writeQueue = ArrayDeque<Pair<String, String>>()
    private var writeInFlight = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val publicKeyB64: String = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)
    private var cbcSecret: SecretKey? = null
    private var oppoPublicKeyB64: String = ""
    private var connectAttempts = 0
    private var serviceRetries = 0
    private var mtuConfigured = false
    private var readyDispatched = false
    private var serviceChangedReinitPending = false
    private var finished = false

    private val timeoutRunnable = Runnable {
        finish(false, "NFC BLE negotiation timed out (state=$state)")
    }

    private val connectTimeoutRunnable = Runnable {
        if (connectAttempts < MAX_CONNECT_RETRIES) {
            connectAttempts++
            Log.w(TAG, "IosGattClient connect timeout, retrying ($connectAttempts/$MAX_CONNECT_RETRIES)")
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            doConnect()
        } else {
            finish(false, "NFC BLE connect timeout")
        }
    }

    private val writeTimeoutRunnable = Runnable {
        writeInFlight = false
        pumpWriteQueue()
    }

    private val bandReadRunnable = Runnable {
        val g = gatt ?: return@Runnable
        val c = c9897 ?: return@Runnable
        g.readCharacteristic(c)
    }

    private val cccdFallbackRunnable = Runnable {
        onNotificationsReady()
    }

    private fun onNotificationsReady() {
        uiHandler.removeCallbacks(cccdFallbackRunnable)
        if (!readyDispatched) {
            readyDispatched = true
            uiHandler.post { onReady?.invoke() }
        } else if (serviceChangedReinitPending && state <= 1) {
            serviceChangedReinitPending = false
            Log.i(TAG, "IosGattClient re-reading 0x9897 after onServiceChanged")
            uiHandler.removeCallbacks(bandReadRunnable)
            uiHandler.postDelayed(bandReadRunnable, 300L)
        }
    }

    private fun enableNotifications(gatt: BluetoothGatt) {
        val notifyChar = c9898 ?: return finish(false, "0x9898 missing")
        gatt.setCharacteristicNotification(notifyChar, true)
        val desc = notifyChar.getDescriptor(CCCD)
        uiHandler.removeCallbacks(cccdFallbackRunnable)
        if (desc != null) {
            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            uiHandler.postDelayed(cccdFallbackRunnable, 700L)
            if (!gatt.writeDescriptor(desc)) {
                onNotificationsReady()
            }
        } else {
            onNotificationsReady()
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "IosGattClient connected to ${gatt.device.address}")
                uiHandler.removeCallbacks(connectTimeoutRunnable)
                uiHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "IosGattClient disconnected status=$status")
                uiHandler.removeCallbacksAndMessages(null)
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            Log.w(TAG, "IosGattClient onServiceChanged (state=$state, ready=$readyDispatched)")
            if (finished || state >= 3) return
            uiHandler.removeCallbacks(bandReadRunnable)
            uiHandler.removeCallbacks(cccdFallbackRunnable)
            writeQueue.clear()
            writeInFlight = false
            if (readyDispatched) {
                serviceChangedReinitPending = true
            }
            uiHandler.postDelayed({
                if (!finished) {
                    runCatching { gatt.discoverServices() }
                }
            }, 150L)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "discoverServices failed (status=$status)")
                return
            }
            val foundUuids = gatt.services.joinToString(",") { it.uuid.toString().substring(4, 8) }
            Log.i(TAG, "IosGattClient discovered services on ${gatt.device.address}: [$foundUuids]")
            val svc = gatt.getService(SERVICE)
            if (svc == null) {
                if (serviceRetries < 1) {
                    serviceRetries++
                    Log.w(TAG, "0x9999 not found yet (retry #$serviceRetries/1), re-discovering...")
                    uiHandler.postDelayed({
                        runCatching { gatt.discoverServices() }
                    }, 600L)
                    return
                }
                finish(false, "$MISSING_9999_PREFIX [$foundUuids]")
                return
            }
            c9897 = svc.getCharacteristic(C_9897)
            c9896 = svc.getCharacteristic(C_9896)
            c9898 = svc.getCharacteristic(C_9898)
            if (c9897 == null || c9896 == null || c9898 == null) {
                finish(false, "0x9999 characteristics missing")
                return
            }
            uiHandler.removeCallbacks(connectTimeoutRunnable)
            if (!mtuConfigured) {
                if (!gatt.requestMtu(512)) {
                    mtuConfigured = true
                    enableNotifications(gatt)
                }
            } else {
                enableNotifications(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "IosGattClient MTU=$mtu status=$status")
            mtuConfigured = true
            enableNotifications(gatt)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == CCCD) {
                Log.d(TAG, "IosGattClient 0x9898 CCCD subscribed (status=$status)")
                onNotificationsReady()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != C_9897) return
            val v = characteristic.value
            if (status != BluetoothGatt.GATT_SUCCESS || v == null) {
                finish(false, "0x9897 read failed (status=$status)")
                return
            }
            try {
                val raw = String(v, StandardCharsets.UTF_8)
                val json = runCatching { JSONObject(raw) }.getOrElse {
                    val start = raw.indexOf('{')
                    val end = raw.indexOf('}', start)
                    if (start >= 0 && end > start) JSONObject(raw.substring(start, end + 1)) else throw it
                }
                if (json.optInt("state", 0) != 0) {
                    finish(false, "Peer not ready (swipe up on peer first)")
                    return
                }
                oppoPublicKeyB64 = json.optString("key", "")
                if (oppoPublicKeyB64.isEmpty()) {
                    finish(false, "Peer EC public key empty")
                    return
                }
                deriveSecret()
                state = 1
                writeInit()
            } catch (e: Exception) {
                finish(false, "0x9897 parse error: ${e.message}")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == C_9898 && characteristic.value != null) {
                handleNotify(String(characteristic.value, StandardCharsets.UTF_8))
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid == C_9896) {
                uiHandler.removeCallbacks(writeTimeoutRunnable)
                writeInFlight = false
                pumpWriteQueue()
            }
        }
    }

    private fun deriveSecret() {
        val keyFactory = KeyFactory.getInstance("EC")
        val peerPub = keyFactory.generatePublic(
            X509EncodedKeySpec(Base64.decode(oppoPublicKeyB64, Base64.DEFAULT))
        )
        val raw = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(peerPub, true)
            generateSecret("TlsPremasterSecret")
        }
        val b64 = Base64.encodeToString(raw.encoded, Base64.NO_WRAP)
        val keyStr = if (b64.length > 16) b64.substring(0, 16) else b64.padEnd(16, '0')
        cbcSecret = SecretKeySpec(keyStr.toByteArray(StandardCharsets.UTF_8), "AES")
    }

    private fun aesCbcEncrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            cbcSecret,
            IvParameterSpec("0102030405060708".toByteArray(StandardCharsets.UTF_8))
        )
        return Base64.encodeToString(cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun aesCbcDecrypt(b64: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            cbcSecret,
            IvParameterSpec("0102030405060708".toByteArray(StandardCharsets.UTF_8))
        )
        return String(cipher.doFinal(Base64.decode(b64, Base64.DEFAULT)), StandardCharsets.UTF_8)
    }

    private fun tryDecrypt(v: String): String {
        if (v.isEmpty() || cbcSecret == null) return v
        return runCatching { aesCbcDecrypt(v) }.getOrDefault(v)
    }

    private fun writeInit() {
        val json = JSONObject().apply {
            put("key", publicKeyB64)
            put("isFast", false)
            put("version", VERSION)
            put("pv", PV)
            put("type", "file/*")
            put("number", 1)
            put("dname", deviceName)
            put("rdcode", ndefCode)
        }.toString()
        write9896(json, "init")
    }

    private fun writeAccount() {
        val enc = aesCbcEncrypt("catshare-" + System.currentTimeMillis())
        write9896(JSONObject().put("account_id", enc).toString(), "account")
    }

    private fun writeWlanConfirm() {
        write9896("{\"wlan\":\"wlan\"}", "wlan")
    }

    fun sendAccept() {
        if (state == 3) {
            write9896("0", "hotspot_ack")
        }
    }

    fun sendReject() {
        if (state == 3) {
            write9896("4", "hotspot_reject")
        }
    }

    fun sendIpPort(ip: String, port: Int) {
        if (gatt == null || c9896 == null) return
        val json = JSONObject().put("ip", ip).put("port", port).toString()
        write9896(json, "ip_port")
    }

    private fun write9896(json: String, tag: String) {
        writeQueue.add(json to tag)
        pumpWriteQueue()
    }

    private fun pumpWriteQueue() {
        if (writeInFlight) return
        val g = gatt ?: return
        val ch = c9896 ?: return
        val item = writeQueue.removeFirstOrNull() ?: return
        writeInFlight = true
        ch.value = item.first.toByteArray(StandardCharsets.UTF_8)
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        Log.d(TAG, "0x9896 ${item.second}: ${item.first.take(120)}")
        uiHandler.removeCallbacks(writeTimeoutRunnable)
        uiHandler.postDelayed(writeTimeoutRunnable, 5_000L)
        if (!runCatching { g.writeCharacteristic(ch) }.getOrDefault(false)) {
            writeInFlight = false
            pumpWriteQueue()
        }
    }

    private fun handleNotify(raw: String) {
        runCatching {
            val json = JSONObject(raw)
            when {
                (json.has("OLiveSF") || json.has("OLivePF")) ||
                    (json.has("dname") && json.has("key") && json.has("type")) -> {
                    val sender = json.optString("dname")
                    state = 3
                    if (onReceiveConfirm != null) {
                        onReceiveConfirm.invoke(sender)
                    } else {
                        write9896("0", "hotspot_ack")
                    }
                }

                json.has("ssid") -> {
                    val ssid = tryDecrypt(json.optString("ssid"))
                    val psk = tryDecrypt(json.optString("psk"))
                    val ip = tryDecrypt(json.optString("ip"))
                    val port = tryDecrypt(json.optString("port")).toIntOrNull() ?: 8959
                    uiHandler.removeCallbacks(timeoutRunnable)
                    state = 4
                    onWifiInfo(ssid, psk, ip, port)
                }

                json.has("wlan") -> {
                    state = 3
                    writeWlanConfirm()
                }

                json.has("account_id") -> {
                    state = 6
                    writeAccount()
                }
            }
        }.onFailure {
            Log.w(TAG, "0x9898 parse failed: ${it.message}")
        }
    }

    fun connect() {
        connectAttempts = 0
        serviceRetries = 0
        mtuConfigured = false
        readyDispatched = false
        serviceChangedReinitPending = false
        finished = false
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
        uiHandler.removeCallbacks(connectTimeoutRunnable)
        uiHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun readBand(delayMs: Long = bandReadDelayMs) {
        if (gatt == null || c9897 == null) {
            finish(false, "GATT not ready")
            return
        }
        uiHandler.removeCallbacks(timeoutRunnable)
        uiHandler.postDelayed(timeoutRunnable, TIMEOUT_MS)
        uiHandler.removeCallbacks(bandReadRunnable)
        uiHandler.postDelayed(bandReadRunnable, delayMs)
    }

    private fun finish(success: Boolean, reason: String) {
        if (finished) return
        finished = true
        disconnect()
        onFinished(success, reason)
    }

    fun disconnect() {
        uiHandler.removeCallbacksAndMessages(null)
        writeQueue.clear()
        writeInFlight = false
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }
}
