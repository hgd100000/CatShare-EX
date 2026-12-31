package moe.reimu.catshare.nfc.transport

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Network
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import moe.reimu.catshare.models.ReceivedFile
import moe.reimu.catshare.utils.TAG
import moe.reimu.catshare.utils.ZipPathValidatorCallback
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Direction A WebSocket + HTTP chunked ZIP receiver for OPPO/OnePlus `0x9999` sessions.
 * Streams files straight into `MediaStore.Downloads` under `Downloads/CatShare EX`.
 */
class OshareWsClient(
    private val contentResolver: ContentResolver,
    private val host: String,
    private val port: Int,
    private val network: Network? = null,
    private val onProgress: (done: Long, total: Long) -> Unit,
    private val onFinished: (success: Boolean, reason: String, files: List<ReceivedFile>) -> Unit,
) {
    @Volatile private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    @Volatile private var closed = false
    @Volatile private var cancelled = false
    @Volatile private var downloadSocket: Socket? = null
    @Volatile private var currentTaskId: String? = null
    @Volatile private var currentTotalSize: Long = 0L
    @Volatile private var completionStatusSent = false
    private val receivedFiles = mutableListOf<ReceivedFile>()
    private val completionSent = AtomicBoolean(false)

    private fun finish(success: Boolean, reason: String) {
        if (completionSent.compareAndSet(false, true)) {
            onFinished(success, reason, receivedFiles.toList())
        }
    }

    fun connect(): Boolean {
        if (connectOnce(useTls = false)) return true
        return connectOnce(useTls = true)
    }

    fun cancel() {
        cancelled = true
        val taskId = currentTaskId
        if (taskId != null) {
            runCatching {
                val payload = JSONObject()
                    .put("taskId", taskId)
                    .put("type", 3)
                    .put("reason", "user refuse")
                    .put("id", taskId)
                sendText("action:0:status?$payload")
            }
        }
        runCatching { downloadSocket?.close() }
        runCatching { socket?.close() }
        socket = null
        finish(false, "Cancelled by user")
    }

    private fun openBoundSocket(useTls: Boolean): Socket {
        val plain = Socket()
        network?.bindSocket(plain)
        plain.connect(InetSocketAddress(host, port), 4_000)
        plain.soTimeout = 60_000
        if (!useTls) return plain
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(TRUST_ALL), SecureRandom())
        }.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        ssl.soTimeout = 60_000
        ssl.startHandshake()
        return ssl
    }

    private fun connectOnce(useTls: Boolean): Boolean {
        return try {
            closed = false
            cancelled = false
            completionStatusSent = false
            val raw = openBoundSocket(useTls)
            socket = raw
            input = raw.getInputStream()
            output = raw.getOutputStream()

            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            val req = "GET /websocket HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
            output!!.write(req.toByteArray(StandardCharsets.ISO_8859_1))
            output!!.flush()

            val head = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var headerEnd = -1
            while (headerEnd < 0) {
                val n = input!!.read(buf)
                if (n < 0) break
                head.write(buf, 0, n)
                headerEnd = indexOfHeaderEnd(head)
            }
            if (headerEnd < 0) return false
            val header = String(head.toByteArray(), 0, headerEnd, StandardCharsets.ISO_8859_1)
            if (!header.startsWith("HTTP/1.1 101")) return false
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(StandardCharsets.ISO_8859_1))
            )
            val got = header.lines()
                .firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()
            if (got != null && got != accept) return false
            true
        } catch (e: Throwable) {
            Log.w(TAG, "OshareWsClient connect(tls=$useTls) failed: ${e.message}")
            close()
            false
        }
    }

    fun readLoop() {
        try {
            while (!closed) {
                try {
                    val b0 = input!!.read()
                    if (b0 < 0) {
                        finishAfterClose("Peer closed WebSocket")
                        break
                    }
                    val b1 = input!!.read()
                    if (b1 < 0) {
                        finishAfterClose("Incomplete WebSocket frame")
                        break
                    }
                    val opcode = b0 and 0x0F
                    val masked = (b1 and 0x80) != 0
                    var len = (b1 and 0x7F).toLong()
                    if (len == 126L) {
                        len = (((input!!.read() shl 8) or input!!.read()) and 0xFFFF).toLong()
                    } else if (len == 127L) {
                        len = 0L
                        repeat(8) { len = (len shl 8) or input!!.read().toLong() }
                    }
                    val maskKey = if (masked) ByteArray(4).also { readFully(it) } else null
                    val payload = ByteArray(len.toInt())
                    readFully(payload)
                    if (maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                        }
                    }
                    when (opcode) {
                        0x1 -> handleMessage(String(payload, StandardCharsets.UTF_8))
                        0x8 -> {
                            sendFrame(0x8, ByteArray(0))
                            finishAfterClose("Peer sent close frame")
                            return
                        }
                        0x9 -> sendFrame(0xA, payload)
                    }
                } catch (_: SocketTimeoutException) {
                    if (closed) break
                }
            }
        } catch (e: Throwable) {
            if (!closed) {
                finishAfterClose(e.message ?: "WebSocket error")
            }
        } finally {
            close()
        }
    }

    private fun finishAfterClose(reason: String) {
        if (closed || cancelled) return
        if (completionStatusSent) {
            finish(true, "Completed")
        } else {
            finish(false, reason)
        }
    }

    private fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        out.write(0x80 or opcode)
        val len = payload.size
        when {
            len < 126 -> out.write(0x80 or len)
            len < 65536 -> {
                out.write(0x80 or 126)
                out.write(len shr 8)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                for (i in 7 downTo 0) out.write(((len.toLong() shr (i * 8)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i % 4].toInt())
        }
        out.flush()
    }

    private fun handleMessage(text: String) {
        val qIdx = text.indexOf('?')
        val head = if (qIdx >= 0) text.substring(0, qIdx) else text
        val jsonStr = if (qIdx >= 0) text.substring(qIdx + 1) else ""
        val parts = head.split(":")
        if (parts.size < 3) return
        val action = parts[0]
        val type = parts[1]
        val name = parts[2]

        when {
            name == "versionNegotiation" && action == "action" -> {
                val versions = runCatching {
                    val arr = JSONObject(jsonStr.ifEmpty { "{}" }).optJSONArray("versions")
                    if (arr != null) (0 until arr.length()).map { arr.getInt(it) } else emptyList()
                }.getOrDefault(emptyList())
                val chosen = if (1 in versions) 1 else (versions.firstOrNull() ?: 1)
                sendText("ack:$type:versionNegotiation?{\"version\":$chosen}")
            }

            name == "sendRequest" && action == "action" -> {
                val obj = runCatching { JSONObject(jsonStr.ifEmpty { "{}" }) }.getOrNull()
                currentTotalSize = obj?.optLong("totalSize", 0L) ?: 0L
                val taskId = obj?.optString("id")?.takeIf { it.isNotBlank() }
                currentTaskId = taskId
                sendText("ack:$type:sendRequest")
                taskId?.let { startDownload(it) }
            }

            name == "status" && action == "action" -> {
                val obj = runCatching { JSONObject(jsonStr.ifEmpty { "{}" }) }.getOrNull()
                val stType = obj?.optInt("type", -1) ?: -1
                val reason = obj?.optString("reason", "") ?: ""
                if (stType == 3 || reason.contains("refuse", true) || reason.contains("cancel", true)) {
                    cancelled = true
                    runCatching { downloadSocket?.close() }
                    runCatching { socket?.close() }
                    finish(false, "Cancelled by remote")
                } else {
                    sendText("ack:$type:status")
                }
            }

            name == "status" && action == "ack" -> {
                if (completionStatusSent) {
                    finish(true, "Completed")
                    Thread {
                        Thread.sleep(400L)
                        close()
                    }.start()
                }
            }
        }
    }

    private fun startDownload(taskId: String) {
        Thread {
            try {
                val ok = try {
                    downloadOnce(taskId, useTls = false)
                } catch (_: Throwable) {
                    if (cancelled) return@Thread
                    downloadOnce(taskId, useTls = true)
                }
                if (!ok) {
                    finish(false, "HTTP/HTTPS download failed")
                    return@Thread
                }
                sendText("action:0:status?{\"taskId\":\"$taskId\",\"type\":1}")
                completionStatusSent = true
                Thread {
                    Thread.sleep(2_500L)
                    if (!closed && !cancelled) {
                        finish(true, "Completed")
                        close()
                    }
                }.start()
            } catch (e: Throwable) {
                if (!cancelled) {
                    finish(false, e.message ?: "Download failed")
                }
            }
        }.start()
    }

    private fun downloadOnce(taskId: String, useTls: Boolean): Boolean {
        val raw = openBoundSocket(useTls)
        downloadSocket = raw

        val req = "GET /download?taskId=$taskId HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Connection: close\r\n\r\n"
        raw.getOutputStream().write(req.toByteArray(StandardCharsets.ISO_8859_1))
        raw.getOutputStream().flush()

        val ins = raw.getInputStream()
        val head = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var headerEnd = -1
        while (headerEnd < 0) {
            if (cancelled) throw IOException("Cancelled")
            val n = ins.read(buf)
            if (n < 0) throw IOException("Connection closed before headers")
            head.write(buf, 0, n)
            headerEnd = indexOfHeaderEnd(head)
        }
        val hb = head.toByteArray()
        val headerStr = String(hb, 0, headerEnd, StandardCharsets.ISO_8859_1)
        val isChunked = headerStr.lines().any {
            it.startsWith("Transfer-Encoding:", true) && it.contains("chunked", true)
        }
        val after = hb.size - (headerEnd + 4)
        val pb = PushbackInputStream(ins, after + 16)
        if (after > 0) pb.unread(hb, headerEnd + 4, after)
        val bodyIn = if (isChunked) ChunkedInputStream(pb) else pb

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            dalvik.system.ZipPathValidator.setCallback(ZipPathValidatorCallback)
        }

        val zis = ZipInputStream(BufferedInputStream(bodyIn, 64 * 1024))
        val wbuf = ByteArray(256 * 1024)
        var written = 0L
        var entry: ZipEntry? = zis.nextEntry
        while (entry != null) {
            if (cancelled) throw IOException("Cancelled")
            if (!entry.isDirectory) {
                val entryFile = File(entry.name)
                val ext = entryFile.extension
                val mime = if (ext.isNotEmpty()) {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                } else "application/octet-stream"
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, entryFile.name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CatShare EX")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Failed to create MediaStore entry for ${entryFile.name}")
                try {
                    val os = contentResolver.openOutputStream(uri)
                        ?: throw IOException("Failed to open output stream for ${entryFile.name}")
                    os.use {
                        var n: Int
                        while (zis.read(wbuf).also { n = it } >= 0) {
                            if (cancelled) throw IOException("Cancelled")
                            it.write(wbuf, 0, n)
                            written += n
                            onProgress(written, currentTotalSize)
                        }
                    }
                    receivedFiles.add(ReceivedFile(entryFile.name, uri, mime))
                } catch (e: Throwable) {
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
        onProgress(written, currentTotalSize)
        return receivedFiles.isNotEmpty()
    }

    private class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private var remaining = 0L
        private var eof = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (remaining == 0L && !nextChunk()) {
                eof = true
                return -1
            }
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) {
                eof = true
                return -1
            }
            remaining -= n
            if (remaining == 0L) {
                input.read()
                input.read()
            }
            return n
        }

        private fun nextChunk(): Boolean {
            val line = readLine() ?: return false
            val size = line.substringBefore(';').trim().toLongOrNull(16) ?: return false
            if (size == 0L) {
                while (!readLine().isNullOrEmpty()) { /* drain trailers */ }
                return false
            }
            remaining = size
            return true
        }

        private fun readLine(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == 13) {
                    if (input.read() != 10) return null
                    return sb.toString()
                }
                sb.append(c.toChar())
            }
        }
    }

    private fun readFully(buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input!!.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun indexOfHeaderEnd(baos: ByteArrayOutputStream): Int {
        val b = baos.toByteArray()
        for (i in 0..b.size - 4) {
            if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() &&
                b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()
            ) return i
        }
        return -1
    }

    fun close() {
        closed = true
        runCatching { downloadSocket?.close() }
        downloadSocket = null
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private val TRUST_ALL = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
    }
}
