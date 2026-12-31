package moe.reimu.catshare.utils

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import moe.reimu.catshare.models.ReceivedFile
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

enum class TransferDirection {
    SENDING,
    RECEIVING
}

data class ActiveTransfer(
    val id: String,
    val direction: TransferDirection,
    val peerName: String,
    val statusText: String,
    val bytesDone: Long = 0L,
    val totalBytes: Long = 0L,
    val isIndeterminate: Boolean = true,
    val onCancel: (() -> Unit)? = null
)

data class ReceivedItemCard(
    val id: Long,
    val peerName: String,
    val files: List<ReceivedFile>,
    val textContent: String?,
    val isPartial: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class PendingConfirmRequest(
    val taskId: Int,
    val senderName: String,
    val fileName: String,
    val fileCount: Int,
    val totalSize: Long,
    val thumbnail: Bitmap?,
    val textContent: String?,
    val remainingSeconds: Int,
    val onAccept: () -> Unit,
    val onReject: () -> Unit
)

/**
 * Shared in-process UI state driving foreground progress cards, received file cards,
 * manual confirmation bottom sheet, and smooth foreground <-> background notification handoff.
 */
object TransferUiState {
    private val idCounter = AtomicLong(1L)

    private val _isAppForeground = MutableStateFlow(false)
    val isAppForeground: StateFlow<Boolean> = _isAppForeground.asStateFlow()

    private val _isMainForeground = MutableStateFlow(false)
    val isMainForeground: StateFlow<Boolean> = _isMainForeground.asStateFlow()

    private val _activeTransfer = MutableStateFlow<ActiveTransfer?>(null)
    val activeTransfer: StateFlow<ActiveTransfer?> = _activeTransfer.asStateFlow()

    private val _receivedCards = MutableStateFlow<List<ReceivedItemCard>>(emptyList())
    val receivedCards: StateFlow<List<ReceivedItemCard>> = _receivedCards.asStateFlow()

    private val _pendingConfirm = MutableStateFlow<PendingConfirmRequest?>(null)
    val pendingConfirm: StateFlow<PendingConfirmRequest?> = _pendingConfirm.asStateFlow()

    private val visibilityListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    fun addVisibilityListener(listener: (isForeground: Boolean) -> Unit) {
        visibilityListeners.add(listener)
    }

    fun removeVisibilityListener(listener: (isForeground: Boolean) -> Unit) {
        visibilityListeners.remove(listener)
    }

    fun setAppForeground(foreground: Boolean) {
        val changed = _isAppForeground.value != foreground
        _isAppForeground.value = foreground
        if (changed) {
            for (listener in visibilityListeners) {
                runCatching { listener(foreground) }
            }
        }
    }

    fun setMainForeground(foreground: Boolean) {
        _isMainForeground.value = foreground
    }

    fun updateActiveTransfer(transfer: ActiveTransfer) {
        _activeTransfer.value = transfer
    }

    fun clearActiveTransfer(id: String) {
        _activeTransfer.update { current ->
            if (current == null || current.id == id) null else current
        }
    }

    fun addReceivedCard(
        peerName: String,
        files: List<ReceivedFile>,
        textContent: String? = null,
        isPartial: Boolean = false
    ) {
        val card = ReceivedItemCard(
            id = idCounter.getAndIncrement(),
            peerName = peerName,
            files = files,
            textContent = textContent,
            isPartial = isPartial
        )
        _receivedCards.update { listOf(card) + it }
    }

    fun removeReceivedCard(cardId: Long) {
        _receivedCards.update { list -> list.filterNot { it.id == cardId } }
    }

    fun clearAllReceivedCards() {
        _receivedCards.value = emptyList()
    }

    fun setPendingConfirm(request: PendingConfirmRequest?) {
        _pendingConfirm.value = request
    }

    fun clearPendingConfirm(taskId: Int) {
        _pendingConfirm.update { current ->
            if (current == null || current.taskId == taskId) null else current
        }
    }
}
