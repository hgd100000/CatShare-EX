package moe.reimu.catshare.nfc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.reimu.catshare.models.ReceivedFile

/**
 * Shared UI state between [moe.reimu.catshare.services.NfcReceiveService] and
 * [moe.reimu.catshare.NfcReceiveOverlayActivity].
 */
sealed class NfcReceiveStage {
    data object Idle : NfcReceiveStage()

    data class Preparing(
        val peerName: String = ""
    ) : NfcReceiveStage()

    data class Connecting(
        val peerName: String = ""
    ) : NfcReceiveStage()

    data class EstablishingLink(
        val peerName: String = ""
    ) : NfcReceiveStage()

    data class Receiving(
        val peerName: String = "",
        val bytesDone: Long = 0L,
        val totalBytes: Long = 0L
    ) : NfcReceiveStage()

    data class Completed(
        val peerName: String = "",
        val files: List<ReceivedFile> = emptyList(),
        val textContent: String? = null
    ) : NfcReceiveStage()

    data class Failed(
        val message: String
    ) : NfcReceiveStage()
}

object NfcReceiveUiState {
    private val _stage = MutableStateFlow<NfcReceiveStage>(NfcReceiveStage.Idle)
    val stage: StateFlow<NfcReceiveStage> = _stage.asStateFlow()

    fun update(newStage: NfcReceiveStage) {
        _stage.value = newStage
    }

    fun reset() {
        _stage.value = NfcReceiveStage.Idle
    }
}
