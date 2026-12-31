package moe.reimu.catshare.nfc

import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks monotonically increasing NFC handshake generations so stale callbacks
 * from a previous tap cannot interfere with an active transfer session.
 */
object NfcTransferCoordinator {
    private val generation = AtomicLong(0L)

    fun nextGeneration(): Long = generation.incrementAndGet()

    fun currentGeneration(): Long = generation.get()

    fun isCurrent(gen: Long): Boolean = generation.get() == gen
}
