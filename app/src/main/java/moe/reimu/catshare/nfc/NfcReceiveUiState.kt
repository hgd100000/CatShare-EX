package moe.reimu.catshare.nfc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.reimu.catshare.models.ReceivedFile

/**
 * Holds the latest completed NFC receive snapshot for [moe.reimu.catshare.NfcReceiveOverlayActivity]
 * when a transfer finishes outside the main screen.
 */
data class NfcReceiveCompleted(
    val peerName: String = "",
    val files: List<ReceivedFile> = emptyList(),
    val textContent: String? = null
)

object NfcReceiveUiState {
    private val _completed = MutableStateFlow<NfcReceiveCompleted?>(null)
    val completed: StateFlow<NfcReceiveCompleted?> = _completed.asStateFlow()

    fun setCompleted(snapshot: NfcReceiveCompleted) {
        _completed.value = snapshot
    }

    fun clear() {
        _completed.value = null
    }
}
