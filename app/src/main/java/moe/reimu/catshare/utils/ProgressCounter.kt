package moe.reimu.catshare.utils

class ProgressCounter(
    private val totalSize: Long,
    private val minIntervalMs: Long = 200L,
    private val callback: (Long, Long) -> Unit
) {
    private var lastUpdateMs = 0L
    private var lastPercent = -1

    fun update(processedSize: Long) {
        val nowMs = System.nanoTime() / 1_000_000L
        val isComplete = totalSize > 0L && processedSize >= totalSize
        val percent = if (totalSize > 0L) {
            ((100.0 * processedSize.toDouble()) / totalSize.toDouble()).toInt().coerceIn(0, 100)
        } else {
            -1
        }

        val elapsedMs = nowMs - lastUpdateMs
        val shouldEmit = when {
            lastUpdateMs == 0L -> true
            isComplete && lastPercent != 100 -> true
            percent != lastPercent && elapsedMs >= minIntervalMs -> true
            elapsedMs >= 500L -> true
            else -> false
        }

        if (shouldEmit) {
            lastUpdateMs = nowMs
            lastPercent = percent
            callback(totalSize, processedSize)
        }
    }
}