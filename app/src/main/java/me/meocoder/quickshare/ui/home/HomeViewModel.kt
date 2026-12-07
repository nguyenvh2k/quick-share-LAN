package me.meocoder.quickshare.ui.home

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.meocoder.quickshare.data.TransferRepository

class HomeViewModel(private val repository: TransferRepository) : ViewModel() {
    val uiState = repository.state
    private val mutableName = MutableStateFlow(repository.deviceName())
    val name = mutableName.asStateFlow()
    private var selection: Job? = null
    fun selectFiles(uris: List<Uri>) {
        selection?.cancel()
        selection = viewModelScope.launch {
            try { repository.selectFiles(uris) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { repository.report(e.message ?: "Không đọc được tệp") }
        }
    }
    fun rename(value: String) {
        if (value.isBlank()) return
        repository.rename(value)
        mutableName.value = repository.deviceName()
    }
    fun setDebug(enabled: Boolean) = repository.setDebug(enabled)
    fun setBleOnlyReceive(enabled: Boolean) = repository.setBleOnlyReceive(enabled)
    fun clearFiles() = repository.clearFiles()
    fun start() = repository.start()
    fun stop() = repository.stop()
    fun send(id: String) = repository.send(id)
    fun cancel() = repository.cancel()
    fun confirm(accepted: Boolean) = repository.confirm(accepted)
    fun report(message: String) = repository.report(message)
    class Factory(private val repository: TransferRepository) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(HomeViewModel::class.java))
            @Suppress("UNCHECKED_CAST")
            return HomeViewModel(repository) as T
        }
    }
}
