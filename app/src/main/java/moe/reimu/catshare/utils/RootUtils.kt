package moe.reimu.catshare.utils

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.reimu.catshare.AppSettings
import java.io.File
import java.util.concurrent.TimeUnit

data class RootExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
) {
    val isSuccess: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Compatibility helper for common Android root managers:
 * Magisk / Kitsune Mask / Magisk Delta, KernelSU / KernelSU Next / SukiSU,
 * APatch, SuperSU, and generic su binaries.
 *
 * Uses `su -c <script>` directly instead of `su 0 sh -c` so SELinux context
 * is preserved across APatch / KernelSU / Magisk implementations.
 */
object RootUtils {
    private val SU_CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/product/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su"
    )

    @Volatile
    private var cachedSuPath: String? = null

    @Volatile
    private var lastRootCheckTimeMs: Long = 0L

    @Volatile
    private var lastRootAvailable: Boolean? = null

    private const val ROOT_CHECK_TTL_MS = 15_000L
    private const val DEFAULT_TIMEOUT_MS = 5_000L

    fun clearCache() {
        cachedSuPath = null
        lastRootAvailable = null
        lastRootCheckTimeMs = 0L
    }

    private fun resolveSuCandidates(): List<String> {
        val result = LinkedHashSet<String>()
        cachedSuPath?.let { result.add(it) }
        for (candidate in SU_CANDIDATES) {
            if (candidate == "su") {
                result.add(candidate)
            } else if (File(candidate).let { it.exists() && it.canExecute() }) {
                result.add(candidate)
            }
        }
        return result.toList()
    }

    fun exec(script: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): RootExecResult {
        val candidates = resolveSuCandidates()
        var lastResult = RootExecResult(-1, "", "su binary not found")

        for (su in candidates) {
            val res = runSingle(su, script, timeoutMs)
            if (res.isSuccess) {
                cachedSuPath = su
                return res
            }
            lastResult = res
            // If su executed and returned a real non-zero exit code without missing binary,
            // only keep trying other paths if stderr hints it wasn't found / denied at exec.
            if (res.exitCode == 0 || (res.stderr.isNotBlank() && res.stderr.contains("denied", ignoreCase = true))) {
                return res
            }
        }

        return lastResult
    }

    private fun runSingle(suBinary: String, script: String, timeoutMs: Long): RootExecResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder(suBinary, "-c", script).start()
            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { stdoutBuilder.append(it.readText()) }
                }
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                runCatching {
                    process.errorStream.bufferedReader().use { stderrBuilder.append(it.readText()) }
                }
            }.apply { isDaemon = true; start() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return RootExecResult(-1, "", "timeout after ${timeoutMs}ms", timedOut = true)
            }

            outThread.join(500)
            errThread.join(500)

            RootExecResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuilder.toString().trim(),
                stderr = stderrBuilder.toString().trim()
            )
        } catch (e: Exception) {
            Log.d(TAG, "Root exec failed using $suBinary: ${e.message}")
            RootExecResult(-1, "", e.message ?: e.javaClass.simpleName)
        } finally {
            process?.destroy()
        }
    }

    suspend fun isRootAvailable(forceRefresh: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val cached = lastRootAvailable
            if (!forceRefresh && cached != null && now - lastRootCheckTimeMs < ROOT_CHECK_TTL_MS) {
                return@withContext cached
            }

            val res = exec("id", timeoutMs = 4_000L)
            val available = res.isSuccess && res.stdout.contains("uid=0")
            lastRootAvailable = available
            lastRootCheckTimeMs = now
            Log.d(TAG, "Root check: available=$available, su=$cachedSuPath, out=${res.stdout}")
            available
        }

    fun detectRootManagerLabel(): String {
        val suPath = cachedSuPath ?: ""
        return when {
            suPath.contains("/ksu/") || File("/data/adb/ksu").exists() -> "KernelSU"
            suPath.contains("/ap/") || File("/data/adb/ap").exists() -> "APatch"
            suPath.contains("/magisk/") || File("/data/adb/magisk").exists() -> "Magisk"
            suPath.isNotEmpty() -> suPath
            else -> "Unknown"
        }
    }

    suspend fun getMacAddressByName(name: String): String? = withContext(Dispatchers.IO) {
        val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "")
        if (safeName.isEmpty()) return@withContext null

        // Build a single root shell script to minimize su invocations across managers.
        val script = buildString {
            appendLine("read_mac() {")
            appendLine("  if [ -r \"/sys/class/net/\$1/address\" ]; then")
            appendLine("    cat \"/sys/class/net/\$1/address\"")
            appendLine("  else")
            appendLine("    ip link show \"\$1\" 2>/dev/null | sed -n 's/.*link\\/ether \\([0-9a-fA-F:]*\\).*/\\1/p' | head -n 1")
            appendLine("  fi")
            appendLine("}")
            appendLine("read_mac \"$safeName\"")
            if (safeName == "p2p0") {
                // Fallback for kernels using p2p-dev-wlan0 / p2p-wlan0-0 or dynamic P2P interfaces
                appendLine("for iface in /sys/class/net/p2p*; do")
                appendLine("  [ -e \"\$iface\" ] || continue")
                appendLine("  iname=\$(basename \"\$iface\")")
                appendLine("  read_mac \"\$iname\"")
                appendLine("done")
                appendLine("ip -o link show 2>/dev/null | awk -F': ' '/p2p/ {print \$2}' | cut -d'@' -f1 | while read -r iname; do")
                appendLine("  read_mac \"\$iname\"")
                appendLine("done")
            }
        }

        val res = exec(script, timeoutMs = 5_000L)
        if (!res.isSuccess) {
            Log.w(TAG, "Root MAC lookup failed for $safeName: exit=${res.exitCode}, err=${res.stderr}")
            return@withContext null
        }

        val mac = res.stdout
            .lineSequence()
            .mapNotNull { AppSettings.normalizeMacAddress(it) }
            .firstOrNull { isUsableMac(it) }

        if (mac != null) {
            Log.d(TAG, "Root MAC lookup succeeded for $safeName: $mac")
        }
        mac
    }

    suspend fun startForegroundServiceByRoot(component: String): Boolean =
        withContext(Dispatchers.IO) {
            val res = exec("am start-foreground-service -n $component", timeoutMs = 6_000L)
            Log.i(TAG, "Root start-foreground-service $component: exit=${res.exitCode}, out=${res.stdout}, err=${res.stderr}")
            res.isSuccess
        }

    fun isUsableMac(mac: String): Boolean {
        val normalized = AppSettings.normalizeMacAddress(mac) ?: return false
        return normalized != "00:00:00:00:00:00" && normalized != "02:00:00:00:00:00"
    }
}
