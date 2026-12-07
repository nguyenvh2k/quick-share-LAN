package me.meocoder.quickshare.data
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.meocoder.quickshare.model.TransferUi

/** Process-scoped state shared with the foreground service, independent of Activity lifetime. */
internal object TransferStateStore {
    private val mutable = MutableStateFlow(TransferUi())
    val state = mutable.asStateFlow()
    fun update(block: (TransferUi) -> TransferUi) = mutable.update(block)
}
